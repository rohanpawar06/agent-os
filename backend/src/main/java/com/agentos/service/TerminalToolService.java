package com.agentos.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import com.agentos.security.AgentOsAccessPolicy;
import com.agentos.security.TenantContext;

/** Exposes configured command IDs and relays them to the authenticated user's local companion. */
@Service
public class TerminalToolService {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private final Map<String, TerminalConfig> configs;
    private final AgentOsAccessPolicy accessPolicy;
    private final CompanionTaskBroker broker;

    public TerminalToolService(@Value("${agentos.companion-config:}") String configJson,
                               AgentOsAccessPolicy accessPolicy, CompanionTaskBroker broker, ObjectMapper objectMapper) {
        this.accessPolicy = accessPolicy;
        this.broker = broker;
        this.configs = parse(configJson, objectMapper);
    }

    public boolean configuredForCurrentTenant() {
        TerminalConfig config = configs.get(TenantContext.tenantId());
        return config != null && !config.commands().isEmpty();
    }

    public boolean connectedForCurrentTenant() {
        return configuredForCurrentTenant() && broker.connected(TenantContext.tenantId());
    }

    public List<Map<String, Object>> allTools() {
        TerminalConfig config = configs.get(TenantContext.tenantId());
        if (config == null || config.commands().isEmpty()) return List.of();
        Map<String, Object> runProperties = Map.of("command_id", Map.of("type", "string", "enum", config.commands().keySet().stream().sorted().toList(),
                "description", "Choose one approved command: " + config.commands()));
        return List.of(
                tool("run_approved_command", "Run one configured command on your paired local computer. The command and arguments are fixed by that computer's local allowlist.", runProperties, List.of("command_id")),
                tool("read_command_output", "Read the output from the most recent approved command on your paired computer.", Map.of(), List.of()));
    }

    public FileSystemService.ToolOutput execute(String name, Map<String, Object> input) {
        String tenantId = TenantContext.tenantId();
        if (accessPolicy != null) accessPolicy.require("terminal." + name);
        if (!connectedForCurrentTenant()) throw new IllegalStateException("The local companion is offline for this account.");
        if (name.equals("read_command_output")) return new FileSystemService.ToolOutput(broker.lastOutput(tenantId), null);
        if (!name.equals("run_approved_command")) throw new IllegalArgumentException("Unsupported Terminal operation.");
        String commandId = input.get("command_id") instanceof String value ? value.trim() : "";
        TerminalConfig config = configs.get(tenantId);
        if (!config.commands().containsKey(commandId)) throw new IllegalArgumentException("That command is not approved for this account.");
        return new FileSystemService.ToolOutput(broker.dispatch(tenantId, name, Map.of("command_id", commandId)), null);
    }

    private static Map<String, TerminalConfig> parse(String json, ObjectMapper mapper) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            Map<String, Object> tenants = mapper.readValue(json, new TypeReference<Map<String, Object>>() { });
            Map<String, TerminalConfig> result = new LinkedHashMap<>();
            for (Map.Entry<String, Object> tenant : tenants.entrySet()) {
                if (!tenant.getKey().matches("[A-Za-z0-9_-]{1,64}") || !(tenant.getValue() instanceof Map<?, ?> settings)) {
                    throw new IllegalStateException("AGENTOS_COMPANION_CONFIG must map tenant IDs to companion settings.");
                }
                Map<String, String> commands = new LinkedHashMap<>();
                Object rawCommands = settings.get("terminalCommands");
                if (rawCommands != null && !(rawCommands instanceof Map<?, ?>)) throw new IllegalStateException("terminalCommands must be an object mapping fixed command IDs to descriptions.");
                if (rawCommands instanceof Map<?, ?> values) {
                    if (values.size() > 30) throw new IllegalStateException("A tenant may approve at most 30 terminal commands.");
                    values.forEach((rawId, rawDescription) -> {
                        if (!(rawId instanceof String id) || !ID.matcher(id).matches() || !(rawDescription instanceof String description) || description.isBlank()) {
                            throw new IllegalStateException("Terminal commands need a safe ID and a non-empty description.");
                        }
                        commands.put(id, description.length() > 200 ? description.substring(0, 200) : description);
                    });
                }
                result.put(tenant.getKey(), new TerminalConfig(Map.copyOf(commands)));
            }
            return Map.copyOf(result);
        } catch (RuntimeException exception) {
            if (exception instanceof IllegalStateException state) throw state;
            throw new IllegalStateException("AGENTOS_COMPANION_CONFIG must contain valid JSON.", exception);
        }
    }

    private static Map<String, Object> tool(String name, String description, Map<String, Object> properties, List<String> required) {
        return Map.of("name", name, "description", description,
                "inputSchema", Map.of("type", "object", "properties", properties, "required", required));
    }

    private record TerminalConfig(Map<String, String> commands) { }
}
