package com.yangtze.bankwarning.ai.service;

import com.yangtze.bankwarning.ai.context.AiCaller;
import com.yangtze.bankwarning.ai.tool.PdfTools;
import com.yangtze.bankwarning.ai.tool.SpillReadTools;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@DisplayName("P1 大结果溢出（Spill）与失败隔离代际守卫测试")
class P1SpillAndFailureIsolationTest {

    private static final Pattern SPILL_ID = Pattern.compile("spill_id=(spill_[0-9a-f]+)");

    private static String extractSpillId(String spilledText) {
        Matcher m = SPILL_ID.matcher(spilledText);
        assertTrue(m.find(), "溢出返回文本中必须包含 spill_id: " + spilledText);
        return m.group(1);
    }

    @Test
    @DisplayName("低于阈值原样返回；超过阈值触发溢出，并支持按关键词与行号精准拉取")
    void spillAndReadBackByKeywordAndRange() {
        ToolResultSpillStore store = new ToolResultSpillStore(800, 200, 100, 600, 30, 16, 1_000_000L);
        SpillReadTools readTools = new SpillReadTools(store);
        AiCaller user1 = AiCaller.forUser(1L);

        // 小结果不溢出
        String small = "短结果：共 3 个断面";
        assertEquals(small, store.spillIfNeeded("query_risk_data", small, user1));
        assertEquals(0, store.size());

        // 构造超长文本，在中间埋入关键断面信息
        StringBuilder big = new StringBuilder();
        for (int i = 1; i <= 100; i++) {
            if (i == 55) {
                big.append("第55行：镇江段3号断面采用抛石护脚+生态袋护坡方案，实测坡比1:2.5\n");
            } else {
                big.append("第").append(i).append("行：常规断面监测记录数据占位内容 ABCDEFGHIJKLMNOPQRSTUVWXYZ\n");
            }
        }

        String preview = store.spillIfNeeded("process_pdf:extract_text.py", big.toString(), user1);
        assertTrue(preview.length() < big.length(), "溢出后预览应远短于原文");
        assertTrue(preview.contains("read_spilled_result"), "预览应提示模型调用按需读取工具");
        assertEquals(1, store.size());

        String spillId = extractSpillId(preview);

        // 按关键词精准拉取中间被省略的段落
        String searchRes = readTools.readSpilledResult(spillId, "镇江段3号断面", null, null, user1);
        assertTrue(searchRes.contains("抛石护脚+生态袋护坡方案"), "关键词搜索应命中第55行: " + searchRes);
        assertTrue(searchRes.contains("55:"), "应附带行号便于引用");

        // 按行号分页读取
        String pageRes = readTools.readSpilledResult(spillId, null, 54, 3, user1);
        assertTrue(pageRes.contains("54:") && pageRes.contains("55:") && pageRes.contains("56:"),
                "分页读取应覆盖指定行范围: " + pageRes);
    }

    @Test
    @DisplayName("SpillStore 严格执行 Owner Fencing：跨用户和匿名调用均 fail-closed 拒绝")
    void spillEnforcesOwnerFencing() {
        ToolResultSpillStore store = new ToolResultSpillStore(500, 150, 100, 600, 30, 16, 1_000_000L);
        AiCaller user1 = AiCaller.forUser(1L);
        AiCaller user2 = AiCaller.forUser(2L);

        String big = "敏感镇江段监测数据\n".repeat(120);
        String preview = store.spillIfNeeded("query_risk_data", big, user1);
        String spillId = extractSpillId(preview);

        // 用户 2 读取或搜索用户 1 的 spill_id 必须被拒绝，且返回与不存在一致的话术
        assertEquals(ToolResultSpillStore.SPILL_NOT_FOUND_MESSAGE,
                store.readRange(spillId, 1, 10, user2));
        assertEquals(ToolResultSpillStore.SPILL_NOT_FOUND_MESSAGE,
                store.search(spillId, "镇江", 1, user2));
        assertEquals(ToolResultSpillStore.SPILL_NOT_FOUND_MESSAGE,
                store.readRange("spill_not_exist", 1, 10, user2));

        // 匿名调用直接返回未登录提示
        assertEquals(AiCaller.ANONYMOUS_MESSAGE, store.readRange(spillId, 1, 10, null));
        assertEquals(AiCaller.ANONYMOUS_MESSAGE, store.search(spillId, "镇江", 1, AiCaller.anonymous()));

        // 管理员可审计读取
        assertTrue(store.readRange(spillId, 1, 5, AiCaller.forAdmin()).contains("敏感镇江段监测数据"));
    }

