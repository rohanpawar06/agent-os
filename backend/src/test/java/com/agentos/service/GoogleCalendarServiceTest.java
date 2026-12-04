package com.agentos.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import com.agentos.security.AgentOsAccessPolicy;

class GoogleCalendarServiceTest {
    @Test
    void exposesCalendarToolsOnlyForConfiguredTenant() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        when(accessPolicy.tenantMode()).thenReturn(false);
        GoogleCalendarService service = new GoogleCalendarService("""
                {"local":{"clientId":"client.apps.googleusercontent.com","clientSecret":"secret",
                "refreshToken":"refresh-token","calendarId":"primary"}}
                """, accessPolicy, JsonMapper.builder().build());

        assertThat(service.configuredForCurrentTenant()).isTrue();
        assertThat(service.allTools()).extracting(tool -> tool.get("name"))
                .containsExactly("list_calendar_events", "create_calendar_event", "update_calendar_event");
        assertThat(service.allTools()).noneMatch(tool -> tool.toString().contains("refresh-token"));
    }

    @Test
    void rejectsIncompleteOAuthCredentialsAtStartup() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);

        assertThatThrownBy(() -> new GoogleCalendarService("""
                {"local":{"clientId":"client.apps.googleusercontent.com","calendarId":"primary"}}
                """, accessPolicy, JsonMapper.builder().build()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("clientId, clientSecret, and refreshToken");
    }
}
