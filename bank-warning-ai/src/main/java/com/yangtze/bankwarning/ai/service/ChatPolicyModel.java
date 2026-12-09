package com.yangtze.bankwarning.ai.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** One bounded, tool-free model call for structured scope or evidence decisions. */
@Component
public class ChatPolicyModel {
    private final ObjectMapper mapper;

    public ChatPolicyModel(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public Mono<JsonNode> decide(Model model, String instructions, Map<String, ?> data,
                                 ChatBudget.Turn turn, int maxTokens, Duration timeout) {
        return Mono.defer(() -> {
            String json = mapper.valueToTree(data).toString();
            ChatBudget.Reservation budget = turn.reserve(ChatBudget.estimate(instructions)
                    + ChatBudget.estimate(json) + maxTokens + 200);
            StringBuilder answer = new StringBuilder();
            return model.stream(List.of(new SystemMessage(instructions), new UserMessage("user", json)), List.of(),
                            GenerateOptions.builder().stream(true).maxTokens(maxTokens).temperature(0.0).build())
                    .publishOn(Schedulers.boundedElastic())
                    .doOnNext(chunk -> {
                        budget.settle(chunk.getUsage());
                        if (chunk.getContent() != null) {
                            for (var block : chunk.getContent()) {
                                if (block instanceof TextBlock text && text.getText() != null) answer.append(text.getText());
                            }
                        }
                    })
                    .then(Mono.fromCallable(() -> parse(answer.toString())));
        }).timeout(timeout);
    }

    private JsonNode parse(String raw) throws java.io.IOException {
        String json = raw.strip();
        if (json.startsWith("```json\n") && json.endsWith("\n```")) {
            json = json.substring(8, json.length() - 4).strip();
        }
        JsonNode value = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(json);
        if (value == null || !value.isObject()) throw new IllegalArgumentException("Expected a JSON object");
        return value;
    }
}
