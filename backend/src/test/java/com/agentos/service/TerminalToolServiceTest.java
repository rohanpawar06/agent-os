package com.agentos.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import com.agentos.security.AgentOsAccessPolicy;

class TerminalToolServiceTest {
    @Test
    void exposesOnlyConfiguredFixedCommandIds() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        when(accessPolicy.tenantMode()).thenReturn(false);
        TerminalToolService service = new TerminalToolService("""
                {"local":{"terminalCommands":{"git_status":"Show Git changes","node_version":"Show Node version"}}}
                """, accessPolicy, new CompanionTaskBroker(), JsonMapper.builder().build());

        assertThat(service.configuredForCurrentTenant()).isTrue();
        assertThat(service.allTools()).extracting(tool -> tool.get("name"))
                .containsExactly("run_approved_command", "read_command_output");
        assertThat(((Map<?, ?>) ((Map<?, ?>) service.allTools().getFirst().get("inputSchema")).get("properties"))
                .get("command_id").toString()).contains("git_status");
    }

    @Test
    void rejectsUnsafeCommandIds() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        assertThatThrownBy(() -> new TerminalToolService("""
                {"local":{"terminalCommands":{"git status":"execute arbitrary arguments"}}}
                """, accessPolicy, new CompanionTaskBroker(), JsonMapper.builder().build()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("safe ID");
    }
}
