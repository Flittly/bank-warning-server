package com.yangtze.bankwarning.ai.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** One bounded, tool-free model call for structured scope or evidence decisions. */
@Component
public class ChatPolicyModel {
    private static final Logger log = LoggerFactory.getLogger(ChatPolicyModel.class);
    private static final Pattern THINK_TAG = Pattern.compile("(?is)<think>.*?</think>");
    private static final Pattern CODE_FENCE = Pattern.compile("(?is)^```(?:json)?\\s*(\\{.*})\\s*```$");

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
        }).timeout(timeout).doOnError(error -> {
            if (!(error instanceof ChatBudget.Rejected)) {
                log.warn("[chat-policy] structured decision failed: model={}, error={}: {}",
                        model == null ? "null" : model.getModelName(),
                        error.getClass().getSimpleName(),
                        error.getMessage());
            }
        });
    }

    /**
     * 防御性 JSON 对象提取：
     * 1) 剥离可能内联混入正文的 &lt;think&gt;...&lt;/think&gt;；
     * 2) 兼容 ```json / ``` 代码块（含 CRLF 与空白）；
     * 3) 若模型在 JSON 前后附带了简短引导语，提取首个平衡的顶层 {...} JSON 对象；
     * 4) 若整体根本不含合法 JSON 对象（例如纯文本 "PASS。"），严格抛出异常交由上层 Fail-Closed。
     */
    JsonNode parse(String raw) throws java.io.IOException {
        if (raw == null) throw new IllegalArgumentException("Empty policy response");
        String cleaned = THINK_TAG.matcher(raw).replaceAll("").strip();
        var fenced = CODE_FENCE.matcher(cleaned);
        if (fenced.matches()) {
            cleaned = fenced.group(1).strip();
        } else if (!cleaned.startsWith("{") || !cleaned.endsWith("}")) {
            String extracted = extractFirstJsonObject(cleaned);
            if (extracted != null) {
                cleaned = extracted;
            }
        }
        JsonNode value = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(cleaned);
        if (value == null || !value.isObject()) throw new IllegalArgumentException("Expected a JSON object");
        return value;
    }

    private static String extractFirstJsonObject(String text) {
        int start = text.indexOf('{');
        if (start < 0) return null;
        boolean inString = false;
        boolean escaped = false;
        int depth = 0;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
            } else {
                if (c == '"') {
                    inString = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return text.substring(start, i + 1);
                    }
                }
            }
        }
        return null;
    }
}
