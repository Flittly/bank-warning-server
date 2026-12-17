package com.yangtze.bankwarning.ai.service;

import com.yangtze.bankwarning.ai.domain.po.AiChatMessagePO;
import com.yangtze.bankwarning.ai.domain.po.AiChatSessionPO;
import com.yangtze.bankwarning.ai.mapper.AiChatMessageMapper;
import com.yangtze.bankwarning.ai.mapper.AiChatSessionMapper;
import com.yangtze.bankwarning.ai.store.ChatSessionNodeStore;
import com.yangtze.bankwarning.security.security.SecurityUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class AiChatMessageService {

    private final AiChatMessageMapper mapper;
    /** 只为了在写消息后刷新会话的 updated_at（列表按它排「最近」）。 */
    private final AiChatSessionMapper sessionMapper;
    private final ChatSessionNodeStore sessionNodeStore;

    public AiChatMessageService(AiChatMessageMapper mapper, AiChatSessionMapper sessionMapper) {
        this(mapper, sessionMapper, null);
    }

    @Autowired
    public AiChatMessageService(AiChatMessageMapper mapper,
                                AiChatSessionMapper sessionMapper,
                                @Autowired(required = false) ChatSessionNodeStore sessionNodeStore) {
        this.mapper = mapper;
        this.sessionMapper = sessionMapper;
        this.sessionNodeStore = sessionNodeStore;
    }

    public List<Map<String, Object>> listMessages(String sessionId) {
        Long userId = SecurityUtils.getCurrentUserIdForDataFilter();
        return mapper.selectBySessionId(sessionId, userId).stream()
                .map(m -> {
                    Map<String, Object> map = new LinkedHashMap<>();
                    map.put("id", m.getId());
                    map.put("role", m.getRole());
                    map.put("content", m.getContent());
                    if (m.getContextText() != null) {
                        map.put("contextText", m.getContextText());
                    }
                    if (m.getCreatedAt() != null) {
                        map.put("createdAt", m.getCreatedAt());
                    }
                    if (m.getDurationMs() != null) {
                        map.put("durationMs", m.getDurationMs());
                    }
                    if (m.getFeedback() != null) {
                        map.put("feedback", m.getFeedback());
                    }
                    return map;
                })
                .collect(Collectors.toList());
    }

    public AiChatMessagePO saveMessage(String sessionId, String role, String content,
                                       String contextText, Integer durationMs) {
        AiChatMessagePO po = new AiChatMessagePO();
        po.setSessionId(sessionId);
        po.setRole(role);
        po.setContent(content);
        po.setContextText(contextText);
        po.setDurationMs(durationMs);
        po.setUserId(SecurityUtils.getCurrentUserId());
        po.setCreatedAt(LocalDateTime.now());
        mapper.insert(po);
        // 会话行的 updated_at 不会随消息自动变；不手动摸一下，「最近会话」永远按创建时间排
        sessionMapper.touch(sessionId);
        return po;
    }

    public void saveMessage(String sessionId, String role, String content, String contextText) {
        saveMessage(sessionId, role, content, contextText, null);
    }

    public boolean updateFeedback(Long messageId, String feedback) {
        String normalized = (feedback == null || feedback.isBlank()) ? null : feedback.trim().toLowerCase();
        if (normalized != null && !normalized.equals("like") && !normalized.equals("dislike")) {
            throw new IllegalArgumentException("feedback 仅支持 like、dislike 或空值");
        }
        Long userId = SecurityUtils.getCurrentUserIdForDataFilter();
        return mapper.updateFeedback(messageId, normalized, userId) > 0;
    }

    /**
     * 从指定消息节点分叉出一个新会话：复制该节点及之前的全部消息（保持原顺序与耗时）。
     */
    @Transactional
    public AiChatSessionPO forkSession(String sourceSessionId, Long targetMessageId, Integer maxIndex) {
        Long filterUserId = SecurityUtils.getCurrentUserIdForDataFilter();
        AiChatSessionPO source = sessionMapper.selectBySessionId(sourceSessionId, filterUserId);
        List<AiChatMessagePO> history = mapper.selectBySessionId(sourceSessionId, filterUserId);

        int cutoff = history.size() - 1;
        if (targetMessageId != null) {
            for (int i = 0; i < history.size(); i++) {
                if (targetMessageId.equals(history.get(i).getId())) {
                    cutoff = i;
                    break;
                }
            }
        } else if (maxIndex != null && maxIndex >= 0 && maxIndex < history.size()) {
            cutoff = maxIndex;
        }

        String baseTitle = (source != null && source.getTitle() != null && !source.getTitle().isBlank())
                ? source.getTitle()
                : "对话";
        String forkTitle = baseTitle.endsWith("（分支）") ? baseTitle : baseTitle + "（分支）";
        if (forkTitle.length() > 250) {
            forkTitle = forkTitle.substring(0, 246) + "（分支）";
        }

        AiChatSessionPO created = new AiChatSessionPO();
        created.setSessionId(UUID.randomUUID().toString());
        created.setTitle(forkTitle);
        created.setUserId(SecurityUtils.getCurrentUserId());
        sessionMapper.insert(created);

        Long currentUserId = SecurityUtils.getCurrentUserId();
        for (int i = 0; i <= cutoff && i < history.size(); i++) {
            AiChatMessagePO src = history.get(i);
            AiChatMessagePO copy = new AiChatMessagePO();
            copy.setSessionId(created.getSessionId());
            copy.setRole(src.getRole());
            copy.setContent(src.getContent());
            copy.setContextText(src.getContextText());
            copy.setDurationMs(src.getDurationMs());
            copy.setUserId(currentUserId);
            mapper.insert(copy);
        }
        sessionMapper.touch(created.getSessionId());
        // 同步在树状会话存储中建立 O(1) 祖先分支指针，解决 Fork 后底层上下文失忆问题
        if (sessionNodeStore != null && currentUserId != null) {
            String cutoffNodeId = resolveCutoffTreeNodeId(sourceSessionId, cutoff, currentUserId);
            sessionNodeStore.createFork(sourceSessionId, created.getSessionId(), cutoffNodeId, currentUserId);
        }
        return created;
    }

    /** 按截断下标在源会话已提交树节点中定位对应的祖先节点 ID（未命中时退回源会话当前头节点）。 */
    private String resolveCutoffTreeNodeId(String sourceSessionId, int messageCutoffIndex, Long userId) {
        List<ChatSessionNodeStore.SessionNode> committed = sessionNodeStore.findBranchPath(sourceSessionId, userId).stream()
                .filter(n -> n.visibility() == ChatSessionNodeStore.Visibility.COMMITTED
                        && (n.nodeType() == ChatSessionNodeStore.NodeType.USER
                                || n.nodeType() == ChatSessionNodeStore.NodeType.ASSISTANT))
                .toList();
        if (committed.isEmpty()) {
            return null;
        }
        int safeIdx = Math.max(0, Math.min(messageCutoffIndex, committed.size() - 1));
        return committed.get(safeIdx).nodeId();
    }

    public void deleteBySessionId(String sessionId) {
        Long userId = SecurityUtils.getCurrentUserIdForDataFilter();
        mapper.deleteBySessionId(sessionId, userId);
    }
}
