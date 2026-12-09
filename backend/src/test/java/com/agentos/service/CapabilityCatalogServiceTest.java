package com.agentos.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.agentos.security.AgentOsAccessPolicy;

class CapabilityCatalogServiceTest {
    @Test
    void publishesAllTenFamiliesAndAccurateConnectorSetupStatus() {
        ToolDispatchService tools = mock(ToolDispatchService.class);
        CapabilityCatalogService catalogService = new CapabilityCatalogService(
                tools, mock(FileSystemService.class), mock(AgentOsAccessPolicy.class));

        List<Map<String, Object>> catalog = catalogService.list();

        assertThat(catalog).extracting(item -> item.get("id")).containsExactly(
                "filesystem", "documents", "spreadsheets", "web", "browser",
                "terminal", "databases", "email", "calendar", "integrations");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> browserTools = (List<Map<String, Object>>) catalog.get(4).get("tools");
        assertThat(catalog.get(4).get("status")).isEqualTo("requires_connector");
        assertThat(browserTools).allSatisfy(tool -> {
            assertThat(tool.get("enabled")).isEqualTo(false);
            assertThat(tool.get("status")).isEqualTo("requires_connector");
            assertThat(tool.get("description").toString()).contains("Configure this tenant's connector or companion");
        });
    }
}
