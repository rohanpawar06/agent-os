package com.agentos.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;

/** Tenant-isolated long-poll task relay between cloud requests and a user's local companion. */
@Service
public class CompanionTaskBroker {
    private static final int QUEUE_CAPACITY = 8;
    private static final Duration COMPANION_STALE_AFTER = Duration.ofSeconds(45);
    private static final Duration LAST_OUTPUT_TTL = Duration.ofMinutes(10);
    private static final long RESPONSE_TIMEOUT_SECONDS = 75;
    private final ConcurrentHashMap<String, TenantChannel> channels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, PendingTask>> pendingByTenant = new ConcurrentHashMap<>();

    public boolean connected(String tenantId) {
        TenantChannel channel = channels.get(tenantId);
        return channel != null && Instant.now().isBefore(channel.lastSeen.plus(COMPANION_STALE_AFTER));
    }

    public Map<String, Object> dispatch(String tenantId, String tool, Map<String, Object> input) {
        TenantChannel channel = channels.get(tenantId);
        if (channel == null || !connected(tenantId)) throw new IllegalStateException("The AgentOS companion is offline for this account.");
        String taskId = UUID.randomUUID().toString();
        PendingTask task = new PendingTask(taskId, tool, Collections.unmodifiableMap(new LinkedHashMap<>(input)), new CompletableFuture<>());
        pendingByTenant.computeIfAbsent(tenantId, ignored -> new ConcurrentHashMap<>()).put(taskId, task);
        if (!channel.tasks.offer(task)) {
            removePending(tenantId, taskId);
            throw new IllegalStateException("The local companion is busy. Try again shortly.");
        }
        try {
            CompanionResult result = task.result().get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!result.success()) throw new IllegalStateException(result.error() == null ? "The local companion could not complete the operation." : result.error());
            Map<String, Object> output = new LinkedHashMap<>(result.data());
            if (result.text() != null) output.put("text", result.text());
            return output;
        } catch (java.util.concurrent.TimeoutException exception) {
            throw new IllegalStateException("The local companion did not respond in time.");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The local companion request was interrupted.");
        } catch (java.util.concurrent.ExecutionException exception) {
            throw new IllegalStateException("The local companion response could not be read.");
        } finally {
            channel.tasks.remove(task);
            removePending(tenantId, taskId);
        }
    }

    public Map<String, Object> poll(String tenantId, Duration wait) {
        TenantChannel channel = channels.computeIfAbsent(tenantId, ignored -> new TenantChannel());
        channel.lastSeen = Instant.now();
        try {
            PendingTask task = channel.tasks.poll(Math.min(wait.toMillis(), 20_000), TimeUnit.MILLISECONDS);
            channel.lastSeen = Instant.now();
            if (task == null) return Map.of("connected", true, "task", Map.of());
            return Map.of("connected", true, "task", Map.of("id", task.id(), "tool", task.tool(), "input", task.input()));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return Map.of("connected", true, "task", Map.of());
        }
    }

    public boolean complete(String tenantId, String taskId, boolean success, Map<String, Object> data, String text, String error) {
        PendingTask task = pendingByTenant.getOrDefault(tenantId, new ConcurrentHashMap<>()).get(taskId);
        if (task == null) return false;
        Map<String, Object> boundedData = data == null ? Map.of() : data;
        String boundedText = bound(text, 24_000);
        String boundedError = bound(error, 800);
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("success", success);
        output.put("data", boundedData);
        if (boundedText != null) output.put("text", boundedText);
        if (boundedError != null) output.put("error", boundedError);
        TenantChannel channel = channels.get(tenantId);
        if (channel != null) {
            channel.lastOutput = Collections.unmodifiableMap(output);
            channel.lastOutputAt = Instant.now();
        }
        task.result().complete(new CompanionResult(success, boundedData, boundedText, boundedError));
        return true;
    }

    public Map<String, Object> lastOutput(String tenantId) {
        TenantChannel channel = channels.get(tenantId);
        if (channel == null || channel.lastOutput == null) return Map.of("available", false);
        if (Instant.now().isAfter(channel.lastOutputAt.plus(LAST_OUTPUT_TTL))) {
            channel.lastOutput = null;
            return Map.of("available", false);
        }
        return Map.of("available", true, "result", channel.lastOutput);
    }

    private void removePending(String tenantId, String taskId) {
        Map<String, PendingTask> tasks = pendingByTenant.get(tenantId);
        if (tasks != null) tasks.remove(taskId);
    }

    private static String bound(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    private static final class TenantChannel {
        private final ArrayBlockingQueue<PendingTask> tasks = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
        private volatile Instant lastSeen = Instant.EPOCH;
        private volatile Instant lastOutputAt = Instant.EPOCH;
        private volatile Map<String, Object> lastOutput;
    }

    private record PendingTask(String id, String tool, Map<String, Object> input, CompletableFuture<CompanionResult> result) { }
    private record CompanionResult(boolean success, Map<String, Object> data, String text, String error) { }
}
