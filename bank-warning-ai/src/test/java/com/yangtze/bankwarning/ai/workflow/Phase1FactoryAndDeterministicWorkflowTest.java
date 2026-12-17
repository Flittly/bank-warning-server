package com.yangtze.bankwarning.ai.workflow;

import com.yangtze.bankwarning.ai.context.AiCaller;
import com.yangtze.bankwarning.ai.domain.po.AiModelPO;
import com.yangtze.bankwarning.ai.mapper.AiModelMapper;
import com.yangtze.bankwarning.ai.middleware.ChatUsageMiddleware;
import com.yangtze.bankwarning.ai.middleware.ReasoningTraceMiddleware;
import com.yangtze.bankwarning.ai.service.HarnessAgentFactory;
import com.yangtze.bankwarning.ai.service.KnowledgeService;
import com.yangtze.bankwarning.ai.service.MarkdownReportService;
import com.yangtze.bankwarning.ai.service.ModelService;
import com.yangtze.bankwarning.ai.service.PartitionSectionCsvService;
import com.yangtze.bankwarning.ai.service.VisualizationService;
import com.yangtze.bankwarning.ai.store.InMemoryTurnEventStore;
import com.yangtze.bankwarning.ai.store.ReportRunStore;
import com.yangtze.bankwarning.ai.store.TurnEvent;
import com.yangtze.bankwarning.ai.tool.KnowledgeQueryTool;
import com.yangtze.bankwarning.ai.tool.RiskDataTools;
import com.yangtze.bankwarning.ai.tool.VisualizationTools;
import com.yangtze.bankwarning.ai.tool.WeatherTools;
import com.yangtze.bankwarning.security.security.CustomUserDetails;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("Phase 1：统一 AgentFactory、Event Bus 与报告工作流 Step 1-5 确定性化")
class Phase1FactoryAndDeterministicWorkflowTest {

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("自定义模型通过 HarnessAgentFactory 装配：同时具备 chatTraceMiddleware 与 ChatUsageMiddleware")
    void customModelAgentSharesFullMiddlewareChain() {
        AiModelMapper mapper = mock(AiModelMapper.class);
        AiModelPO po = new AiModelPO();
        po.setModelKey("custom-qwen");
        po.setApiKey("sk-test");
        po.setBaseUrl("https://example.com");
        po.setModelName("qwen-max");
        when(mapper.selectByKey("custom-qwen")).thenReturn(po);

        ReasoningTraceMiddleware chatTrace = new ReasoningTraceMiddleware();
        HarnessAgentFactory factory = new HarnessAgentFactory(chatTrace, new ReasoningTraceMiddleware(), List.of());
        ModelService modelService = new ModelService(mapper, factory);

        HarnessAgent template = factory.createChatAgent(
                "ChatAgent", "chat-agent", mock(Model.class), new Toolkit(), List.of(),
                Path.of(".agentscope", "workspace", "chat-test"));

        HarnessAgent custom = modelService.getOrCreateAgent("custom-qwen", template);
        assertNotNull(custom);
        var middlewares = custom.getDelegate().getMiddlewares();
        assertTrue(middlewares.stream().anyMatch(m -> m == chatTrace),
                "自定义模型 Agent 必须挂载同一份 chatTraceMiddleware，不能丢 Trace");
        assertTrue(middlewares.stream().anyMatch(m -> m instanceof ChatUsageMiddleware),
                "自定义模型 Agent 必须挂载 ChatUsageMiddleware");
    }

    @Test
    @DisplayName("ChatUsageMiddleware 与 KnowledgeQueryTool 统一向 TurnEventStore 发射 MODEL_CALL_END 与 RAG_RETRIEVED")
    void usageMiddlewareAndKnowledgeToolEmitUnifiedTurnEvents() {
        InMemoryTurnEventStore store = new InMemoryTurnEventStore();
        var collector = store.newCollector("turn-u1", "sess-1", 11L);
        RuntimeContext ctx = RuntimeContext.builder()
                .userId("11")
                .put(AiCaller.class, AiCaller.forUser(11L))
                .put(com.yangtze.bankwarning.ai.store.TurnEventStore.TurnEventCollector.class, collector)
                .build();

        // 1. ModelCallEndEvent -> MODEL_CALL_END
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("deepseek-flash");
        ChatUsage usage = new ChatUsage(120, 80, 0.5);
        ModelCallInput input = new ModelCallInput(List.of(), List.of(), GenerateOptions.builder().build(), model);
        new ChatUsageMiddleware()
                .onModelCall(null, ctx, input, in -> Flux.<AgentEvent>just(new ModelCallEndEvent("reply-1", usage)))
                .collectList()
                .block();

        // 2. KnowledgeQueryTool -> RAG_RETRIEVED
        KnowledgeService kb = mock(KnowledgeService.class);
        when(kb.retrieveDetailed(anyString(), eq(KnowledgeService.Scenario.TOOL), any(), isNull(), eq("turn-u1")))
                .thenReturn(new KnowledgeService.RetrieveResult(List.of(), com.yangtze.bankwarning.ai.store.RagEmptyReason.NO_CANDIDATE.code()));
        new KnowledgeQueryTool(kb).queryKnowledge("崩岸判据", AiCaller.forUser(11L), null, collector);

        List<TurnEvent> events = store.findByTurn("turn-u1", 11L);
        assertEquals(2, events.size());
        assertEquals(TurnEvent.Type.MODEL_CALL_END, events.get(0).eventType());
        assertEquals(200, events.get(0).payload().get("totalTokens"));
        assertEquals(TurnEvent.Type.RAG_RETRIEVED, events.get(1).eventType());
        assertEquals(com.yangtze.bankwarning.ai.store.RagEmptyReason.NO_CANDIDATE.code(), events.get(1).payload().get("emptyReason"));
    }

