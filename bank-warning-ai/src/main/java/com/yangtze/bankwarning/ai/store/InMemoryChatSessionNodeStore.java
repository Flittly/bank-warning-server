package com.yangtze.bankwarning.ai.store;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存版 {@link ChatSessionNodeStore}：用于无数据库单测、离线回放与无 JDBC 环境兜底。
 */
public class InMemoryChatSessionNodeStore implements ChatSessionNodeStore {

    private final ConcurrentHashMap<String, SessionNode> nodesById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> headByUserSession = new ConcurrentHashMap<>();

    @Override
    public void append(SessionNode node) {
        if (node == null || node.nodeId() == null || node.sessionId() == null || node.userId() == null) {
            return;
        }
        nodesById.put(node.nodeId(), node);
        if (node.visibility() == Visibility.COMMITTED) {
            headByUserSession.put(headKey(node.userId(), node.sessionId()), node.nodeId());
        }
    }

    @Override
    public Optional<String> findHeadNodeId(String sessionId, Long ownerUserId) {
        if (sessionId == null || sessionId.isBlank() || ownerUserId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(headByUserSession.get(headKey(ownerUserId, sessionId.strip())));
    }

    @Override
    public List<SessionNode> findBranchPath(String sessionId, Long ownerUserId) {
        Optional<String> head = findHeadNodeId(sessionId, ownerUserId);
        if (head.isEmpty()) {
            return List.of();
        }
        List<SessionNode> reversed = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        String cursor = head.get();
        while (cursor != null && visited.add(cursor) && reversed.size() < 2048) {
            SessionNode node = nodesById.get(cursor);
            if (node == null || !ownerUserId.equals(node.userId())) {
                break;
            }
            reversed.add(node);
            cursor = node.parentNodeId();
        }
        Collections.reverse(reversed);
        return reversed;
    }

    @Override
    public boolean createFork(String sourceSessionId, String targetSessionId, String cutoffNodeId, Long ownerUserId) {
        if (sourceSessionId == null || targetSessionId == null || ownerUserId == null) {
            return false;
        }
        String anchor = cutoffNodeId;
        if (anchor == null || anchor.isBlank()) {
            anchor = findHeadNodeId(sourceSessionId, ownerUserId).orElse(null);
        }
        if (anchor == null) {
            return false;
        }
        SessionNode node = nodesById.get(anchor);
        if (node == null || !ownerUserId.equals(node.userId())) {
            return false;
        }
        headByUserSession.put(headKey(ownerUserId, targetSessionId.strip()), anchor);
        return true;
    }

    @Override
    public List<SessionNode> findAllInSession(String sessionId, Long ownerUserId) {
        if (sessionId == null || sessionId.isBlank() || ownerUserId == null) {
            return List.of();
        }
        String sid = sessionId.strip();
        return nodesById.values().stream()
                .filter(n -> ownerUserId.equals(n.userId()) && sid.equals(n.sessionId()))
                .sorted(Comparator.comparing(SessionNode::createdAt))
                .toList();
    }

    @Override
    public boolean updateFeedbackByTurn(String turnId, String feedback, Long ownerUserId) {
        if (turnId == null || turnId.isBlank() || ownerUserId == null) {
            return false;
        }
        boolean updated = false;
        for (SessionNode node : nodesById.values()) {
            if (ownerUserId.equals(node.userId())
                    && turnId.equals(node.turnId())
                    && node.nodeType() == NodeType.ASSISTANT) {
                nodesById.put(node.nodeId(), new SessionNode(
                        node.nodeId(), node.sessionId(), node.parentNodeId(), node.userId(),
                        node.turnId(), node.nodeType(), node.visibility(), node.displayJson(),
                        node.llmText(), node.tokenEstimate(), node.durationMs(), feedback, node.createdAt()));
                updated = true;
            }
        }
        return updated;
    }

    private static String headKey(Long userId, String sessionId) {
        return userId + ":" + sessionId;
    }
}
