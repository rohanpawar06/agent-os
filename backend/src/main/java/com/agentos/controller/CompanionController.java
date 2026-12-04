package com.agentos.controller;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.agentos.security.TenantContext;
import com.agentos.service.CompanionTaskBroker;
import tools.jackson.databind.ObjectMapper;

/** Authenticated long-poll API used by one user's local AgentOS companion. */
@RestController
@RequestMapping("/api/companion")
public class CompanionController {
    private final CompanionTaskBroker broker;
    private final ObjectMapper objectMapper;

    public CompanionController(CompanionTaskBroker broker, ObjectMapper objectMapper) {
        this.broker = broker;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/poll")
    public Map<String, Object> poll(@RequestParam(defaultValue = "15") int waitSeconds) {
        if (waitSeconds < 0 || waitSeconds > 20) throw new IllegalArgumentException("waitSeconds must be between 0 and 20.");
        return broker.poll(TenantContext.tenantId(), Duration.ofSeconds(waitSeconds));
    }

    @PostMapping("/result")
    public Map<String, Object> result(@RequestBody Map<String, Object> body) {
        String taskId = body.get("taskId") instanceof String value ? value : "";
        if (taskId.length() > 36) throw new IllegalArgumentException("taskId is invalid.");
        try { UUID.fromString(taskId); } catch (IllegalArgumentException exception) { throw new IllegalArgumentException("taskId is invalid."); }
        if (!(body.get("success") instanceof Boolean success)) throw new IllegalArgumentException("success must be a boolean.");
        Map<String, Object> data = stringKeyedMap(body.get("data"));
        if (objectMapper.writeValueAsBytes(data).length > 64 * 1024) throw new IllegalArgumentException("Companion result data must not exceed 64 KB.");
        String text = body.get("text") instanceof String value ? value : null;
        String error = body.get("error") instanceof String value ? value : null;
        if (text != null && text.length() > 24_000) text = text.substring(0, 24_000);
        if (error != null && error.length() > 800) error = error.substring(0, 800);
        if (!broker.complete(TenantContext.tenantId(), taskId, success, data, text, error)) {
            throw new IllegalArgumentException("That companion task is no longer pending for this account.");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("accepted", true);
        return result;
    }

    private static Map<String, Object> stringKeyedMap(Object value) {
        if (value == null) return Map.of();
        if (!(value instanceof Map<?, ?> raw)) throw new IllegalArgumentException("data must be an object.");
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, item) -> {
            if (!(key instanceof String name)) throw new IllegalArgumentException("data keys must be strings.");
            result.put(name, item);
        });
        return result;
    }
}
