package com.yangtze.bankwarning.ai.middleware;

import com.yangtze.bankwarning.ai.service.ChatBudget;
import com.yangtze.bankwarning.ai.service.TurnControlChannel;
import com.yangtze.bankwarning.ai.store.TurnEvent;
import com.yangtze.bankwarning.ai.store.TurnEventStore;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 零侵入运行中控制流中间件（基于 AgentScope {@link MiddlewareBase} 实现 Pi {@code steer} 语义 + DSH 落盘审计）。
 *
 * <p>不修改 AgentScope 内核源码，仅在两个标准边界介入：
 * <ol>
 *   <li>{@link #onActing}：若用户在工具执行前已发送 {@code steer} 纠偏，短路跳过本批耗时工具，
 *       发出闭合的 {@code ToolResultState.INTERRUPTED} 事件并记录 {@link TurnEvent.Type#TOOL_SKIPPED}；</li>
 *   <li>{@link #onModelCall}：在下一轮模型调用前排空 {@code steer} 队列，
 *       先落盘 {@link TurnEvent.Type#STEER_RECEIVED}（Model-visible ⟺ Logged），
 *       再将纠偏指令追加到本次 {@link ModelCallInput#messages()} 尾部继续推理。</li>
 * </ol>
 */
@Component
public class TurnControlMiddleware implements MiddlewareBase {

    private static final String SKIPPED_TEXT = "该工具调用已被用户中途纠偏跳过；请复用本轮已有证据并按用户新指示继续。";

    private final TurnControlChannel channel;

    public TurnControlMiddleware(TurnControlChannel channel) {
        this.channel = channel;
    }

    @Override
    public int order() {
        return 5;
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        String turnId = resolveTurnId(ctx);
        if (turnId == null || input.toolCalls() == null || input.toolCalls().isEmpty()) {
            return next.apply(input);
        }
        TurnEventStore.TurnEventCollector collector =
                ctx == null ? null : ctx.get(TurnEventStore.TurnEventCollector.class);

        // 严格工具边界抢占（Pi steer 语义）：逐个工具检查是否收到纠偏指令，
        // 若在批前或上一工具执行期间收到 steer，立即短路跳过后续所有过期耗时工具。
        return Flux.fromIterable(input.toolCalls())
                .concatMap(call -> {
                    if (channel.hasPendingSteer(turnId)) {
                        String callId = call.getId() == null ? "" : call.getId();
                        String toolName = call.getName() == null ? "" : call.getName();
                        if (collector != null) {
                            collector.emit(TurnEvent.Type.TOOL_SKIPPED, Map.of(
                                    "toolCallId", callId,
                                    "tool", toolName,
                                    "reason", "user_steer"));
                        }
                        return Flux.just(
                                new ToolResultStartEvent("steer-skip", callId, toolName),
                                new ToolResultTextDeltaEvent("steer-skip", callId, toolName, SKIPPED_TEXT),
                                new ToolResultEndEvent("steer-skip", callId, toolName, ToolResultState.INTERRUPTED));
                    }
                    return next.apply(new ActingInput(List.of(call)));
                });
    }

    @Override
    public Flux<AgentEvent> onModelCall(Agent agent, RuntimeContext ctx, ModelCallInput input,
                                       Function<ModelCallInput, Flux<AgentEvent>> next) {
        String turnId = resolveTurnId(ctx);
        if (turnId == null) {
            return next.apply(input);
        }
        List<String> steers = channel.drainSteers(turnId);
        if (steers.isEmpty()) {
            return next.apply(input);
        }
        TurnEventStore.TurnEventCollector collector =
                ctx == null ? null : ctx.get(TurnEventStore.TurnEventCollector.class);
        String combined = String.join("\n", steers);
        if (collector != null) {
            collector.emit(TurnEvent.Type.STEER_RECEIVED, Map.of(
                    "count", steers.size(),
                    "instruction", combined));
        }
        List<Msg> augmented = new ArrayList<>(input.messages());
        augmented.add(new UserMessage("user",
                "【用户运行中实时纠偏指令（请优先遵循，本轮先前已取得的合法证据可继续复用）】\n" + combined));
        return next.apply(new ModelCallInput(augmented, input.tools(), input.options(), input.model()));
    }

    private static String resolveTurnId(RuntimeContext ctx) {
        if (ctx == null) {
            return null;
        }
        TurnEventStore.TurnEventCollector collector = ctx.get(TurnEventStore.TurnEventCollector.class);
        if (collector != null && collector.turnId() != null && !collector.turnId().isBlank()) {
            return collector.turnId();
        }
        ChatBudget.Turn turn = ctx.get(ChatBudget.Turn.class);
        return turn != null ? turn.id() : null;
    }
}
