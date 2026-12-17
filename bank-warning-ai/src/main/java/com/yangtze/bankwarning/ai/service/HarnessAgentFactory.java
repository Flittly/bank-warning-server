package com.yangtze.bankwarning.ai.service;

import com.yangtze.bankwarning.ai.middleware.ChatUsageMiddleware;
import com.yangtze.bankwarning.ai.middleware.ReasoningTraceMiddleware;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.Model;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.memory.MemoryConfig;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 统一 Agent 装配工厂（DSH 单源装配思想 + AgentScope 运行载体）。
 *
 * <p>收敛默认聊天 Agent、用户动态切换模型 Agent、报告撰写 MiniAgent 与工作台编排 Agent 的装配，
 * 消除 {@code AgentScopeConfig} 与 {@code ModelService} 各自拷贝 Builder 导致的配置漂移
 * （例如切自定义模型后漏挂 {@link ReasoningTraceMiddleware} 导致工具审计事件静默丢失）。
 */
@Component
public class HarnessAgentFactory {

    private static final int DEFAULT_CHAT_MAX_ITERS = 15;
    private static final int DEFAULT_WORKBENCH_MAX_ITERS = 20;

    private final ReasoningTraceMiddleware chatTraceMiddleware;
    private final ReasoningTraceMiddleware reportTraceMiddleware;
    private final ChatUsageMiddleware usageMiddleware;
    private final List<MiddlewareBase> chatExtensionMiddlewares;

    @Autowired
    public HarnessAgentFactory(
            @Qualifier("chatTraceMiddleware") ReasoningTraceMiddleware chatTraceMiddleware,
            @Qualifier("reportTraceMiddleware") ReasoningTraceMiddleware reportTraceMiddleware,
            ObjectProvider<MiddlewareBase> extensionMiddlewares) {
        this(chatTraceMiddleware, reportTraceMiddleware, collectExtensions(
                extensionMiddlewares, chatTraceMiddleware, reportTraceMiddleware));
    }

    /** 便于单测直构造的工厂构造器。 */
    public HarnessAgentFactory(
            ReasoningTraceMiddleware chatTraceMiddleware,
            ReasoningTraceMiddleware reportTraceMiddleware,
            List<MiddlewareBase> chatExtensionMiddlewares) {
        this.chatTraceMiddleware = chatTraceMiddleware != null ? chatTraceMiddleware : new ReasoningTraceMiddleware();
        this.reportTraceMiddleware = reportTraceMiddleware != null ? reportTraceMiddleware : new ReasoningTraceMiddleware();
        this.usageMiddleware = new ChatUsageMiddleware();
        this.chatExtensionMiddlewares = chatExtensionMiddlewares == null
                ? List.of()
                : chatExtensionMiddlewares.stream()
                        .sorted(Comparator.comparingInt(MiddlewareBase::order))
                        .toList();
    }

    private static List<MiddlewareBase> collectExtensions(
            ObjectProvider<MiddlewareBase> provider,
            ReasoningTraceMiddleware chatTrace,
            ReasoningTraceMiddleware reportTrace) {
        if (provider == null) {
            return List.of();
        }
        List<MiddlewareBase> extras = new ArrayList<>();
        provider.orderedStream().forEach(mw -> {
            if (mw != null
                    && mw != chatTrace
                    && mw != reportTrace
                    && !(mw instanceof ReasoningTraceMiddleware)
                    && !(mw instanceof ChatUsageMiddleware)) {
                extras.add(mw);
            }
        });
        return extras;
    }

    /**
     * 统一装配对话轨 {@link HarnessAgent}（默认模型与动态自定义模型共用同一份中间件链与安全开关）。
     */
    public HarnessAgent createChatAgent(
            String name,
            String agentId,
            Model model,
            Toolkit toolkit,
            List<AgentSkillRepository> skillRepositories,
            Path workspace) {
        Path wsPath = workspace != null
                ? workspace.toAbsolutePath().normalize()
                : Path.of(".agentscope", "workspace", "chat").toAbsolutePath();
        HarnessAgent.Builder builder = HarnessAgent.builder()
                .name(name)
                .agentId(agentId)
                .model(model)
                .workspace(wsPath)
                .abstractFilesystem(new LocalFilesystem(wsPath))
                .toolkit(toolkit)
                .skillRepositories(skillRepositories != null ? skillRepositories : List.of())
                .middleware(chatTraceMiddleware)
                .middleware(usageMiddleware)
                .maxIters(DEFAULT_CHAT_MAX_ITERS)
                .memory(MemoryConfig.builder()
                        .flushTrigger(MemoryConfig.FlushTrigger.throttled(Duration.ofMinutes(5)))
                        .sessionRetentionDays(36500)
                        .build())
                .disableFilesystemTools()
                .disableShellTool()
                .disableSubagents();
        for (MiddlewareBase extra : chatExtensionMiddlewares) {
            builder.middleware(extra);
        }
        return builder.build();
    }

    /**
     * 统一装配报告轨单步 {@link ReActAgent}（无本地文件记忆污染，带追踪与预算/遥测中间件）。
     */
    public ReActAgent createReportMiniAgent(
            String name,
            Model model,
            Toolkit toolkit,
            List<AgentSkillRepository> skillRepositories,
            String sysPrompt,
            int maxIters) {
        ReActAgent.Builder builder = ReActAgent.builder()
                .name(name)
                .sysPrompt(sysPrompt)
                .model(model)
                .toolkit(toolkit != null ? toolkit : new Toolkit())
                .skillRepositories(skillRepositories != null ? skillRepositories : List.of())
                .middleware(reportTraceMiddleware)
                .middleware(usageMiddleware)
                .maxIters(Math.max(1, maxIters));
        return builder.build();
    }

    /**
     * 统一装配多智能体工作台编排器 {@link HarnessAgent}（统一补齐追踪与预算中间件，禁用壳与文件系统工具）。
     */
    public HarnessAgent createWorkbenchOrchestrator(
            Model model,
            Toolkit toolkit,
            List<AgentSkillRepository> skillRepositories,
            Path runWorkspace) {
        Path wsPath = runWorkspace.toAbsolutePath().normalize();
        HarnessAgent.Builder builder = HarnessAgent.builder()
                .name("总工程师")
                .model(model)
                .workspace(wsPath)
                .abstractFilesystem(new LocalFilesystem(wsPath))
                .toolkit(toolkit)
                .skillRepositories(skillRepositories != null ? skillRepositories : List.of())
                .middleware(chatTraceMiddleware)
                .middleware(usageMiddleware)
                .maxIters(DEFAULT_WORKBENCH_MAX_ITERS)
                .memory(MemoryConfig.builder()
                        .flushTrigger(MemoryConfig.FlushTrigger.throttled(Duration.ofMinutes(5)))
                        .sessionRetentionDays(7)
                        .build())
                .disableFilesystemTools()
                .disableShellTool();
        for (MiddlewareBase extra : chatExtensionMiddlewares) {
            builder.middleware(extra);
        }
        return builder.build();
    }

    public ReasoningTraceMiddleware chatTraceMiddleware() {
        return chatTraceMiddleware;
    }

    public ReasoningTraceMiddleware reportTraceMiddleware() {
        return reportTraceMiddleware;
    }
}
