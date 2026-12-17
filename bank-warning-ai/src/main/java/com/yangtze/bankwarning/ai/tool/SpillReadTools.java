package com.yangtze.bankwarning.ai.tool;

import com.yangtze.bankwarning.ai.context.AiCaller;
import com.yangtze.bankwarning.ai.service.ToolResultSpillStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

/**
 * 按需翻阅已溢出大结果的工具：当工具输出超过内联阈值被存入 {@link ToolResultSpillStore} 时，
 * 模型通过本工具按关键词或行号范围精准拉取所需片段。
 */
public class SpillReadTools {

    private final ToolResultSpillStore spillStore;

    public SpillReadTools(ToolResultSpillStore spillStore) {
        this.spillStore = spillStore;
    }

    @Tool(name = "read_spilled_result",
            description = "读取因篇幅过长而溢出存储的工具结果（spill_id）。支持按关键词（keyword）精准搜索或按起始行号（start_line）分页查看，避免遗漏关键断面或章节细节。")
    public String readSpilledResult(
            @ToolParam(name = "spill_id", description = "溢出提示中给出的 spill_id，例如 spill_a1b2c3d4e5") String spillId,
            @ToolParam(name = "keyword", description = "可选：按关键词检索命中行及其上下文（优先于分页）", required = false) String keyword,
            @ToolParam(name = "start_line", description = "可选：1-based 起始行号，默认 1", required = false) Integer startLine,
            @ToolParam(name = "max_lines", description = "可选：最多返回行数，默认 60，最大 200", required = false) Integer maxLines,
            AiCaller caller) {
        if (keyword != null && !keyword.isBlank()) {
            return spillStore.search(spillId, keyword, 2, caller);
        }
        int start = startLine == null ? 1 : startLine;
        int limit = maxLines == null ? 60 : maxLines;
        return spillStore.readRange(spillId, start, limit, caller);
    }
}
