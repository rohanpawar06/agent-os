package com.agentos.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import com.agentos.security.AgentOsAccessPolicy;

class GoogleEmailServiceTest {
    @Test
    void exposesSearchDraftAndExplicitDraftSendForConfiguredAccount() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        when(accessPolicy.tenantMode()).thenReturn(false);
        GoogleEmailService service = new GoogleEmailService("""
                {"local":{"clientId":"client.apps.googleusercontent.com","clientSecret":"secret",
                "refreshToken":"private-refresh-token"}}
                """, accessPolicy, JsonMapper.builder().build());

        assertThat(service.configuredForCurrentTenant()).isTrue();
        assertThat(service.allTools()).extracting(tool -> tool.get("name"))
                .containsExactly("search_email", "create_email_draft", "send_email");
        assertThat(service.allTools()).noneMatch(tool -> tool.toString().contains("private-refresh-token"));
        assertThat(service.allTools().get(2).get("description").toString()).contains("existing Gmail draft");
    }

    @Test
    void rejectsIncompleteGoogleOAuthCredentials() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);

        assertThatThrownBy(() -> new GoogleEmailService("""
                {"local":{"clientId":"client.apps.googleusercontent.com","clientSecret":"secret"}}
                """, accessPolicy, JsonMapper.builder().build()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("clientId, clientSecret, and refreshToken");
    }
}
