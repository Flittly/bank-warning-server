package com.yangtze.bankwarning.ai.config;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangtze.bankwarning.ai.middleware.ReasoningTraceMiddleware;
import com.yangtze.bankwarning.ai.service.BatchEmbeddingClient;
import com.yangtze.bankwarning.ai.service.HarnessAgentFactory;
import com.yangtze.bankwarning.ai.service.KnowledgeService;
import com.yangtze.bankwarning.ai.service.NacosSkillRepositoryHolder;
import com.yangtze.bankwarning.ai.service.PdfService;
import com.yangtze.bankwarning.ai.service.RerankClient;
import com.yangtze.bankwarning.ai.service.SkillVersionService;
import com.yangtze.bankwarning.ai.service.TaskContextService;
import com.yangtze.bankwarning.ai.service.ToolResultSpillStore;
import com.yangtze.bankwarning.ai.service.VisualizationService;
import com.yangtze.bankwarning.ai.service.WeatherService;
import com.yangtze.bankwarning.ai.tool.KnowledgeQueryTool;
import com.yangtze.bankwarning.ai.middleware.ChatUsageMiddleware;
import com.yangtze.bankwarning.ai.tool.PdfTools;
import com.yangtze.bankwarning.ai.tool.ReportPatchTools;
import com.yangtze.bankwarning.ai.tool.RiskDataTools;
import com.yangtze.bankwarning.ai.tool.SpillReadTools;
import com.yangtze.bankwarning.ai.tool.TaskLookupTools;
import com.yangtze.bankwarning.ai.tool.VisualizationTools;
import com.yangtze.bankwarning.ai.tool.WeatherTools;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.core.embedding.EmbeddingModel;
import io.agentscope.core.embedding.dashscope.DashScopeTextEmbedding;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.core.rag.exception.VectorStoreException;
import io.agentscope.core.rag.store.PgVectorStore;
import io.agentscope.core.rag.store.VDBStoreBase;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.repository.ClasspathSkillRepository;
import io.agentscope.core.skill.util.MarkdownSkillParser;
import io.agentscope.core.tool.Toolkit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Configuration
public class AgentScopeConfig {

    private static final Logger log = LoggerFactory.getLogger(AgentScopeConfig.class);

    @Bean
    public Model deepseekModel(
            @Value("${agentscope.openai.api-key:${DEEPSEEK_API_KEY:}}") String apiKey,
            @Value("${agentscope.openai.base-url:${DEEPSEEK_BASE_URL:https://api.deepseek.com}}") String baseUrl,
            @Value("${agentscope.openai.model-name:${DEEPSEEK_MODEL:deepseek-flash}}") String modelName) {
        return OpenAIChatModel.builder()
                .apiKey(apiKey)
                .baseUrl(baseUrl + "/v1/")
                .modelName(modelName)
                .stream(true)
                .build();
    }

    @Bean
    public EmbeddingModel embeddingModel(
            @Value("${agentscope.dashscope.api-key:}") String apiKey,
            @Value("${agentscope.dashscope.embedding-model-name:text-embedding-v4}") String modelName,
            @Value("${agentscope.dashscope.embedding-dimensions:1024}") int dimensions) {
        log.info("[config] DashScope apiKey={}, modelName={}, dimensions={}",
                maskSecret(apiKey), modelName, dimensions);

        // DashScopeTextEmbedding.build() 对空 apiKey 会直接抛 IllegalStateException，
        // 而本方法是启动期 @Bean。若不兜底，「清空 key」这一运维动作会让整个应用起不来。
        // 这里降级为「构造成功、调用即报错」的占位实现：启动不受影响，
        // 知识库相关接口在真正被调用时返回明确原因。
        if (apiKey == null || apiKey.isBlank()) {
            log.warn("[config] DashScope apiKey 未配置，知识库（向量嵌入/检索）将不可用；"
                    + "应用其余功能不受影响。设置环境变量 DASHSCOPE_API_KEY 可启用。");
            return new UnconfiguredEmbeddingModel(dimensions);
        }

        return DashScopeTextEmbedding.builder()
                .apiKey(apiKey)
                .modelName(modelName)
                .dimensions(dimensions)
                .build();
    }

