package com.yangtze.bankwarning.ai.store;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 树状单一会话真相源存储契约（Pi {@code parentId} 树状模型 + DSH 不可变事件与 Attempt 隔离）。
 *
 * <p>核心能力：
 * <ol>
 *   <li>每条对话节点通过 {@code parentNodeId} 串成有向无环树；</li>
 *   <li>Fork 会话只需将新会话头指针指向源会话的某个 {@code cutoffNodeId}（O(1) 零拷贝），
 *       沿 {@code parentNodeId} 回溯即可 100% 继承祖先上下文；</li>
 *   <li>失败/超时/审稿驳回节点以 {@link Visibility#QUARANTINED} 落盘留痕，
 *       投影给 LLM 时自动跳过，既防污染又不丢弃前序有效对话历史。</li>
 * </ol>
 */
public interface ChatSessionNodeStore {

    enum NodeType {
        USER,
        ASSISTANT,
        COMPACTION,
        ATTEMPT
    }

    enum Visibility {
        COMMITTED,
        QUARANTINED
    }

    /** 树状会话节点（不可变事实记录）。 */
    record SessionNode(
            String nodeId,
            String sessionId,
            String parentNodeId,
            Long userId,
            String turnId,
            NodeType nodeType,
            Visibility visibility,
            String displayJson,
            String llmText,
            int tokenEstimate,
            Integer durationMs,
            String feedback,
            LocalDateTime createdAt) {
    }

    /** 追加一个新节点，并仅当 {@code visibility == COMMITTED} 时推进该会话的活动头指针。 */
    void append(SessionNode node);

    /** 查询该会话当前最新的活动头节点 ID（按 {@code ownerUserId} fail-closed 隔离）。 */
    Optional<String> findHeadNodeId(String sessionId, Long ownerUserId);

    /**
     * 从会话当前活动头节点沿 {@code parentNodeId} 回溯到根（跨 Fork 祖先透明遍历），
     * 返回按时间从早到晚排序的完整分支路径。
     */
    List<SessionNode> findBranchPath(String sessionId, Long ownerUserId);

    /**
     * 从源会话指定截断节点（为空则取源会话当前头节点）创建 O(1) 逻辑分叉：
     * 新会话头指针直接指向该祖先节点，无需复制历史消息行。
     */
    boolean createFork(String sourceSessionId, String targetSessionId, String cutoffNodeId, Long ownerUserId);

    /** 查询某会话下按时间排列的全部节点（含 {@link Visibility#QUARANTINED} 审计节点，供排障/导出）。 */
    List<SessionNode> findAllInSession(String sessionId, Long ownerUserId);

    /** 按 {@code turnId} 写入用户反馈（like / dislike），打通线上反馈到评测集的闭环。 */
    boolean updateFeedbackByTurn(String turnId, String feedback, Long ownerUserId);
}
