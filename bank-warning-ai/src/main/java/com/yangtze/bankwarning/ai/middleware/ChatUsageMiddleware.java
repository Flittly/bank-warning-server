package com.yangtze.bankwarning.ai.middleware;

import com.yangtze.bankwarning.ai.service.ChatBudget;
import com.yangtze.bankwarning.ai.store.TurnEvent;
import com.yangtze.bankwarning.ai.store.TurnEventStore;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * 账户预算预扣、结算与全链路模型调用遥测中间件。
 *
 * <p>同时承担两项横切职责：
 * <ol>
 *   <li>当 {@link RuntimeContext} 中存在 {@link ChatBudget.Turn} 时，在每次模型调用前按保守估算预扣预算，
 *       收到 {@link ModelCallEndEvent} 后按真实 usage 多退少补；</li>
 *   <li>当 {@link RuntimeContext} 中存在 {@link TurnEventStore.TurnEventCollector} 时，自动记录
 *       {@link TurnEvent.Type#MODEL_CALL_END}（模型名、耗时与 Token 用量），补齐单一事件总线闭环。</li>
 * </ol>
 */
public class ChatUsageMiddleware implements MiddlewareBase {
    private static final int MAX_COMPLETION = 8192;

    @Override
    public int order() {
        return 20;
    }

    @Override
    public Flux<AgentEvent> onModelCall(Agent agent, RuntimeContext ctx, ModelCallInput input,
                                       Function<ModelCallInput, Flux<AgentEvent>> next) {
        ChatBudget.Turn turn = ctx == null ? null : ctx.get(ChatBudget.Turn.class);
        TurnEventStore.TurnEventCollector collector =
                ctx == null ? null : ctx.get(TurnEventStore.TurnEventCollector.class);
        if (turn == null && collector == null) {
            return next.apply(input);
        }
        return Flux.defer(() -> {
            long startedAtMs = System.currentTimeMillis();
            ChatBudget.Reservation budget = null;
            ModelCallInput effectiveInput = input;
            if (turn != null) {
                long promptEstimate = input.messages().stream()
                        .mapToLong(message -> Math.max(bytes(message.getTextContent()), bytes(message.getContent())) + 32)
                        .sum();
                if (input.tools() != null) {
                    promptEstimate += input.tools().stream()
                            .mapToLong(tool -> bytes(tool.getName()) + bytes(tool.getDescription()) + bytes(tool.getParameters()) + 64)
                            .sum();
                }
                budget = turn.reserve(promptEstimate + MAX_COMPLETION);
                GenerateOptions options = GenerateOptions.mergeOptions(input.options(),
                        GenerateOptions.builder().maxTokens(MAX_COMPLETION).build());
                effectiveInput = new ModelCallInput(input.messages(), input.tools(), options, input.model());
            }
            ChatBudget.Reservation finalBudget = budget;
            String modelName = input.model() != null ? input.model().getModelName() : "";
            String agentName = agent != null ? agent.getName() : "unknown";
            return next.apply(effectiveInput)
                    .publishOn(Schedulers.boundedElastic())
                    .doOnNext(event -> {
                        if (event instanceof ModelCallEndEvent end) {
                            ChatUsage usage = end.getUsage();
                            if (finalBudget != null) {
                                finalBudget.settle(usage);
                            }
                            if (collector != null) {
                                Map<String, Object> payload = new LinkedHashMap<>();
                                payload.put("agent", agentName);
                                payload.put("model", modelName == null ? "" : modelName);
                                payload.put("elapsedMs", Math.max(0L, System.currentTimeMillis() - startedAtMs));
                                if (usage != null) {
                                    payload.put("inputTokens", usage.getInputTokens());
                                    payload.put("outputTokens", usage.getOutputTokens());
                                    payload.put("totalTokens", usage.getTotalTokens());
                                    payload.put("cachedTokens", usage.getCachedTokens());
                                }
                                collector.emit(TurnEvent.Type.MODEL_CALL_END, payload);
                            }
                        }
                    });
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private static long bytes(Object data) {
        return String.valueOf(data).getBytes(StandardCharsets.UTF_8).length;
    }
}