    /**
     * 阶段 7：入库批量嵌入客户端。
     *
     * <p>与 {@link #embeddingModel} 是两个独立 Bean，刻意不复用：
     * {@code EmbeddingModel} 的接口只有单条 {@code embed(ContentBlock)}，
     * 而本 Bean 直接持有 DashScope SDK，一次能送 10 条。检索侧（一条 query）
     * 继续用 {@code EmbeddingModel}，只有入库（一段上传 N 段）走这里。
     *
     * <p>三条「不启用」的分支都返回 {@code disabled} 实例，而不是不注册 Bean：
     * 后者会让 {@code KnowledgeService} 的构造器注入失败、应用起不来。
     * 关闭态同样保证 {@code addDocuments} 退回改造前的逐段循环。
     */
    @Bean
    public BatchEmbeddingClient batchEmbeddingClient(
            @Value("${agentscope.dashscope.api-key:}") String apiKey,
            @Value("${agentscope.dashscope.embedding-model-name:text-embedding-v4}") String modelName,
            @Value("${agentscope.dashscope.embedding-dimensions:1024}") int dimensions,
            @Value("${agentscope.dashscope.base-url:}") String baseUrl,
            EmbeddingBatchProperties batchProps) {
        if (apiKey == null || apiKey.isBlank()) {
            log.warn("[config] DashScope apiKey 未配置，批量嵌入同样不可用（与 embeddingModel 同一原因）");
            return BatchEmbeddingClient.disabled(batchProps);
        }
        if (!batchProps.enabled) {
            log.info("[config] 批量嵌入未启用（app.ai.rag.batch-embedding-enabled=false），"
                    + "入库仍走逐段串行");
            return BatchEmbeddingClient.disabled(batchProps);
        }
        log.info("[config] 批量嵌入已启用：{} 条/批，{} 并发，单批 {}ms，总预算 {}ms",
                batchProps.batchSize, batchProps.concurrency,
                batchProps.batchTimeoutMs, batchProps.ingestBudgetMs);
        return BatchEmbeddingClient.dashscope(apiKey, modelName, dimensions, baseUrl, batchProps);
    }

    /**
     * 阶段 8：rerank 精排客户端。
     *
     * <p>与 {@link #batchEmbeddingClient} 同样是「不启用也返回对象」：
     * 不注册 Bean 会让 {@code KnowledgeService} 注入失败、应用起不来。
     * 关闭态对象保证检索路径一行都不多走，与阶段 7 逐字一致。
     */
    @Bean
    public RerankClient rerankClient(
            @Value("${agentscope.dashscope.api-key:}") String apiKey,
            RerankProperties rerankProps) {
        if (apiKey == null || apiKey.isBlank()) {
            log.warn("[config] DashScope apiKey 未配置，rerank 不可用（与 embeddingModel 同一原因）");
            return RerankClient.disabled(rerankProps);
        }
        if (!rerankProps.enabled) {
            log.info("[config] rerank 未启用（app.ai.rag.rerank-enabled=false），检索走粗排顺序");
            return RerankClient.disabled(rerankProps);
        }
        log.info("[config] rerank 已启用：model={}, 候选池={}, 阈值={}",
                rerankProps.model, rerankProps.candidatePool, rerankProps.scoreThreshold);
        return RerankClient.dashscope(apiKey, rerankProps);
    }

