package com.yangtze.bankwarning.ai.middleware;

import com.yangtze.bankwarning.ai.context.AiCaller;
import com.yangtze.bankwarning.ai.store.TurnEvent;
import com.yangtze.bankwarning.ai.store.TurnEventStore;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * 统一工具治理瀑布流中间件（DSH Waterfall 工具管线 + Pi 声明式业务红线守卫）。
 *
 * <p>在 {@link #onActing} 边界统一提供两项横切守卫：
 * <ol>
 *   <li><b>统一未认证前置门禁</b>：受保护的业务数据/出图/报告改写工具若缺失已认证 {@link AiCaller}，
 *       直接在管线前置拒绝（fail-closed），避免新增工具漏写鉴权判断；</li>
 *   <li><b>垂直领域红线后置提醒与耗时遥测</b>：统计每次工具真实执行耗时，
 *       并在断面/风险工具结果中识别历史归档/复用线索，强化「历史断面仅作追溯、须标明来源」纪律。</li>
 * </ol>
 */
@Component
public class ToolGovernanceMiddleware implements MiddlewareBase {

    private static final Logger log = LoggerFactory.getLogger(ToolGovernanceMiddleware.class);

    /** 需要登录身份才能执行的垂直业务工具白名单前缀/全称。 */
    private static final Set<String> AUTH_REQUIRED_TOOLS = Set.of(
            "query_risk_data",
            "query_bank_evidence",
            "query_section_evidence",
            "query_attached_section_evidence",
            "generate_risk_distribution_map",
            "generate_scour_heatmap",
            "generate_section_comparison_chart",
            "process_pdf",
            "read_spilled_result",
            "read_report_outline",
            "patch_report_section"
    );

    /** 涉及断面来源合规红线的工具集合（对应 AGENTS.md 断面来源与重新绘制约定）。 */
    private static final Set<String> SECTION_PROVENANCE_TOOLS = Set.of(
            "query_risk_data",
            "query_bank_evidence",
            "query_section_evidence",
            "query_attached_section_evidence"
    );

    static final String HISTORICAL_SECTION_REMINDER =
            "\n[领域红线提示] 若涉及历史存档断面或沿用任务结果，仅可用于历史追溯说明，严禁混入新实验输入或验证基准，输出时必须显式标注断面来源。";

    @Override
    public int order() {
        return 15;
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        AiCaller caller = ctx == null ? null : ctx.get(AiCaller.class);
        boolean authenticated = caller != null && caller.isAuthenticated();

        List<ToolUseBlock> allowed = new ArrayList<>();
        List<AgentEvent> deniedEvents = new ArrayList<>();
        TurnEventStore.TurnEventCollector collector =
                ctx == null ? null : ctx.get(TurnEventStore.TurnEventCollector.class);

        for (ToolUseBlock call : input.toolCalls()) {
            String toolName = call.getName() == null ? "" : call.getName();
            String callId = call.getId() == null ? "" : call.getId();
            if (!authenticated && AUTH_REQUIRED_TOOLS.contains(toolName)) {
                log.warn("[tool-gov] blocked unauthenticated tool call: tool={}, callId={}", toolName, callId);
                deniedEvents.add(new ToolResultStartEvent("gov-deny", callId, toolName));
                deniedEvents.add(new ToolResultTextDeltaEvent("gov-deny", callId, toolName, AiCaller.ANONYMOUS_MESSAGE));
                deniedEvents.add(new ToolResultEndEvent("gov-deny", callId, toolName, ToolResultState.DENIED));
                if (collector != null) {
                    collector.emit(TurnEvent.Type.TOOL_SKIPPED, Map.of(
                            "toolCallId", callId,
                            "tool", toolName,
                            "reason", "unauthenticated"));
                }
            } else {
                allowed.add(call);
            }
        }

        if (allowed.isEmpty()) {
            return Flux.fromIterable(deniedEvents);
        }

        long batchStartedMs = System.currentTimeMillis();
        Map<String, StringBuilder> textBuffers = new ConcurrentHashMap<>();

        Flux<AgentEvent> downstream = next.apply(new ActingInput(allowed))
                .concatMap(event -> {
                    if (event instanceof ToolResultTextDeltaEvent delta) {
                        textBuffers.computeIfAbsent(delta.getToolCallId(), k -> new StringBuilder())
                                .append(delta.getDelta());
                        return Flux.just(event);
                    }
                    if (event instanceof ToolResultEndEvent end) {
                        String toolName = end.getToolCallName() == null ? "" : end.getToolCallName();
                        StringBuilder buf = textBuffers.remove(end.getToolCallId());
                        String fullText = buf == null ? "" : buf.toString();
                        long elapsedMs = Math.max(0L, System.currentTimeMillis() - batchStartedMs);

                        if (collector != null) {
                            Map<String, Object> metric = new LinkedHashMap<>();
                            metric.put("toolCallId", end.getToolCallId() == null ? "" : end.getToolCallId());
                            metric.put("tool", toolName);
                            metric.put("state", end.getState() == null ? "" : end.getState().name());
                            metric.put("elapsedMs", elapsedMs);
                            metric.put("outputChars", fullText.length());
                            collector.emit(TurnEvent.Type.STAGE_CHANGE, metric);
                        }

                        // 若断面工具输出含「沿用其他任务结果：有记录」或「历史」，在工具结果尾部确定性追加来源红线提示
                        if (SECTION_PROVENANCE_TOOLS.contains(toolName)
                                && (fullText.contains("沿用其他任务结果：有记录") || fullText.contains("历史存档"))
                                && !fullText.contains("[领域红线提示]")) {
                            return Flux.just(
                                    new ToolResultTextDeltaEvent(
                                            end.getReplyId(), end.getToolCallId(), toolName, HISTORICAL_SECTION_REMINDER),
                                    end);
                        }
                    }
                    return Flux.just(event);
                });

        return deniedEvents.isEmpty()
                ? downstream
                : Flux.concat(Flux.fromIterable(deniedEvents), downstream);
    }
}
