package com.yangtze.bankwarning.ai.middleware;

import com.yangtze.bankwarning.ai.service.ChatBudget;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.GenerateOptions;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.util.function.Function;

/** Reserve the shared account budget before each main-agent model call. */
public class ChatUsageMiddleware implements MiddlewareBase {
    private static final int MAX_COMPLETION = 8192;

    @Override
    public Flux<AgentEvent> onModelCall(Agent agent, RuntimeContext ctx, ModelCallInput input,
                                       Function<ModelCallInput, Flux<AgentEvent>> next) {
        ChatBudget.Turn turn = ctx == null ? null : ctx.get(ChatBudget.Turn.class);
        if (turn == null) return next.apply(input);
        return Flux.defer(() -> {
            long promptEstimate = input.messages().stream()
                    .mapToLong(message -> Math.max(bytes(message.getTextContent()), bytes(message.getContent())) + 32)
                    .sum();
            if (input.tools() != null) {
                promptEstimate += input.tools().stream()
                        .mapToLong(tool -> bytes(tool.getName()) + bytes(tool.getDescription()) + bytes(tool.getParameters()) + 64)
                        .sum();
            }
            ChatBudget.Reservation budget = turn.reserve(promptEstimate + MAX_COMPLETION);
            GenerateOptions options = GenerateOptions.mergeOptions(input.options(),
                    GenerateOptions.builder().maxTokens(MAX_COMPLETION).build());
            return next.apply(new ModelCallInput(input.messages(), input.tools(), options, input.model()))
                    .publishOn(Schedulers.boundedElastic())
                    .doOnNext(event -> {
                        if (event instanceof ModelCallEndEvent end) budget.settle(end.getUsage());
                    });
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private static long bytes(Object data) {
        return String.valueOf(data).getBytes(StandardCharsets.UTF_8).length;
    }
}