    @Test
    @DisplayName("SpillStore 超过条目容量上限时自动淘汰最老记录，防止内存泄漏")
    void spillEvictsOldestWhenCapacityReached() {
        ToolResultSpillStore store = new ToolResultSpillStore(500, 150, 100, 600, 30, 8, 1_000_000L);
        AiCaller user1 = AiCaller.forUser(1L);
        String big = "超长文本行内容\n".repeat(100);

        for (int i = 0; i < 15; i++) {
            store.spillIfNeeded("src-" + i, big, user1);
        }
        assertTrue(store.size() <= 8, "缓存条目数不能超过 maxEntries(8)，实际=" + store.size());
    }

    @Test
    @DisplayName("PdfTools 接入 SpillStore 后自动对超长提取文本溢出")
    void pdfToolsSpillsLargeOutput() {
        PdfService pdfService = mock(PdfService.class);
        ToolResultSpillStore store = new ToolResultSpillStore(600, 150, 100, 600, 30, 16, 1_000_000L);
        PdfTools pdfTools = new PdfTools(pdfService, store);
        AiCaller user7 = AiCaller.forUser(7L);

        String longPdf = "第一章 工程概况\n" + "正文占位行内容\n".repeat(120) + "结论：高风险岸段需优先抛石加固\n";
        when(pdfService.processPdf(anyString(), anyString(), anyString()))
                .thenReturn(Map.of("success", true, "content", longPdf));

        String result = pdfTools.processPdf("pdf", "extract_text.py", "/tmp/report.pdf", user7);
        String spillId = extractSpillId(result);
        assertTrue(result.contains("结果已溢出存储"));
        assertTrue(store.search(spillId, "优先抛石加固", 1, user7).contains("高风险岸段需优先抛石加固"));
    }

    @Test
    @DisplayName("ChatTurnAttemptStore 隔离失败/驳回会话代际，且按 userId 隔离审计记录")
    void attemptStoreQuarantinesDirtySessionAndIsolatesUsers() {
        ChatTurnAttemptStore attempts = new ChatTurnAttemptStore();

        // 正常会话返回原 sessionId
        assertEquals("sess-A", attempts.resolveRuntimeSessionId(1L, "sess-A"));
        assertEquals(0, attempts.currentEpoch(1L, "sess-A"));

        // 用户 1 的 sess-A 发生审稿驳回 -> 代际递增为 1，隔离底层脏记忆
        attempts.recordAndQuarantine(1L, "sess-A", "turn-1", "GROUNDED", "unknown-citation",
                "evidence review rejected", 1200L);
        assertEquals("sess-A#g1", attempts.resolveRuntimeSessionId(1L, "sess-A"));
        assertEquals(1, attempts.currentEpoch(1L, "sess-A"));

        // 用户 2 同名 sess-A 完全不受影响
        assertEquals("sess-A", attempts.resolveRuntimeSessionId(2L, "sess-A"));
        assertEquals(0, attempts.currentEpoch(2L, "sess-A"));

        // 审计记录按 userId 严格隔离，null 用户 fail-closed
        assertEquals(1, attempts.getAttemptsForUser(1L).size());
        assertEquals("unknown-citation", attempts.getAttemptsForUser(1L).get(0).status());
        assertTrue(attempts.getAttemptsForUser(2L).isEmpty());
        assertTrue(attempts.getAttemptsForUser(null).isEmpty());
    }
}
