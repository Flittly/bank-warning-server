package com.yangtze.bankwarning.ai.tool;

import com.yangtze.bankwarning.ai.context.AiCaller;
import com.yangtze.bankwarning.ai.service.PdfService;
import com.yangtze.bankwarning.ai.service.ToolResultSpillStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class PdfTools {

    private static final Logger log = LoggerFactory.getLogger(PdfTools.class);
    private final PdfService pdfService;
    private final ToolResultSpillStore spillStore;

    public PdfTools(PdfService pdfService) {
        this(pdfService, null);
    }

    public PdfTools(PdfService pdfService, ToolResultSpillStore spillStore) {
        this.pdfService = pdfService;
        this.spillStore = spillStore;
    }

    /**
     * 身份参数 {@code caller} 故意不加 {@code @ToolParam}：由框架从 {@code RuntimeContext}
     * 按类型注入，模型不可见也不可伪造；未认证时 fail-closed 直接拒绝。
     */
    @Tool(name = "process_pdf",
            description = "从已审批的本地/Nacos skill 仓库加载对应 skill 的 scripts 目录下的 Python 脚本处理 PDF/DOCX 文件。"
                    + "skillName 必填，脚本会从 .skills-cache/<skillName>/scripts/ 下查找。"
                    + "例如 pdf 技能支持 extract_text.py、extract_text_docling.py、extract_form_field_info.py；word 技能支持 extract_text_docx.py。")
    public String processPdf(
            @ToolParam(name = "skillName",
                    description = "Skill 名称，例如 pdf、word，必须与已注册的 skill 名一致") String skillName,
            @ToolParam(name = "scriptName",
                    description = "要执行的脚本文件名，例如 extract_text.py、extract_text_docling.py、extract_text_docx.py") String scriptName,
            @ToolParam(name = "filePath",
                    description = "PDF 文件的绝对路径") String filePath,
            AiCaller caller) {
        AiCaller who = AiCaller.orAnonymous(caller);
        log.info("[tool] process_pdf, skill={}, script={}, file={}, caller={}", skillName, scriptName, filePath, who);
        if (!who.isAuthenticated()) {
            return AiCaller.ANONYMOUS_MESSAGE;
        }
        var result = pdfService.processPdf(skillName, scriptName, filePath);
        if (Boolean.TRUE.equals(result.get("success"))) {
            String content = (String) result.get("content");
            return spillStore == null
                    ? content
                    : spillStore.spillIfNeeded("process_pdf:" + scriptName, content, who);
        }
        return "处理失败: " + result.get("error");
    }
}
