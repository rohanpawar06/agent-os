package com.agentos.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import com.agentos.security.AgentOsAccessPolicy;

class ApiIntegrationServiceTest {
    @Test
    void exposesOnlyConfiguredApprovedApiOperations() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        when(accessPolicy.isAllowed(anyString())).thenReturn(true);
        ApiIntegrationService service = new ApiIntegrationService(configuration("https://1.1.1.1/v1", "status"),
                JsonMapper.builder().build(), accessPolicy);

        assertThat(service.configuredForCurrentTenant()).isTrue();
        assertThat(service.allTools()).extracting(tool -> tool.get("name")).containsExactly("call_approved_api");
        @SuppressWarnings("unchecked")
        var schema = (java.util.Map<String, Object>) service.allTools().getFirst().get("inputSchema");
        @SuppressWarnings("unchecked")
        var properties = (java.util.Map<String, Object>) schema.get("properties");
        assertThat(properties.get("service").toString()).contains("reporting");
        assertThat(properties.get("operation").toString()).contains("read_status");
    }

    @Test
    void rejectsPrivateHostsAndTraversalPathsAtConfigurationTime() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        assertThatThrownBy(() -> new ApiIntegrationService(configuration("https://127.0.0.1", "status"),
                JsonMapper.builder().build(), accessPolicy))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("private IP");
        assertThatThrownBy(() -> new ApiIntegrationService(configuration("https://1.1.1.1", "../admin"),
                JsonMapper.builder().build(), accessPolicy))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("safe relative paths");
    }

    private static String configuration(String baseUrl, String operationPath) {
        return """
                {"local":{"reporting":{"baseUrl":"%s","operations":{"read_status":{
                  "method":"GET","path":"%s","description":"Read status",
                  "queryParams":["region"],"bodyAllowed":false
                }}}}}
                """.formatted(baseUrl, operationPath);
    }
}
