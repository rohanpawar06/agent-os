package com.agentos.service;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import com.agentos.security.AgentOsAccessPolicy;
import com.agentos.security.TenantContext;

/** Browser actions relayed to a tenant's companion and limited to explicit HTTPS host allowlists. */
@Service
public class BrowserToolService {
    private static final Pattern HOST = Pattern.compile("(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}");
    private static final Pattern TASK_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private final Map<String, List<String>> hostsByTenant;
    private final AgentOsAccessPolicy accessPolicy;
    private final CompanionTaskBroker broker;

    public BrowserToolService(@Value("${agentos.companion-config:}") String configJson,
                              AgentOsAccessPolicy accessPolicy, CompanionTaskBroker broker, ObjectMapper objectMapper) {
        this.accessPolicy = accessPolicy;
        this.broker = broker;
        this.hostsByTenant = parseHosts(configJson, objectMapper);
    }

    public boolean configuredForCurrentTenant() {
        return !hostsByTenant.getOrDefault(TenantContext.tenantId(), List.of()).isEmpty();
    }

    public boolean connectedForCurrentTenant() {
        return configuredForCurrentTenant() && broker.connected(TenantContext.tenantId());
    }

    public List<Map<String, Object>> allTools() {
        List<String> hosts = hostsByTenant.getOrDefault(TenantContext.tenantId(), List.of());
        if (hosts.isEmpty()) return List.of();
        Map<String, Object> openProperties = Map.of("url", Map.of("type", "string", "description",
                "HTTPS URL on one of these administrator-approved hosts: " + String.join(", ", hosts)));
        Map<String, Object> clickProperties = Map.of("text", Map.of("type", "string", "description", "Exact visible text of one unique link or button, up to 200 characters."));
        return List.of(
                tool("open_browser_page", "Open an HTTPS page on an administrator-approved host in your local AgentOS browser profile.", openProperties, List.of("url")),
                tool("capture_browser_page", "Read the current browser page title, URL, and visible text from your local browser profile.", Map.of(), List.of()),
                tool("click_browser_element", "Click one unique link or button by its exact visible text on the current page.", clickProperties, List.of("text")));
    }

    public FileSystemService.ToolOutput execute(String tool, Map<String, Object> input) {
        String tenantId = TenantContext.tenantId();
        List<String> allowedHosts = hostsByTenant.getOrDefault(tenantId, List.of());
        if (allowedHosts.isEmpty()) throw new IllegalStateException("Browser control is not configured for this account.");
        if (accessPolicy != null) accessPolicy.require("browser." + tool);
        if (!broker.connected(tenantId)) throw new IllegalStateException("The local companion is offline for this account.");
        Map<String, Object> taskInput = new LinkedHashMap<>();
        if (tool.equals("open_browser_page")) {
            String url = requiredText(input.get("url"), "Enter an approved HTTPS URL.");
            if (url.length() > 2_048) throw new IllegalArgumentException("Browser URLs must be 2,048 characters or shorter.");
            URI uri;
            try { uri = URI.create(url); } catch (IllegalArgumentException exception) { throw new IllegalArgumentException("Enter a valid HTTPS URL."); }
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443) || !allowedHosts.contains(uri.getHost().toLowerCase())) {
                throw new IllegalArgumentException("Browser navigation is limited to HTTPS pages on the configured host allowlist.");
            }
            taskInput.put("url", uri.toASCIIString());
        } else if (tool.equals("click_browser_element")) {
            String text = requiredText(input.get("text"), "Enter the exact text of a visible link or button.");
            if (text.length() > 200) throw new IllegalArgumentException("Browser element text must be 200 characters or shorter.");
            taskInput.put("text", text);
        } else if (!tool.equals("capture_browser_page")) {
            throw new IllegalArgumentException("Unsupported Browser operation.");
        }
        return new FileSystemService.ToolOutput(broker.dispatch(tenantId, tool, taskInput), null);
    }

    private static Map<String, List<String>> parseHosts(String json, ObjectMapper mapper) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            Map<String, Object> tenants = mapper.readValue(json, new TypeReference<Map<String, Object>>() { });
            Map<String, List<String>> result = new LinkedHashMap<>();
            for (Map.Entry<String, Object> tenant : tenants.entrySet()) {
                if (!tenant.getKey().matches("[A-Za-z0-9_-]{1,64}") || !(tenant.getValue() instanceof Map<?, ?> settings)) {
                    throw new IllegalStateException("AGENTOS_COMPANION_CONFIG must map tenant IDs to companion settings.");
                }
                Object rawHosts = settings.get("browserHosts");
                if (rawHosts == null) {
                    result.put(tenant.getKey(), List.of());
                    continue;
                }
                if (!(rawHosts instanceof List<?> values) || values.size() > 50) throw new IllegalStateException("browserHosts must list at most 50 exact DNS hostnames.");
                java.util.LinkedHashSet<String> hosts = new java.util.LinkedHashSet<>();
                for (Object raw : values) {
                    if (!(raw instanceof String host) || !HOST.matcher(host.trim().toLowerCase()).matches()) {
                        throw new IllegalStateException("Browser hosts must be exact public DNS names without schemes, paths, or wildcards.");
                    }
                    hosts.add(host.trim().toLowerCase());
                }
                result.put(tenant.getKey(), List.copyOf(hosts));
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

    private static String requiredText(Object value, String message) {
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException(message);
        return text.trim();
    }
}
