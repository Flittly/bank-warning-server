package com.yangtze.bankwarning.ai.replay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangtze.bankwarning.ai.config.RagProperties;
import com.yangtze.bankwarning.ai.context.AiCaller;
import com.yangtze.bankwarning.ai.controller.AgentController;
import com.yangtze.bankwarning.ai.middleware.ChatUsageMiddleware;
import com.yangtze.bankwarning.ai.middleware.ReasoningTraceMiddleware;
import com.yangtze.bankwarning.ai.middleware.ToolGovernanceMiddleware;
import com.yangtze.bankwarning.ai.middleware.TurnControlMiddleware;
import com.yangtze.bankwarning.ai.service.ChatBudget;
import com.yangtze.bankwarning.ai.service.ChatEvidence;
import com.yangtze.bankwarning.ai.service.ChatPolicyModel;
import com.yangtze.bankwarning.ai.service.ChatScope;
import com.yangtze.bankwarning.ai.service.ChatTurnAttemptStore;
import com.yangtze.bankwarning.ai.service.HarnessAgentFactory;
import com.yangtze.bankwarning.ai.service.KnowledgeService;
import com.yangtze.bankwarning.ai.service.ModelService;
import com.yangtze.bankwarning.ai.service.SessionContextProjector;
import com.yangtze.bankwarning.ai.service.TaskContextService;
import com.yangtze.bankwarning.ai.service.ToolResultSpillStore;
import com.yangtze.bankwarning.ai.service.TurnControlChannel;
import com.yangtze.bankwarning.ai.service.TurnFeedbackExporter;
import com.yangtze.bankwarning.ai.store.ChatSessionNodeStore;
import com.yangtze.bankwarning.ai.store.InMemoryChatSessionNodeStore;
import com.yangtze.bankwarning.ai.store.InMemoryTurnEventStore;
import com.yangtze.bankwarning.ai.store.TurnEvent;
import com.yangtze.bankwarning.ai.tool.KnowledgeQueryTool;
import com.yangtze.bankwarning.ai.tool.ReportPatchTools;
import com.yangtze.bankwarning.ai.tool.RiskDataTools;
import com.yangtze.bankwarning.security.security.CustomUserDetails;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.rag.model.Document;
import io.agentscope.core.rag.model.DocumentMetadata;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@DisplayName("Phase 2 & 3：三方 Harness 融合架构全链路回归验证")
class Phase2And3FusionHarnessTest {

