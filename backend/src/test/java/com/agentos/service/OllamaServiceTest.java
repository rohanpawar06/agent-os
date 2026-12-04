package com.agentos.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

class OllamaServiceTest {
    @Test
    void identifiesAnInstalledOllamaServerWithAMissingSelectedModel() {
        var response = HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY,
                "{\"error\":\"model 'qwen3.5:9b' not found\"}".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);

        assertThat(OllamaService.failureMessage("http://127.0.0.1:11434", "qwen3.5:9b", response))
                .contains("Ollama is running", "qwen3.5:9b", "ollama pull qwen3.5:9b")
                .doesNotContain("Cannot connect");
    }

    @Test
    void reportsAConnectionFailureSeparatelyFromAMissingModel() {
        assertThat(OllamaService.failureMessage("http://127.0.0.1:11434", "qwen2.5:latest",
                new ResourceAccessException("connection refused")))
                .contains("Cannot connect to Ollama", "qwen2.5:latest");
    }
}
