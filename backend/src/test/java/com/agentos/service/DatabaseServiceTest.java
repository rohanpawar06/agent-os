package com.agentos.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import com.agentos.security.AgentOsAccessPolicy;

class DatabaseServiceTest {
    @Test
    void exposesOnlyBoundedReadToolsForConfiguredAllowlistedTables() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        when(accessPolicy.tenantMode()).thenReturn(false);
        DatabaseService service = new DatabaseService("""
                {"local":{"reporting":{"provider":"postgresql","host":"localhost","database":"reports",
                "username":"reader","password":"secret","sslMode":"disable","tables":["public.customers"]}}}
                """, accessPolicy, JsonMapper.builder().build());
        try {
            assertThat(service.configuredForCurrentTenant()).isTrue();
            assertThat(service.allTools()).extracting(tool -> tool.get("name"))
                    .containsExactly("list_database_tables", "describe_database_table", "read_database_table");
            assertThat(service.allTools()).allSatisfy(tool -> {
                assertThat(tool).containsKey("inputSchema");
                assertThat(tool).doesNotContainKey("sql");
            });
        } finally {
            service.closePools();
        }
    }

    @Test
    void rejectsUnsafeTableAllowlistIdentifiers() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        when(accessPolicy.tenantMode()).thenReturn(false);

        assertThatThrownBy(() -> new DatabaseService("""
                {"local":{"reporting":{"provider":"postgresql","host":"localhost","database":"reports",
                "username":"reader","password":"secret","sslMode":"disable","tables":["public.customers; DROP TABLE users"]}}}
                """, accessPolicy, JsonMapper.builder().build()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("safe schema.table identifiers");
    }
}
