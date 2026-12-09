package com.yangtze.bankwarning.ai.controller;

import com.yangtze.bankwarning.ai.domain.po.AiChatMessagePO;
import com.yangtze.bankwarning.ai.domain.po.AiChatSessionPO;
import com.yangtze.bankwarning.ai.service.AiChatMessageService;
import com.yangtze.bankwarning.ai.service.AiChatSessionService;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/v0/bank/ai/chat")
public class AiChatController {

    private final AiChatSessionService sessionService;
    private final AiChatMessageService messageService;

    public AiChatController(AiChatSessionService sessionService, AiChatMessageService messageService) {
        this.sessionService = sessionService;
        this.messageService = messageService;
    }

    @GetMapping("/sessions")
    public Map<String, Object> listSessions() {
        var sessions = sessionService.listSessions().stream()
                .map(s -> Map.of(
                        "session_id", s.getSessionId(),
                        "title", s.getTitle(),
                        "created_at", s.getCreatedAt(),
                        "updated_at", s.getUpdatedAt()
                ))
                .collect(Collectors.toList());
        return Map.of("success", true, "sessions", sessions);
    }

    @PostMapping("/sessions")
    public Map<String, Object> createSession(@RequestBody Map<String, String> body) {
        var session = sessionService.createSession(body.get("title"));
        return Map.of("success", true, "session_id", session.getSessionId(),
                "title", session.getTitle());
    }

    @DeleteMapping("/sessions/{session_id}")
    public Map<String, Object> deleteSession(@PathVariable("session_id") String sessionId) {
        messageService.deleteBySessionId(sessionId);
        sessionService.deleteSession(sessionId);
        return Map.of("success", true, "session_id", sessionId, "deleted", true);
    }

    @GetMapping("/sessions/{session_id}/messages")
    public Map<String, Object> listMessages(@PathVariable("session_id") String sessionId) {
        List<Map<String, Object>> messages = messageService.listMessages(sessionId);
        return Map.of("success", true, "messages", messages);
    }

    @PostMapping("/sessions/{session_id}/messages")
    public Map<String, Object> saveMessage(@PathVariable("session_id") String sessionId,
                                           @RequestBody Map<String, Object> body) {
        String role = body.get("role") != null ? String.valueOf(body.get("role")) : null;
        String content = body.get("content") != null ? String.valueOf(body.get("content")) : null;
        String contextText = body.get("contextText") != null ? String.valueOf(body.get("contextText")) : null;
        Integer durationMs = parseInteger(body.get("durationMs"));
        AiChatMessagePO saved = messageService.saveMessage(sessionId, role, content, contextText, durationMs);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", true);
        if (saved.getId() != null) res.put("id", saved.getId());
        if (saved.getCreatedAt() != null) res.put("createdAt", saved.getCreatedAt());
        if (saved.getDurationMs() != null) res.put("durationMs", saved.getDurationMs());
        return res;
    }

    @PutMapping("/messages/{id}/feedback")
    public Map<String, Object> updateMessageFeedback(@PathVariable("id") Long id,
                                                     @RequestBody Map<String, Object> body) {
        String feedback = body.get("feedback") != null ? String.valueOf(body.get("feedback")) : null;
        boolean updated = messageService.updateFeedback(id, feedback);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", updated);
        res.put("id", id);
        res.put("feedback", (feedback == null || feedback.isBlank()) ? null : feedback.trim().toLowerCase());
        return res;
    }

    @PostMapping("/sessions/{session_id}/fork")
    public Map<String, Object> forkSession(@PathVariable("session_id") String sessionId,
                                           @RequestBody(required = false) Map<String, Object> body) {
        Long messageId = body != null ? parseLong(body.get("messageId")) : null;
        Integer messageIndex = body != null ? parseInteger(body.get("messageIndex")) : null;
        AiChatSessionPO forked = messageService.forkSession(sessionId, messageId, messageIndex);
        return Map.of(
                "success", true,
                "session_id", forked.getSessionId(),
                "title", forked.getTitle()
        );
    }

    private static Integer parseInteger(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long parseLong(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
