package com.agentos.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import com.agentos.security.AgentOsAccessPolicy;

class BrowserToolServiceTest {
    @Test
    void exposesBrowserActionsForExactAllowedHosts() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        when(accessPolicy.tenantMode()).thenReturn(false);
        BrowserToolService service = new BrowserToolService("""
                {"local":{"browserHosts":["docs.example.com","www.example.org"]}}
                """, accessPolicy, new CompanionTaskBroker(), JsonMapper.builder().build());

        assertThat(service.configuredForCurrentTenant()).isTrue();
        assertThat(service.allTools()).extracting(tool -> tool.get("name"))
                .containsExactly("open_browser_page", "capture_browser_page", "click_browser_element");
        assertThat(service.allTools().getFirst().toString()).contains("docs.example.com");
    }

    @Test
    void rejectsNonHttpsAndNonAllowlistedBrowserUrlsBeforeRelay() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        when(accessPolicy.tenantMode()).thenReturn(false);
        CompanionTaskBroker broker = new CompanionTaskBroker();
        broker.poll("local", Duration.ZERO);
        BrowserToolService service = new BrowserToolService("""
                {"local":{"browserHosts":["docs.example.com"]}}
                """, accessPolicy, broker, JsonMapper.builder().build());

        assertThatThrownBy(() -> service.execute("open_browser_page", Map.of("url", "http://docs.example.com")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("HTTPS");
        assertThatThrownBy(() -> service.execute("open_browser_page", Map.of("url", "https://localhost/admin")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("allowlist");
    }

    @Test
    void rejectsWildcardAndLocalHostAllowlistEntries() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);

        assertThatThrownBy(() -> new BrowserToolService("""
                {"local":{"browserHosts":["*.example.com"]}}
                """, accessPolicy, new CompanionTaskBroker(), JsonMapper.builder().build()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("exact public DNS");
        assertThatThrownBy(() -> new BrowserToolService("""
                {"local":{"browserHosts":["localhost"]}}
                """, accessPolicy, new CompanionTaskBroker(), JsonMapper.builder().build()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("exact public DNS");
    }
}
