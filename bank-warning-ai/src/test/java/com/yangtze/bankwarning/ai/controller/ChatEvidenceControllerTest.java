package com.yangtze.bankwarning.ai.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangtze.bankwarning.ai.config.RagProperties;
import com.yangtze.bankwarning.ai.service.ChatEvidence;
import com.yangtze.bankwarning.ai.service.ModelService;
import com.yangtze.bankwarning.ai.service.TaskContextService;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.harness.agent.HarnessAgent;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ChatEvidenceControllerTest {
    private static final String DRAFT = "不应发布的等级结论 [R999]";
    private static final String REQUEST = """
            {"question":"这个断面是什么等级？","sessionId":"chat-test"}
            """;

    @Test
    void bothChatEntrypointsBlockUnknownCitationsBeforePublishing() throws Exception {
        HarnessAgent agent = mock(HarnessAgent.class);
        when(agent.call(anyList(), any(RuntimeContext.class))).thenAnswer(call -> {
            assertNotNull(call.getArgument(1, RuntimeContext.class).get(ChatEvidence.class));
            return Mono.just(new AssistantMessage(DRAFT));
        });
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenAnswer(call -> {
            assertNotNull(call.getArgument(1, RuntimeContext.class).get(ChatEvidence.class));
            return Flux.just(new TextBlockDeltaEvent("reply", "block", DRAFT),
                    new AgentResultEvent(new AssistantMessage(DRAFT)));
        });
        TaskContextService tasks = mock(TaskContextService.class);
        when(tasks.describeForPrompt(anyList(), any())).thenReturn("");
        RagProperties props = new RagProperties(true, true, true, true, 3, 5, 5, .4, 5, 15000, 10000);
        AgentController controller = new AgentController(agent, mock(ModelService.class),
                null, tasks, null, props, new ObjectMapper());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(post("/v0/bank/ai/agent/chat").contentType("application/json").content(REQUEST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", containsString("本轮未能核实")))
                .andExpect(content().string(not(containsString(DRAFT))));

        var started = mvc.perform(post("/v0/bank/ai/agent/chat/stream")
                        .contentType("application/json").content(REQUEST))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(started))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("event:done")))
                .andExpect(content().string(containsString("本轮未能核实")))
                .andExpect(content().string(not(containsString(DRAFT))));
    }

    @Test
    void streamingChatPassesTheVerifiedSelectionListToTheAgentAndItsTools() throws Exception {
        HarnessAgent agent = mock(HarnessAgent.class);
        TaskContextService tasks = mock(TaskContextService.class);
        var raw = List.of(Map.of("kind", "section", "taskId", "t1", "objectId", "s2"),
                Map.of("kind", "section", "taskId", "t1", "objectId", "s5"));
        var verified = List.of(new TaskContextService.MapObject("section", "t1", "s2", "断面 2"),
                new TaskContextService.MapObject("section", "t1", "s5", "断面 5"));
        when(tasks.resolveMapReferences(eq(raw), any())).thenReturn(new TaskContextService.MapReferences(verified, 0, 0));
        when(tasks.describeForPrompt(anyList(), any())).thenReturn("");
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenAnswer(call -> {
            List<Msg> messages = call.getArgument(0);
            String prompt = messages.getFirst().getTextContent();
            assertTrue(prompt.contains("section_id=s2") && prompt.contains("section_id=s5"));
            var runtime = call.getArgument(1, RuntimeContext.class);
            assertEquals(verified, runtime.get(ChatEvidence.class).attachedSections());
            return Flux.just(new AgentResultEvent(new AssistantMessage("收到。")));
        });
        RagProperties props = new RagProperties(true, true, true, true, 3, 5, 5, .4, 5, 15000, 10000);
        ObjectMapper mapper = new ObjectMapper();
        AgentController controller = new AgentController(agent, mock(ModelService.class),
                null, tasks, null, props, mapper);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        byte[] request = mapper.writeValueAsBytes(Map.of("question", "你好", "sessionId", "chat-test", "mapObjects", raw));

        var started = mvc.perform(post("/v0/bank/ai/agent/chat/stream").contentType("application/json").content(request))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(started))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("收到。")));
    }
}
