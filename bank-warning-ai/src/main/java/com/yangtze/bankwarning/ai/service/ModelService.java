package com.yangtze.bankwarning.ai.service;

import com.yangtze.bankwarning.ai.domain.po.AiModelPO;
import com.yangtze.bankwarning.ai.mapper.AiModelMapper;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class ModelService {

    private static final Logger log = LoggerFactory.getLogger(ModelService.class);
    private final AiModelMapper mapper;
    private final HarnessAgentFactory agentFactory;
    private final Map<String, Model> modelCache = new ConcurrentHashMap<>();
    private final Map<String, HarnessAgent> agentCache = new ConcurrentHashMap<>();

    public ModelService(AiModelMapper mapper) {
        this(mapper, new HarnessAgentFactory(null, null, List.of()));
    }

    @Autowired
    public ModelService(AiModelMapper mapper, HarnessAgentFactory agentFactory) {
        this.mapper = mapper;
        this.agentFactory = agentFactory != null
                ? agentFactory
                : new HarnessAgentFactory(null, null, List.of());
    }

    public List<AiModelPO> listModels() {
        return mapper.selectAll();
    }

    public AiModelPO addModel(String modelKey, String label, String apiKey, String baseUrl, String modelName) {
        AiModelPO po = new AiModelPO();
        po.setModelKey(modelKey);
        po.setLabel(label);
        po.setApiKey(apiKey);
        po.setBaseUrl(baseUrl);
        po.setModelName(modelName);
        po.setIsDefault(false);
        mapper.insert(po);
        return po;
    }

    public void deleteModel(String modelKey) {
        mapper.deleteByKey(modelKey);
        modelCache.remove(modelKey);
        agentCache.remove(modelKey);
    }

    public boolean updateModel(String modelKey, String label, String apiKey, String baseUrl, String modelName) {
        AiModelPO existing = mapper.selectByKey(modelKey);
        if (existing == null) return false;
        AiModelPO po = new AiModelPO();
        po.setModelKey(modelKey);
        po.setLabel(label != null ? label : existing.getLabel());
        po.setApiKey(apiKey != null ? apiKey : existing.getApiKey());
        po.setBaseUrl(baseUrl != null ? baseUrl : existing.getBaseUrl());
        po.setModelName(modelName != null ? modelName : existing.getModelName());
        mapper.updateByKey(po);
        modelCache.remove(modelKey);
        agentCache.remove(modelKey);
        log.info("[ModelService] updated model: {}", modelKey);
        return true;
    }

    public Model getOrCreateModel(String modelKey) {
        return modelCache.computeIfAbsent(modelKey, k -> {
            AiModelPO po = mapper.selectByKey(k);
            if (po == null) return null;
            return OpenAIChatModel.builder()
                    .apiKey(po.getApiKey())
                    .baseUrl(normalizeOpenAiBaseUrl(po.getBaseUrl()))
                    .modelName(po.getModelName())
                    .stream(true)
                    .build();
        });
    }

    /** 统一补齐 OpenAI 兼容端点末尾的 /v1/，避免用户在设置里填 https://api.deepseek.com 或 /v1 时出现相对路径拼接异常。 */
    static String normalizeOpenAiBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) return raw;
        String url = raw.strip();
        if (url.endsWith("/v1/")) return url;
        if (url.endsWith("/v1")) return url + "/";
        if (url.matches("^https?://[^/]+/?$")) {
            return (url.endsWith("/") ? url : url + "/") + "v1/";
        }
        return url.endsWith("/") ? url : url + "/";
    }

    public HarnessAgent getOrCreateAgent(String modelKey, HarnessAgent template) {
        if (modelKey == null || modelKey.isBlank()) return template;
        return agentCache.computeIfAbsent(modelKey, k -> {
            Model model = getOrCreateModel(k);
            if (model == null) return null;
            Path wsPath = Path.of(".agentscope", "workspace", "chat").toAbsolutePath();
            HarnessAgent agent = agentFactory.createChatAgent(
                    "ChatAgent-" + k,
                    "chat-agent-" + k,
                    model,
                    template.getToolkit(),
                    template.getSkillRepositories(),
                    wsPath);
            log.info("[ModelService] created agent via HarnessAgentFactory for: {}", k);
            return agent;
        });
    }
}
