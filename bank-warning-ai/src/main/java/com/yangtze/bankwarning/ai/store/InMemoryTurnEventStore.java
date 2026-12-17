package com.yangtze.bankwarning.ai.store;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存版 {@link TurnEventStore}：用于无数据库单测、离线回放测试及无外部注入时的兜底。
 */
public class InMemoryTurnEventStore implements TurnEventStore {

    private static final int MAX_TURNS = 256;

    private final ConcurrentHashMap<String, List<TurnEvent>> eventsByTurn = new ConcurrentHashMap<>();

    @Override
    public void append(TurnEvent event) {
        if (event == null || event.turnId() == null || event.turnId().isBlank()) {
            return;
        }
        if (eventsByTurn.size() >= MAX_TURNS && !eventsByTurn.containsKey(event.turnId())) {
            String firstKey = eventsByTurn.keys().nextElement();
            if (firstKey != null) {
                eventsByTurn.remove(firstKey);
            }
        }
        List<TurnEvent> list = eventsByTurn.computeIfAbsent(event.turnId(), k -> Collections.synchronizedList(new ArrayList<>()));
        list.add(event);
    }

    @Override
    public List<TurnEvent> findByTurn(String turnId, Long ownerUserId) {
        if (turnId == null || turnId.isBlank() || ownerUserId == null) {
            return List.of();
        }
        List<TurnEvent> list = eventsByTurn.get(turnId.strip());
        if (list == null) {
            return List.of();
        }
        synchronized (list) {
            return list.stream()
                    .filter(e -> ownerUserId.equals(e.userId()))
                    .sorted(Comparator.comparingInt(TurnEvent::seq))
                    .toList();
        }
    }

    @Override
    public List<TurnEvent> findBySession(String sessionId, Long ownerUserId, int limit) {
        if (sessionId == null || sessionId.isBlank() || ownerUserId == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 500));
        String sid = sessionId.strip();
        List<TurnEvent> matched = new ArrayList<>();
        for (List<TurnEvent> list : eventsByTurn.values()) {
            synchronized (list) {
                for (TurnEvent event : list) {
                    if (ownerUserId.equals(event.userId()) && sid.equals(event.sessionId())) {
                        matched.add(event);
                    }
                }
            }
        }
        matched.sort(Comparator.comparing(TurnEvent::createdAt).thenComparingInt(TurnEvent::seq));
        if (matched.size() <= safeLimit) {
            return matched;
        }
        return matched.subList(matched.size() - safeLimit, matched.size());
    }
}
