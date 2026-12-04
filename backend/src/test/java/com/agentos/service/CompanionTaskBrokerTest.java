package com.agentos.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

class CompanionTaskBrokerTest {
    @Test
    void dispatchesResponsesOnlyWithinTheAuthenticatedTenant() {
        CompanionTaskBroker broker = new CompanionTaskBroker();
        broker.poll("rohan", Duration.ZERO);
        CompletableFuture<Map<String, Object>> result = CompletableFuture.supplyAsync(
                () -> broker.dispatch("rohan", "run_approved_command", Map.of("command_id", "git_status")));

        assertThat(broker.poll("another-user", Duration.ZERO).get("task")).isEqualTo(Map.of());
        Map<String, Object> task = broker.poll("rohan", Duration.ofSeconds(1));
        assertThat(task.get("task")).isInstanceOf(Map.class);
        Map<?, ?> payload = (Map<?, ?>) task.get("task");
        String taskId = (String) payload.get("id");
        assertThat(payload.get("tool")).isEqualTo("run_approved_command");
        assertThat(broker.complete("another-user", taskId, true, Map.of("output", "wrong tenant"), null, null)).isFalse();
        assertThat(broker.complete("rohan", taskId, true, Map.of("exitCode", 0), "clean tree", null)).isTrue();
        assertThat(result.join()).containsEntry("exitCode", 0).containsEntry("text", "clean tree");
        assertThat(broker.lastOutput("rohan").get("available")).isEqualTo(true);
    }
}
