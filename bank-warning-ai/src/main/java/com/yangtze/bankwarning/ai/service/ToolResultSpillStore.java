package com.yangtze.bankwarning.ai.service;

import com.yangtze.bankwarning.ai.context.AiCaller;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 大结果溢出仓库（SpillStore）：有界 + 带过期时间（TTL）+ 按 {@code userId} 强校验的内存缓存。
 *
 * <p>当工具返回超长文本（如长篇 PDF 提取结果、上百个断面的风险评估明细）时，
 * 避免直接全量塞进对话历史导致上下文超限、稀释关键指令或后续每轮重复烧 Token：
 * <ol>
 *   <li>完整原文存入本仓库并绑定 {@code ownerUserId}，生成唯一 {@code spill_id}；</li>
 *   <li>返回给模型的仅为「结构化元信息 + 头部/尾部预览 + 按需读取指引」；</li>
 *   <li>模型如需查阅中间细节，通过 {@code read_spilled_result} 工具按行范围或关键词精准拉取。</li>
 * </ol>
 *
 * <p>安全纪律：读取与搜索严格执行 fail-closed 归属校验（{@link AiCaller#allowsOwner(Long)}），
 * 无权与不存在返回同一话术，防止跨用户枚举 {@code spill_id}。
 */
@Service
public class ToolResultSpillStore {

    private static final Logger log = LoggerFactory.getLogger(ToolResultSpillStore.class);

    public static final String SPILL_NOT_FOUND_MESSAGE =
            "未找到对应的溢出结果：该记录可能已过期清理，或当前账号无权访问。";
    private static final java.util.regex.Pattern LEADING_EVIDENCE_ID =
            java.util.regex.Pattern.compile("^\\s*\\[([KR]\\d+)]");

    private final int maxInlineChars;
    private final int headPreviewChars;
    private final int tailPreviewChars;
    private final int maxReadChars;
    private final Duration ttl;
    private final int maxEntries;
    private final long maxTotalChars;

    private final ConcurrentHashMap<String, SpillEntry> entries = new ConcurrentHashMap<>();
    private final AtomicLong totalChars = new AtomicLong(0);

    @Autowired
    public ToolResultSpillStore(
            @Value("${app.ai.spill.max-inline-chars:6000}") int maxInlineChars,
            @Value("${app.ai.spill.head-preview-chars:1500}") int headPreviewChars,
            @Value("${app.ai.spill.tail-preview-chars:500}") int tailPreviewChars,
            @Value("${app.ai.spill.max-read-chars:4000}") int maxReadChars,
            @Value("${app.ai.spill.ttl-minutes:30}") long ttlMinutes,
            @Value("${app.ai.spill.max-entries:128}") int maxEntries,
            @Value("${app.ai.spill.max-total-chars:20000000}") long maxTotalChars) {
        this.maxInlineChars = Math.max(500, maxInlineChars);
        this.headPreviewChars = Math.max(200, Math.min(headPreviewChars, this.maxInlineChars / 2));
        this.tailPreviewChars = Math.max(100, Math.min(tailPreviewChars, this.maxInlineChars / 4));
        this.maxReadChars = Math.max(500, maxReadChars);
        this.ttl = Duration.ofMinutes(Math.max(1, ttlMinutes));
        this.maxEntries = Math.max(8, maxEntries);
        this.maxTotalChars = Math.max(100_000L, maxTotalChars);
    }

    /** 便于单测使用默认阈值构造。 */
    public static ToolResultSpillStore defaults() {
        return new ToolResultSpillStore(6000, 1500, 500, 4000, 30, 128, 20_000_000L);
    }

    /**
     * 若 {@code rawContent} 超过内联阈值，则存入溢出仓库并返回紧凑预览载荷；否则原样返回。
     */
    public String spillIfNeeded(String sourceLabel, String rawContent, AiCaller caller) {
        if (rawContent == null || rawContent.length() <= maxInlineChars) {
            return rawContent;
        }
        AiCaller who = AiCaller.orAnonymous(caller);
        String label = (sourceLabel == null || sourceLabel.isBlank()) ? "tool" : sourceLabel.strip();
        String head = rawContent.substring(0, Math.min(headPreviewChars, rawContent.length()));
        int tailStart = Math.max(head.length(), rawContent.length() - tailPreviewChars);
        String tail = rawContent.substring(tailStart);

        // 未认证或无明确 userId（例如纯管理员离线调用）时，仅截断预览、不写入共享溢出桶（fail-closed）
        if (!who.isAuthenticated() || who.userId() == null) {
            return "[结果过长已截断 | 来源=" + label + " | 总计 " + rawContent.length() + " 字符]\n"
                    + "--- 头部预览 ---\n" + head + "\n"
                    + "--- 尾部预览 ---\n" + tail;
        }

        Instant now = Instant.now();
        evictExpired(now);
        evictForCapacity(rawContent.length());

        List<String> lines = splitLines(rawContent);
        String evidenceId = extractLeadingEvidenceId(rawContent);
        String spillId = "spill_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        SpillEntry entry = new SpillEntry(
                spillId,
                who.userId(),
                label,
                evidenceId,
                lines,
                rawContent.length(),
                now,
                now.plus(ttl));
        entries.put(spillId, entry);
        totalChars.addAndGet(entry.charLength);

        log.info("[spill] stored spillId={}, source={}, evidenceId={}, userId={}, chars={}, lines={}",
                spillId, label, evidenceId, who.userId(), entry.charLength, lines.size());

        String evidenceTag = evidenceId.isEmpty() ? "" : " | 证据编号=[" + evidenceId + "]";
        return "[结果已溢出存储 | spill_id=" + spillId
                + " | 来源=" + label
                + evidenceTag
                + " | 总计 " + entry.charLength + " 字符 / " + lines.size() + " 行]\n"
                + "--- 头部预览 ---\n" + head + "\n"
                + "--- 尾部预览 ---\n" + tail + "\n"
                + "[按需读取提示] 中间内容已省略，切勿猜测省略部分。"
                + "如需查看特定段落、断面或关键词，请调用 read_spilled_result("
                + "spill_id=\"" + spillId + "\", keyword=\"关键词\") "
                + "或 read_spilled_result(spill_id=\"" + spillId + "\", start_line=1, max_lines=60)。";
    }

    /**
     * 按 1-based 行号分页读取溢出内容。
     */
    public String readRange(String spillId, int startLine, int maxLines, AiCaller caller) {
        SpillEntry entry = lookupOwned(spillId, caller);
        if (entry == null) {
            AiCaller who = AiCaller.orAnonymous(caller);
            return who.isAuthenticated() ? SPILL_NOT_FOUND_MESSAGE : AiCaller.ANONYMOUS_MESSAGE;
        }

        int totalLines = entry.lines.size();
        int safeStart = Math.max(1, startLine);
        if (safeStart > totalLines) {
            return "[spill_id=" + entry.spillId + "] 起始行 " + safeStart
                    + " 超出总行数（共 " + totalLines + " 行）。";
        }
        int safeMaxLines = Math.max(1, Math.min(maxLines <= 0 ? 60 : maxLines, 200));

        StringBuilder sb = new StringBuilder();
        int endLine = safeStart - 1;
        boolean charCapped = false;
        for (int lineNo = safeStart; lineNo <= totalLines && (lineNo - safeStart) < safeMaxLines; lineNo++) {
            String formatted = lineNo + ": " + entry.lines.get(lineNo - 1) + "\n";
            if (sb.length() + formatted.length() > maxReadChars && sb.length() > 0) {
                charCapped = true;
                break;
            }
            sb.append(formatted);
            endLine = lineNo;
        }

        String evidenceTag = entry.evidenceId.isEmpty() ? "" : " | 证据编号=[" + entry.evidenceId + "]";
        String header = "[spill_id=" + entry.spillId + " | 来源=" + entry.sourceLabel
                + evidenceTag
                + " | 第 " + safeStart + "-" + endLine + " 行 / 共 " + totalLines + " 行"
                + (charCapped ? "（已达单次读取字符上限，可续读后续行）" : "") + "]\n";
        return header + sb;
    }

    /**
     * 在溢出内容中按关键词检索（大小写不敏感），返回命中行及前后上下文。
     */
    public String search(String spillId, String keyword, int contextLines, AiCaller caller) {
        SpillEntry entry = lookupOwned(spillId, caller);
        if (entry == null) {
            AiCaller who = AiCaller.orAnonymous(caller);
            return who.isAuthenticated() ? SPILL_NOT_FOUND_MESSAGE : AiCaller.ANONYMOUS_MESSAGE;
        }
        if (keyword == null || keyword.isBlank()) {
            return readRange(spillId, 1, 60, caller);
        }

        String needle = keyword.strip().toLowerCase(Locale.ROOT);
        int ctx = Math.max(0, Math.min(contextLines, 5));
        int totalLines = entry.lines.size();
        List<Integer> matchedLineIdx = new ArrayList<>();
        for (int i = 0; i < totalLines; i++) {
            if (entry.lines.get(i).toLowerCase(Locale.ROOT).contains(needle)) {
                matchedLineIdx.add(i);
            }
        }
        if (matchedLineIdx.isEmpty()) {
            return "[spill_id=" + entry.spillId + " | 共 " + totalLines + " 行] 未检索到包含「"
                    + keyword.strip() + "」的内容。可换关键词或用 start_line 分页查看。";
        }

        StringBuilder sb = new StringBuilder();
        int lastPrinted = -1;
        int shownMatches = 0;
        boolean capped = false;
        for (int idx : matchedLineIdx) {
            int from = Math.max(0, idx - ctx);
            int to = Math.min(totalLines - 1, idx + ctx);
            if (from > lastPrinted + 1 && lastPrinted >= 0) {
                sb.append("---\n");
            }
            for (int i = Math.max(from, lastPrinted + 1); i <= to; i++) {
                String line = (i + 1) + ": " + entry.lines.get(i) + "\n";
                if (sb.length() + line.length() > maxReadChars && sb.length() > 0) {
                    capped = true;
                    break;
                }
                sb.append(line);
                lastPrinted = i;
            }
            if (capped) {
                break;
            }
            shownMatches++;
        }

        String evidenceTag = entry.evidenceId.isEmpty() ? "" : " | 证据编号=[" + entry.evidenceId + "]";
        String header = "[spill_id=" + entry.spillId + evidenceTag + " | 关键词=\"" + keyword.strip() + "\""
                + " | 共命中 " + matchedLineIdx.size() + " 处（展示 " + shownMatches + " 处）"
                + (capped ? "（已达单次字符上限）" : "") + "]\n";
        return header + sb;
    }

    /** 仅测试观测用：当前缓存条目数。 */
    public int size() {
        evictExpired(Instant.now());
        return entries.size();
    }

    private SpillEntry lookupOwned(String spillId, AiCaller caller) {
        AiCaller who = AiCaller.orAnonymous(caller);
        if (!who.isAuthenticated() || spillId == null || spillId.isBlank()) {
            return null;
        }
        SpillEntry entry = entries.get(spillId.strip());
        if (entry == null) {
            return null;
        }
        if (Instant.now().isAfter(entry.expiresAt)) {
            removeEntry(entry.spillId);
            return null;
        }
        if (!who.allowsOwner(entry.ownerUserId)) {
            return null;
        }
        return entry;
    }

    private void evictExpired(Instant now) {
        for (Map.Entry<String, SpillEntry> e : entries.entrySet()) {
            if (now.isAfter(e.getValue().expiresAt)) {
                removeEntry(e.getKey());
            }
        }
    }

    private void evictForCapacity(int incomingChars) {
        while (entries.size() >= maxEntries || (totalChars.get() + incomingChars > maxTotalChars && !entries.isEmpty())) {
            SpillEntry oldest = entries.values().stream()
                    .min(Comparator.comparing(e -> e.createdAt))
                    .orElse(null);
            if (oldest == null) {
                break;
            }
            removeEntry(oldest.spillId);
        }
    }

    private void removeEntry(String spillId) {
        SpillEntry removed = entries.remove(spillId);
        if (removed != null) {
            totalChars.addAndGet(-removed.charLength);
        }
    }

    private static List<String> splitLines(String text) {
        String[] raw = text.split("\\R", -1);
        List<String> lines = new ArrayList<>(raw.length);
        for (String line : raw) {
            lines.add(line);
        }
        return lines;
    }

    private static String extractLeadingEvidenceId(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        var m = LEADING_EVIDENCE_ID.matcher(text);
        return m.find() ? m.group(1) : "";
    }

    private record SpillEntry(
            String spillId,
            Long ownerUserId,
            String sourceLabel,
            String evidenceId,
            List<String> lines,
            int charLength,
            Instant createdAt,
            Instant expiresAt) {
    }
}