    private static final long USER_ID = 88L;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void authenticate() {
        CustomUserDetails principal = mock(CustomUserDetails.class);
        when(principal.getUserId()).thenReturn(USER_ID);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, "", List.of()));
    }

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("建议 1：树状会话 O(1) Fork 完整继承祖先上下文，QUARANTINED 坏尝试不丢历史，超阈值触发领域 Compaction")
    void treeSessionForkQuarantineAndDomainCompaction() {
        InMemoryChatSessionNodeStore store = new InMemoryChatSessionNodeStore();
        // 设定较低阈值方便测试领域 Compaction
        SessionContextProjector projector = SessionContextProjector.withThresholds(store, 2200, 2, 4000);

        projector.recordCommittedExchange("sess-root", USER_ID, "t1",
                "请查 task-2026-01 的镇江段 sec-2026-3 风险等级",
                "镇江段 sec-2026-3 当前为 4 级极高风险。[R1]\n\n**证据来源**\n- [R1] 断面 3",
                "思考1", null, 1200);
        // 记入一条审稿失败的 QUARANTINED 尝试 -> 不能移动头指针，不能污染后续投影
        projector.recordQuarantinedAttempt("sess-root", USER_ID, "t2-bad",
                "unknown-citation", "幻觉编号 [R999]", "伪造结论 [R999]", 800);

        // O(1) Fork 出新会话
        assertTrue(store.createFork("sess-root", "sess-fork", null, USER_ID));
        assertTrue(projector.hasCommittedHistory("sess-fork", USER_ID));

        String forkHistory = projector.projectHistoryBlock("sess-fork", USER_ID);
        assertTrue(forkHistory.contains("task-2026-01") && forkHistory.contains("sec-2026-3"),
                "Fork 会话必须 100% 继承父会话已核实上下文: " + forkHistory);
        assertFalse(forkHistory.contains("[R999]") || forkHistory.contains("伪造结论"),
                "QUARANTINED 坏尝试绝不可混入投影上下文");
        assertFalse(forkHistory.contains("[R1]"),
                "历史 [R1] 编号必须被脱敏为历史参考，严禁冒充本轮有效编号");

        // 在 fork 分支上追加多轮长对话，触发垂直领域 Compaction
        for (int i = 2; i <= 5; i++) {
            projector.recordCommittedExchange("sess-fork", USER_ID, "tf-" + i,
                    "分析 report_task-2026-01_20261215.md 中第 " + i + " 个断面 " + "补充说明".repeat(80),
                    "断面 sec-2026-" + i + " 已核实为历史存档数据，当前缺少最新实测剖面。" + "分析详情".repeat(80),
                    null, null, 900);
        }
        List<ChatSessionNodeStore.SessionNode> branch = store.findBranchPath("sess-fork", USER_ID);
        assertTrue(branch.stream().anyMatch(n -> n.nodeType() == ChatSessionNodeStore.NodeType.COMPACTION),
                "超过阈值后应自动向树中写入 COMPACTION 摘要节点");
        String afterCompact = projector.projectHistoryBlock("sess-fork", USER_ID);
        assertTrue(afterCompact.contains("locked_entities") && afterCompact.contains("task-2026-01"),
                "Compaction 摘要必须保留关键垂直实体 ID: " + afterCompact);
    }

    @Test
    @DisplayName("建议 6：瞬时网络错误不扣减 ChatEvidence 取证配额，且审稿有界 1 次自修复可救回错标引用")
    void transientErrorDoesNotConsumeQuotaAndSelfRepairRecoversMistypedCitation() throws Exception {
        // 1. 瞬时错误释放 lookup 槽位
        ChatEvidence ev = new ChatEvidence("turn-retry", List.of());
        AtomicInteger calls = new AtomicInteger(0);
        assertThrows(RuntimeException.class, () -> ev.lookup(ChatEvidence.Kind.K, "崩岸阈值", () -> {
            calls.incrementAndGet();
            throw new RuntimeException("transient network glitch", new SocketTimeoutException("read timed out"));
        }));
        String recovered = ev.lookup(ChatEvidence.Kind.K, "崩岸阈值", () -> {
            calls.incrementAndGet();
            return ev.knowledge(List.of(doc("norm.pdf", "Zd >= 0.30 为高风险")));
        });
        assertEquals(2, calls.get(), "瞬时错误后应允许同 key 重试，不得永久占坑");
        assertTrue(recovered.contains("[K1]"));

        // 2. AgentController 审稿最多 1 次有界自修复：首稿有 [R1] 证据但误写 [R2] -> REPAIR_STEP 修正为 [R1] -> 发布成功
        ChatBudget budget = mock(ChatBudget.class);
        ChatBudget.Turn turn = mock(ChatBudget.Turn.class);
        when(budget.open(USER_ID)).thenReturn(turn);
        when(turn.id()).thenReturn("turn-repair-1");
        when(turn.recent(anyString())).thenReturn("");
        when(turn.reserve(anyLong())).thenReturn(mock(ChatBudget.Reservation.class));

        ChatScope scope = mock(ChatScope.class);
        when(scope.classify(anyString(), anyString(), eq("sess-r"), eq(turn)))
                .thenReturn(Mono.just(new ChatScope.Decision(ChatScope.Route.GROUNDED, "查断面1风险等级")));
        Model judgeModel = mock(Model.class);
        when(judgeModel.getModelName()).thenReturn("judge");
        when(judgeModel.stream(anyList(), any(), any())).thenReturn(Flux.just(
                ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("{\"status\":\"PASS\"}").build()))
                        .finishReason("stop").build()));
        when(scope.policyModel()).thenReturn(judgeModel);

        AtomicInteger agentCalls = new AtomicInteger(0);
        HarnessAgent mockAgent = mock(HarnessAgent.class);
        when(mockAgent.call(anyList(), any(RuntimeContext.class))).thenAnswer(inv -> {
            ChatEvidence runtimeEv = inv.getArgument(1, RuntimeContext.class).get(ChatEvidence.class);
            int attempt = agentCalls.incrementAndGet();
            if (attempt == 1) {
                // 本轮确实拿到了真实证据 [R1]，但首稿手滑写成了 [R2]
                runtimeEv.risk("t1/s1", "任务 t1 · 断面 1", "存储风险等级：4");
                return Mono.just(new AssistantMessage("断面 1 风险等级为 4 级。[R2]"));
            }
            // 自修复步收到了含 [R1] 清单的修正提示，改正为 [R1]
            List<Msg> msgs = inv.getArgument(0);
            assertTrue(msgs.getFirst().getTextContent().contains("[R1]"),
                    "修复指令应包含本轮合法证据清单");
            return Mono.just(new AssistantMessage("断面 1 风险等级为 4 级。[R1]"));
        });

        TaskContextService tasks = mock(TaskContextService.class);
        when(tasks.describeForPrompt(anyList(), any())).thenReturn("");
        when(tasks.resolveMapReferences(isNull(), any()))
                .thenReturn(new TaskContextService.MapReferences(List.of(), 0, 0));

        InMemoryTurnEventStore eventStore = new InMemoryTurnEventStore();
        InMemoryChatSessionNodeStore nodeStore = new InMemoryChatSessionNodeStore();
        SessionContextProjector projector = SessionContextProjector.withThresholds(nodeStore, 12000, 6, 8000);
        TurnControlChannel controlChannel = new TurnControlChannel();

        AgentController controller = new AgentController(
                mockAgent, mock(ModelService.class), null, tasks, null,
                RagProperties.defaults(), mapper, budget, scope, new ChatPolicyModel(mapper),
                new ChatTurnAttemptStore(), eventStore, projector, controlChannel,
                new TurnFeedbackExporter(eventStore, mapper));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(post("/v0/bank/ai/agent/chat")
                        .contentType("application/json")
                        .content(mapper.writeValueAsBytes(Map.of("question", "查断面1风险等级", "sessionId", "sess-r"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("verified"))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.containsString("[R1]")));

        assertEquals(2, agentCalls.get(), "应执行 1 次主推理 + 1 次有界修复");
        List<TurnEvent.Type> types = eventStore.findByTurn("turn-repair-1", USER_ID).stream()
                .map(TurnEvent::eventType).toList();
        assertTrue(types.contains(TurnEvent.Type.REPAIR_START) && types.contains(TurnEvent.Type.REPAIR_END),
                "事件流应完整记录 REPAIR_START 与 REPAIR_END: " + types);
        assertTrue(projector.hasCommittedHistory("sess-r", USER_ID),
                "修复发布成功后应原子提交到树状会话存储");
    }

    @Test
    @DisplayName("建议 4 & 5 & 7：全轨迹无 Key 回放（RecordedReplayModel 驱动真实 ReActAgent + Steer 纠偏 + 领域红线 + Spill 编号 + JSONL 脱敏导出）")
    void fullTraceReplayWithSteerRedlineSpillAndJsonlExport(@TempDir Path tempDir) throws Exception {
        // 1. ReportPatchTools：大纲读取 + 章节局部替换 + 自动快照防毁损
        Path report = tempDir.resolve("report_task-9_20261215.md");
        Files.writeString(report, """
                # 崩岸风险评估报告

                ## 概述
                本次评估共 10 条断面。

                ## 建议措施
                旧建议：加强巡查。

                ## 附录
                图件清单。
                """, StandardCharsets.UTF_8);
        ReportPatchTools patchTools = new ReportPatchTools(tempDir);
        String outline = patchTools.readReportOutline("report_task-9_20261215.md", AiCaller.forUser(USER_ID));
        assertTrue(outline.contains("建议措施") && outline.contains("附录"));
        String patchRes = patchTools.patchReportSection(
                "report_task-9_20261215.md", "建议措施", "新建议：对 4 级岸段实施抛石护脚。", AiCaller.forUser(USER_ID));
        assertTrue(patchRes.contains("已自动备份原版快照"), patchRes);
        String updatedReport = Files.readString(report, StandardCharsets.UTF_8);
        assertTrue(updatedReport.contains("实施抛石护脚") && updatedReport.contains("本次评估共 10 条断面")
                && updatedReport.contains("图件清单"), "局部替换必须保留其余所有章节不变");
        try (var snaps = Files.list(tempDir.resolve(".snapshots"))) {
            assertEquals(1, snaps.count(), "写前必须在 .snapshots 生成 1 份原版快照");
        }

        // 2. ToolResultSpillStore 保留 [R1] 证据编号透传
        ToolResultSpillStore spillStore = new ToolResultSpillStore(600, 150, 100, 600, 30, 16, 1_000_000L);
        String longEvidence = "[R1] 任务 t1 · 断面汇总\n" + "常规断面占位数据\n".repeat(80) + "镇江3号断面为4级风险\n";
        String spilled = spillStore.spillIfNeeded("query_risk_data:t1", longEvidence, AiCaller.forUser(USER_ID));
        assertTrue(spilled.contains("证据编号=[R1]"), "溢出预览应保留原证据编号 [R1]");

        // 3. 全轨迹无 Key 回放：RecordedReplayModel 驱动真实 ReActAgent + RAG 工具 + Steer 中途纠偏 + ToolGovernance
        InMemoryTurnEventStore eventStore = new InMemoryTurnEventStore();
        TurnControlChannel controlChannel = new TurnControlChannel();
        String turnId = "replay-full-turn-1";
        controlChannel.openTurn(turnId, USER_ID);
        // 跨用户发送 steer 必须 fail-closed 拒绝
        assertFalse(controlChannel.enqueueSteer(turnId, 999L, "恶意跨用户指令"));

        KnowledgeService kb = mock(KnowledgeService.class);
        when(kb.retrieveDetailed(anyString(), eq(KnowledgeService.Scenario.TOOL), any(), isNull(), eq(turnId)))
                .thenAnswer(inv -> {
                    // 模拟在第一步 RAG 返回时，用户发来一条中途纠偏指令（跳过后续耗时工具）
                    assertTrue(controlChannel.enqueueSteer(turnId, USER_ID, "不用查断面表了，只总结规范阈值即可"));
                    return new KnowledgeService.RetrieveResult(
                            List.of(doc("崩岸规范2025.pdf", "岸坡冲刷深度超过 3.0m 判定为高风险")), null);
                });

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new KnowledgeQueryTool(kb));
        toolkit.registerTool(new RiskDataTools(jdbc, spillStore));

        RecordedReplayModel replayModel = new RecordedReplayModel("replay-deepseek")
                // 同批次计划调用 2 个工具：第 1 个 query_knowledge 返回期间用户发来 steer，
                // 第 2 个耗时的 query_risk_data 必须在工具边界被 TurnControlMiddleware 直接短路跳过！
                .thenToolCalls(List.of(
                        RecordedReplayModel.buildToolUse("call-1", "query_knowledge", Map.of("query", "崩岸冲刷深度阈值")),
                        RecordedReplayModel.buildToolUse("call-2", "query_risk_data", Map.of("task_id", "task-slow"))))
                .thenText("按规范，冲刷深度超过 3.0m 判定为高风险。[K1]");

        ReActAgent realAgent = ReActAgent.builder()
                .name("ReplayChatAgent")
                .sysPrompt("你是长江崩岸预警助手。")
                .model(replayModel)
                .toolkit(toolkit)
                .middleware(new TurnControlMiddleware(controlChannel))
                .middleware(new ToolGovernanceMiddleware())
                .middleware(new ReasoningTraceMiddleware())
                .middleware(new ChatUsageMiddleware())
                .maxIters(6)
                .build();

        ChatEvidence evidence = new ChatEvidence(turnId, List.of());
        var collector = eventStore.newCollector(turnId, "sess-replay", USER_ID);
        RuntimeContext ctx = RuntimeContext.builder()
                .sessionId("sess-replay")
                .userId(String.valueOf(USER_ID))
                .put(AiCaller.class, AiCaller.forUser(USER_ID))
                .put(ChatEvidence.class, evidence)
                .put(com.yangtze.bankwarning.ai.store.TurnEventStore.TurnEventCollector.class, collector)
                .build();

        Msg finalMsg = realAgent.call(List.of(new UserMessage("user", "请查崩岸规范和任务风险")), ctx).block();
        controlChannel.closeTurn(turnId);

        assertNotNull(finalMsg);
        assertTrue(finalMsg.getTextContent().contains("[K1]"));
        // 关键校验：因为用户中途 steer，第 2 步的 query_risk_data 绝不能真正打到数据库！
        verifyNoInteractions(jdbc);

        List<TurnEvent.Type> recordedTypes = eventStore.findByTurn(turnId, USER_ID).stream()
                .map(TurnEvent::eventType).toList();
        assertTrue(recordedTypes.contains(TurnEvent.Type.RAG_RETRIEVED), "应记录 RAG_RETRIEVED: " + recordedTypes);
        assertTrue(recordedTypes.contains(TurnEvent.Type.TOOL_SKIPPED), "应记录被 steer 短路的 TOOL_SKIPPED: " + recordedTypes);
        assertTrue(recordedTypes.contains(TurnEvent.Type.STEER_RECEIVED), "应记录落盘的 STEER_RECEIVED: " + recordedTypes);
        assertTrue(recordedTypes.contains(TurnEvent.Type.MODEL_CALL_END), "应记录 MODEL_CALL_END: " + recordedTypes);

        // 4. JSONL 脱敏导出校验（过滤敏感密钥，保留 token 计数）
        collector.emit(TurnEvent.Type.TURN_END, Map.of("apiKey", "sk-secret1234567890", "totalTokens", 350));
        TurnFeedbackExporter exporter = new TurnFeedbackExporter(eventStore, mapper);
        String jsonl = exporter.exportTurnAsJsonl(turnId, USER_ID);
        assertFalse(jsonl.isBlank());
        assertFalse(jsonl.contains("sk-secret1234567890"), "导出的 JSONL 绝不能泄漏 API Key");
        assertTrue(jsonl.contains("[REDACTED]") && jsonl.contains("350"));
        assertEquals("", exporter.exportTurnAsJsonl(turnId, 999L), "跨用户导出必须 fail-closed 返回空");
    }

    private static Document doc(String docId, String text) {
        return new Document(DocumentMetadata.builder()
                .content(TextBlock.builder().text(text).build())
                .docId(docId)
                .chunkId(docId + "_c0")
                .build());
    }
}