    /**
     * 密钥只报「有没有配 / 多长 / 末 4 位」，不报前缀。
     *
     * <p>原来打的是前 8 位（形如 {@code sk-10359...}）：{@code sk-} 前缀本身是固定的，
     * 等于白送 5 位有效字符；而这类启动日志通常会被 ELK / 云日志原样采走。
     * 末 4 位够用来核「线上到底加载了哪把 key」，又不构成实质泄露。
     */
    private static String maskSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            return "unset";
        }
        String value = secret.trim();
        if (value.length() <= 8) {
            return "set(len=" + value.length() + ")";
        }
        return "set(len=" + value.length() + ",tail=" + value.substring(value.length() - 4) + ")";
    }

    @Bean
    public VDBStoreBase vectorStore(
            @Value("${agentscope.vector.dimensions:1024}") int dimensions,
            @Value("${agentscope.vector.pgvector.jdbc-url:${BANK_DB_URL:jdbc:postgresql://localhost:5432/bank_risk_db}}") String jdbcUrl,
            @Value("${agentscope.vector.pgvector.username:${BANK_DB_USERNAME:postgres}}") String username,
            @Value("${agentscope.vector.pgvector.password:${BANK_DB_PASSWORD:123456}}") String password,
            @Value("${agentscope.vector.pgvector.schema:public}") String schema,
            @Value("${agentscope.vector.pgvector.table-name:ai_knowledge_store}") String tableName) {
        try {
            return PgVectorStore.builder()
                    .jdbcUrl(jdbcUrl)
                    .username(username)
                    .password(password)
                    .schema(schema)
                    .tableName(tableName)
                    .dimensions(dimensions)
                    .distanceType(PgVectorStore.DistanceType.COSINE)
                    .build();
        } catch (VectorStoreException e) {
            throw new RuntimeException("Failed to initialize pgvector store", e);
        }
    }

    @Bean
    public ObjectMapper objectMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.configure(JsonParser.Feature.ALLOW_NON_NUMERIC_NUMBERS, true);
        return mapper;
    }

    @Bean
    public RiskDataTools riskDataTools(JdbcTemplate jdbcTemplate, ToolResultSpillStore spillStore) {
        return new RiskDataTools(jdbcTemplate, spillStore);
    }

    @Bean
    public VisualizationTools visualizationTools(VisualizationService vizService,
                                                 TaskContextService taskContextService) {
        // 出图服务按 id 直接取数、自己不做归属判断，所以工具层必须前置挡一道
        return new VisualizationTools(vizService, taskContextService);
    }

    @Bean
    public WeatherTools weatherTools(WeatherService weatherService) {
        return new WeatherTools(weatherService);
    }

    @Bean
    public PdfTools pdfTools(PdfService pdfService, ToolResultSpillStore spillStore) {
        return new PdfTools(pdfService, spillStore);
    }

    @Bean
    public SpillReadTools spillReadTools(ToolResultSpillStore spillStore) {
        return new SpillReadTools(spillStore);
    }

    @Bean
    public ReportPatchTools reportPatchTools(
            @Value("${app.ai.visualization.output-dir:visualization/output}") String outputDir) {
        return new ReportPatchTools(Path.of(outputDir, "reports"));
    }

    @Bean
    public KnowledgeQueryTool knowledgeQueryTool(KnowledgeService knowledgeService) {
        return new KnowledgeQueryTool(knowledgeService);
    }

    /**
     * 任务上下文服务：把「用户拖进对话的任务」和「按名字搜任务」两条入口合到一处，
     * SQL 与文案只有一份（{@code search_tasks} 工具和对话 prompt 用的是同一段实现）。
     */
    @Bean
    public TaskContextService taskContextService(JdbcTemplate jdbcTemplate) {
        return new TaskContextService(jdbcTemplate);
    }

    @Bean
    public TaskLookupTools taskLookupTools(TaskContextService taskContextService) {
        return new TaskLookupTools(taskContextService);
    }

    @Bean
    public Toolkit reportToolkit(RiskDataTools riskDataTools,
                                 VisualizationTools visualizationTools,
                                 WeatherTools weatherTools,
                                 PdfTools pdfTools,
                                 KnowledgeQueryTool knowledgeQueryTool,
                                 TaskLookupTools taskLookupTools,
                                 SpillReadTools spillReadTools,
                                 ReportPatchTools reportPatchTools) {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(riskDataTools);
        toolkit.registerTool(visualizationTools);
        toolkit.registerTool(weatherTools);
        toolkit.registerTool(pdfTools);
        toolkit.registerTool(knowledgeQueryTool);
        // 必须注册：它是唯一能把任务名换成 task_id 的工具，缺了它模型只能编 id
        toolkit.registerTool(taskLookupTools);
        // P1：大结果溢出按需读取工具（与 ToolResultSpillStore 配套）
        toolkit.registerTool(spillReadTools);
        // Phase 3：章节级局部报告编辑工具（Pi edit 原语 + 快照保护，替代破坏性全量覆写）
        toolkit.registerTool(reportPatchTools);
        return toolkit;
    }

    @Bean
    public List<AgentSkillRepository> agentSkillRepositories(
            Toolkit reportToolkit,
            ObjectProvider<NacosSkillRepositoryHolder> nacosHolderProvider,
            SkillVersionService skillVersionService) throws Exception {
        List<AgentSkillRepository> repos = new ArrayList<>();
        Set<String> registered = new HashSet<>();

        ClasspathSkillRepository classpathRepo = new ClasspathSkillRepository("skills");
        for (AgentSkill skill : classpathRepo.getAllSkills()) {
            String name = skill.getName();
            if (registered.add(name)) {
                materializeSafe(skillVersionService, skill);
                log.info("[SkillRepo] registered local: {}", name);
            } else {
                log.warn("[SkillRepo] duplicate local skill skipped: {}", name);
            }
        }
        repos.add(classpathRepo);

        NacosSkillRepositoryHolder nacosHolder = nacosHolderProvider.getIfAvailable();
        if (nacosHolder != null && nacosHolder.isAvailable()) {
            for (AgentSkill skill : nacosHolder.getRepository().getAllSkills()) {
                String name = skill.getName();
                if (registered.add(name)) {
                    materializeSafe(skillVersionService, skill);
                    log.info("[SkillRepo] registered nacos: {}", name);
                } else {
                    log.info("[SkillRepo] nacos skill '{}' skipped (local has higher priority)", name);
                }
            }
            repos.add(nacosHolder.getRepository());
        } else {
            log.info("[SkillRepo] Nacos not configured or unreachable, using local skills only");
        }
        return repos;
    }

    /**
     * 把 classpath（或 Nacos）里的 skill 物化到 .skills-cache/&lt;skill&gt;/&lt;version&gt;/。
     *
     * <p>关键点：框架的 {@code skill.getResources()} <b>按设计不含 SKILL.md</b>
     * （{@code SkillFileSystemHelper.isValidResource} 里明确把 SKILL.md 排除），
     * 框架是把 SKILL.md 拆成两半存放的：
     * <ul>
     *   <li>{@code getMetadata()}   —— frontmatter（name / version / permissions / output …）</li>
     *   <li>{@code getSkillContent()} —— 只有正文，不含 frontmatter</li>
     * </ul>
     *
     * <p>所以这里必须用框架自己的 {@link MarkdownSkillParser#generate} 把两半拼回完整
     * SKILL.md 再传下去（它内部对 metadata 整表 YAML dump，version/permissions 一个不丢；
     * 手工拼串只留 name + description，会让权限声明蒸发）。
     *
     * <p>若省掉这一步，版本目录里就没有 SKILL.md，会连锁导致三件事同时坏掉：
     * 版本号解析不出（退成 0.0.0）、权限元数据读不到（审批页显示无权限）、
     * {@code hasVersion()} 恒为 false（激活按钮永久失效 + 每次列技能刷 WARN）。
     */
    private void materializeSafe(SkillVersionService skillVersionService, AgentSkill skill) {
        try {
            String fullSkillMd = composeSkillMd(skill);
            skillVersionService.registerResources(skill.getName(), skill.getResources(),
                    fullSkillMd, "classpath", "system");
        } catch (Exception e) {
            log.error("[SkillRepo] 物化失败 {}: {}", skill.getName(), e.getMessage());
        }
    }

    /** 用框架正规 API 把 metadata + 正文拼回完整 SKILL.md；内容缺失时返回 null（由下层决定是否补写）。 */
    private static String composeSkillMd(AgentSkill skill) {
        String content = skill.getSkillContent();
        Map<String, Object> meta = skill.getMetadata();
        if ((content == null || content.isBlank()) && (meta == null || meta.isEmpty())) {
            return null;
        }
        return MarkdownSkillParser.generate(meta == null ? Map.of() : meta, content == null ? "" : content);
    }

    @Bean
    @Qualifier("chatAgent")
    public HarnessAgent chatAgent(Model deepseekModel, Toolkit reportToolkit,
                                  List<AgentSkillRepository> agentSkillRepositories,
                                  HarnessAgentFactory agentFactory) {
        Path wsPath = Path.of(".agentscope", "workspace", "chat").toAbsolutePath();
        return agentFactory.createChatAgent(
                "ChatAgent", "chat-agent", deepseekModel, reportToolkit, agentSkillRepositories, wsPath);
    }
}