    @Test
    @DisplayName("报告工作流 Step 1-5 确定性直调：6 个高风险断面全部出图查天气且零 LLM 搬运，仅 Step 6 调一次模型")
    void reportWorkflowRunsSteps1To5DeterministicallyWithoutLlm() {
        CustomUserDetails principal = mock(CustomUserDetails.class);
        when(principal.getUserId()).thenReturn(21L);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, "", List.of()));

        // 造 6 条高风险断面（超过旧 maxIters=3 上限），其中前 3 条共享同一 2 位小数天气网格
        List<Map<String, Object>> dbRows = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("task_id", "task-det");
            row.put("section_id", "sec-" + i);
            row.put("section_name", "断面" + i);
            row.put("bank_name", "镇江段");
            row.put("risk_level", i <= 5 ? 4 : 3);
            row.put("risk_value", "0.8" + i);
            row.put("start_lng", i <= 3 ? 119.401 : 119.500 + i * 0.02);
            row.put("start_lat", i <= 3 ? 32.201 : 32.250);
            dbRows.add(row);
        }

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(dbRows);
        RiskDataTools riskDataTools = new RiskDataTools(jdbc);

        VisualizationService vizService = mock(VisualizationService.class);
        when(vizService.validateSplitConfig(null, null, null)).thenReturn(null);
        when(vizService.generateRiskMap(eq("task-det"), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(Map.of("success", true, "file_path", "C:\\out\\dist.png"));
        when(vizService.generateHeatmap(anyString(), isNull()))
                .thenAnswer(inv -> Map.of("success", true, "file_path", "C:\\out\\hm_" + inv.getArgument(0) + ".png"));
        when(vizService.generateSectionComparison(anyString(), isNull()))
                .thenAnswer(inv -> Map.of("success", true, "file_path", "C:\\out\\cmp_" + inv.getArgument(0) + ".png"));

        WeatherTools weatherTools = mock(WeatherTools.class);
        when(weatherTools.getWeatherForecast(anyDouble(), anyDouble(), eq(3)))
                .thenReturn("多云，未来3天累计降水 5.0 mm");

        MarkdownReportService mdService = mock(MarkdownReportService.class);
        when(mdService.buildMarkdownContent(eq("task-det"), anyString(), anyList(), any()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(mdService.generateMarkdownReport(eq("task-det"), anyString(), anyList(), any()))
                .thenReturn("report_task-det.md");

        PartitionSectionCsvService csvService = mock(PartitionSectionCsvService.class);
        when(csvService.writeRiskSummaryOnly(eq("task-det"), any()))
                .thenReturn(PartitionSectionCsvService.CsvExport.empty());

        ReportRunStore runStore = mock(ReportRunStore.class);
        when(runStore.findLatestByTaskId("task-det", 21L)).thenReturn(Optional.empty());
        when(runStore.claimRunning(anyString(), eq(21L))).thenReturn(true);

        Model llm = mock(Model.class);
        when(llm.getModelName()).thenReturn("deepseek-flash");
        when(llm.stream(anyList(), any(), any())).thenReturn(Flux.just(
                ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("# 镇江段综合风险评估报告\n共评估 6 个高风险断面。").build()))
                        .finishReason("stop")
                        .build()));

        ReportWorkflowService workflow = new ReportWorkflowService(
                llm,
                riskDataTools,
                new VisualizationTools(vizService, null),
                vizService,
                weatherTools,
                List.of(),
                new ReasoningTraceMiddleware(),
                mdService,
                csvService,
                runStore);

        String report = workflow.executeTaskReport("task-det");
        assertTrue(report.contains("镇江段综合风险评估报告"));

        // 关键验证 1：6 个高风险断面全部生成热力图与对比图（彻底突破原 maxIters=3 截断）
        verify(vizService, times(1)).generateRiskMap("task-det", null, null, null, null);
        verify(vizService, times(6)).generateHeatmap(anyString(), isNull());
        verify(vizService, times(6)).generateSectionComparison(anyString(), isNull());

        // 关键验证 2：前 3 个断面共享 119.40,32.20 网格，只查 1 次；后 3 个各查 1 次，共 4 次天气调用
        verify(weatherTools, times(4)).getWeatherForecast(anyDouble(), anyDouble(), eq(3));

        // 关键验证 3：整个 6 步工作流仅 Step 6 触发 1 次 LLM 调用，Step 1-5 零 LLM 搬运
        verify(llm, times(1)).stream(anyList(), any(), any());
    }
}
