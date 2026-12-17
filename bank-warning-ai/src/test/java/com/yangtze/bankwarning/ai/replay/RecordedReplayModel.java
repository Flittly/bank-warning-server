package com.yangtze.bankwarning.ai.replay;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import reactor.core.publisher.Flux;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;

/**
 * 零 API Key 全轨迹回放模型桩（实现 AgentScope {@link Model} 接口）。
 *
 * <p>按序吐出录制好的多轮 {@link ToolUseBlock} 与文本响应，可驱动真实的
 * {@code ReActAgent / HarnessAgent + Toolkit + MiddlewareBase + ChatEvidence}
 * 跑完完整多步工具调用与 RAG 取证链路，替代原先「直接 mock 最终草稿文本」的浅回放。
 */
public class RecordedReplayModel implements Model {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String modelName;
    private final Queue<ChatResponse> script = new ArrayDeque<>();
    private final List<List<Msg>> capturedPrompts = new ArrayList<>();

    public RecordedReplayModel(String modelName) {
        this.modelName = modelName;
    }

    /** 录制一步工具调用响应（同时携带 input 与 JSON content，适配 AgentScope 流式聚合器）。 */
    public RecordedReplayModel thenToolCall(String callId, String toolName, Map<String, Object> input) {
        return thenToolCalls(List.of(buildToolUse(callId, toolName, input)));
    }

    /** 录制单轮包含多个工具调用的批量响应（便于验证工具边界 steer 短路）。 */
    public RecordedReplayModel thenToolCalls(List<ToolUseBlock> calls) {
        script.offer(ChatResponse.builder()
                .content(new ArrayList<>(calls))
                .usage(new ChatUsage(120, 40, 0.1))
                .finishReason("tool_calls")
                .build());
        return this;
    }

    public static ToolUseBlock buildToolUse(String callId, String toolName, Map<String, Object> input) {
        Map<String, Object> safeInput = input == null ? Map.of() : input;
        String jsonContent;
        try {
            jsonContent = MAPPER.writeValueAsString(safeInput);
        } catch (Exception e) {
            jsonContent = "{}";
        }
        return new ToolUseBlock(callId, toolName, safeInput, jsonContent, Map.of());
    }

    /** 录制一步最终文本响应。 */
    public RecordedReplayModel thenText(String text) {
        script.offer(ChatResponse.builder()
                .content(List.<ContentBlock>of(TextBlock.builder().text(text).build()))
                .usage(new ChatUsage(180, 90, 0.15))
                .finishReason("stop")
                .build());
        return this;
    }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        capturedPrompts.add(List.copyOf(messages));
        ChatResponse next = script.poll();
        if (next == null) {
            next = ChatResponse.builder()
                    .content(List.of(TextBlock.builder().text("").build()))
                    .finishReason("stop")
                    .build();
        }
        return Flux.just(next);
    }

    @Override
    public String getModelName() {
        return modelName;
    }

    public List<List<Msg>> capturedPrompts() {
        return List.copyOf(capturedPrompts);
    }
}
