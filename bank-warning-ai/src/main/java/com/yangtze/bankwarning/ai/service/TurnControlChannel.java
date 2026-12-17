package com.yangtze.bankwarning.ai.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 运行中双队列控制通道（Pi {@code steer} / {@code followUp} 语义 + DSH Owner Fencing）。
 *
 * <ul>
 *   <li><b>Steer（中途纠偏）</b>：在工具执行边界由 {@code TurnControlMiddleware} 检查，
 *       立即短路剩余过期耗时工具并把新意图注入下一轮模型调用，保留本轮已取得的合法证据；</li>
 *   <li><b>Follow-Up（追问排队）</b>：在当前回合自然收敛并审稿发布后取出，供前端无缝续发下一轮。</li>
 * </ul>
 */
@Service
public class TurnControlChannel {

    private static final Logger log = LoggerFactory.getLogger(TurnControlChannel.class);
    private static final int MAX_ACTIVE_TURNS = 1024;
    private static final int MAX_QUEUE_DEPTH = 8;

    private final ConcurrentHashMap<String, ActiveTurn> activeTurns = new ConcurrentHashMap<>();

    /** 打开一个活跃回合通道并绑定发起人（用于 fail-closed 归属校验）。 */
    public void openTurn(String turnId, Long ownerUserId) {
        if (turnId == null || turnId.isBlank() || ownerUserId == null) {
            return;
        }
        if (activeTurns.size() >= MAX_ACTIVE_TURNS) {
            long cutoff = System.currentTimeMillis() - 15 * 60_000L;
            activeTurns.entrySet().removeIf(e -> e.getValue().openedAtMs < cutoff);
        }
        activeTurns.put(turnId.strip(), new ActiveTurn(ownerUserId));
    }

    /** 关闭并清理活跃回合通道。 */
    public void closeTurn(String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return;
        }
        activeTurns.remove(turnId.strip());
    }

    /** 提交一条中途纠偏指令（强校验 {@code ownerUserId}，仅活跃回合且本人可写）。 */
    public boolean enqueueSteer(String turnId, Long ownerUserId, String instruction) {
        ActiveTurn active = resolveOwned(turnId, ownerUserId);
        if (active == null || instruction == null || instruction.isBlank()) {
            return false;
        }
        if (active.steers.size() >= MAX_QUEUE_DEPTH) {
            return false;
        }
        active.steers.offer(instruction.strip());
        log.info("[turn-control] steer enqueued: turnId={}, userId={}", turnId, ownerUserId);
        return true;
    }

    /** 提交一条顺延排队追问（当前回合自然结束后生效）。 */
    public boolean enqueueFollowUp(String turnId, Long ownerUserId, String instruction) {
        ActiveTurn active = resolveOwned(turnId, ownerUserId);
        if (active == null || instruction == null || instruction.isBlank()) {
            return false;
        }
        if (active.followUps.size() >= MAX_QUEUE_DEPTH) {
            return false;
        }
        active.followUps.offer(instruction.strip());
        log.info("[turn-control] follow-up enqueued: turnId={}, userId={}", turnId, ownerUserId);
        return true;
    }

    /** 检查当前回合是否有尚未消费的纠偏指令（用于工具边界短路决策）。 */
    public boolean hasPendingSteer(String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return false;
        }
        ActiveTurn active = activeTurns.get(turnId.strip());
        return active != null && !active.steers.isEmpty();
    }

    /** 原子取出全部待消费的纠偏指令（供下一轮模型调用注入）。 */
    public List<String> drainSteers(String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return List.of();
        }
        ActiveTurn active = activeTurns.get(turnId.strip());
        if (active == null) {
            return List.of();
        }
        List<String> drained = new ArrayList<>();
        String item;
        while ((item = active.steers.poll()) != null) {
            drained.add(item);
        }
        return drained;
    }

    /** 取出回合结束后待顺延执行的追问指令（全部按序出队）。 */
    public List<String> drainFollowUps(String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return List.of();
        }
        ActiveTurn active = activeTurns.get(turnId.strip());
        if (active == null) {
            return List.of();
        }
        List<String> drained = new ArrayList<>();
        String item;
        while ((item = active.followUps.poll()) != null) {
            drained.add(item);
        }
        return drained;
    }

    private ActiveTurn resolveOwned(String turnId, Long ownerUserId) {
        if (turnId == null || turnId.isBlank() || ownerUserId == null) {
            return null;
        }
        ActiveTurn active = activeTurns.get(turnId.strip());
        if (active == null || !ownerUserId.equals(active.ownerUserId)) {
            return null;
        }
        return active;
    }

    private static final class ActiveTurn {
        final Long ownerUserId;
        final long openedAtMs = System.currentTimeMillis();
        final Queue<String> steers = new ConcurrentLinkedQueue<>();
        final Queue<String> followUps = new ConcurrentLinkedQueue<>();

        ActiveTurn(Long ownerUserId) {
            this.ownerUserId = ownerUserId;
        }
    }
}
