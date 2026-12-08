package com.agentos.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

import com.agentos.config.AppPaths;
import com.agentos.service.MemoryService;

class TenantIsolationTest {
    @TempDir
    Path temporaryDirectory;

    @AfterEach
    void clearTenantContext() {
        TenantContext.clear();
    }

    @Test
    void tenantWorkspacesAndMemoryStaySeparate() {
        Path dataDirectory = temporaryDirectory.resolve("agentos-data");
        AppPaths paths = new AppPaths("", "", dataDirectory.toString(), "tenant");
        MemoryService memory = new MemoryService(paths, JsonMapper.builder().build());

        TenantContext.setTenantId("alice");
        Path aliceWorkspace = paths.currentWorkspace();
        memory.add("Alice's task", true, "Alice's private result");
        assertThat(memory.list()).hasSize(1);

        TenantContext.setTenantId("bob");
        Path bobWorkspace = paths.currentWorkspace();
        assertThat(bobWorkspace).isNotEqualTo(aliceWorkspace);
        assertThat(aliceWorkspace.startsWith(dataDirectory.resolve("tenants/alice").toAbsolutePath().normalize())).isTrue();
        assertThat(bobWorkspace.startsWith(dataDirectory.resolve("tenants/bob").toAbsolutePath().normalize())).isTrue();
        assertThat(memory.list()).isEmpty();
        memory.add("Bob's task", true, "Bob's private result");

        TenantContext.setTenantId("alice");
        assertThat(memory.list()).extracting(MemoryService.MemoryRecord::goal).containsExactly("Alice's task");
    }

    @Test
    void tenantKeysAuthenticateIndependentlyAndGrantsDefaultToDeny() throws Exception {
        String aliceToken = "alice-agentos-test-token";
        String bobToken = "bob-agentos-test-token";
        String tenantKeys = "{\"alice\":\"" + sha256(aliceToken) + "\",\"bob\":\"" + sha256(bobToken) + "\"}";
        String grants = "{\"alice\":[\"filesystem.read_file\"],\"bob\":[\"filesystem.list_directory\"]}";
        AgentOsAccessPolicy policy = new AgentOsAccessPolicy("tenant", tenantKeys, grants, JsonMapper.builder().build());

        assertThat(policy.authenticate(aliceToken)).isEqualTo("alice");
        assertThat(policy.authenticate(bobToken)).isEqualTo("bob");
        assertThat(policy.authenticate("not-a-user-key")).isNull();

        TenantContext.setTenantId("alice");
        policy.require("filesystem.read_file");
        assertThatThrownBy(() -> policy.require("filesystem.list_directory"))
                .isInstanceOf(ToolPermissionDeniedException.class);

        TenantContext.setTenantId("bob");
        policy.require("filesystem.list_directory");
        assertThatThrownBy(() -> policy.require("filesystem.read_file"))
                .isInstanceOf(ToolPermissionDeniedException.class);
    }

    @Test
    void tenantIdentifierCannotEscapeTheTenantDataRoot() {
        AppPaths paths = new AppPaths("", "", temporaryDirectory.toString(), "tenant");
        TenantContext.setTenantId("../outside");

        assertThatThrownBy(paths::currentDataDirectory)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("identifier is invalid");
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
