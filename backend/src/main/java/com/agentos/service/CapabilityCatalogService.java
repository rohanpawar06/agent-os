package com.agentos.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import com.agentos.security.AgentOsAccessPolicy;

@Service
public class CapabilityCatalogService {
    private final ToolDispatchService tools;
    private final FileSystemService fileSystem;
    private final AgentOsAccessPolicy accessPolicy;

    public CapabilityCatalogService(ToolDispatchService tools, FileSystemService fileSystem, AgentOsAccessPolicy accessPolicy) {
        this.tools = tools;
        this.fileSystem = fileSystem;
        this.accessPolicy = accessPolicy;
    }

    public List<Map<String, Object>> list() {
        Map<String, List<Map<String, Object>>> implemented = new LinkedHashMap<>();
        for (Map<String, Object> tool : tools.allImplementedTools()) {
            implemented.computeIfAbsent(String.valueOf(tool.get("capability")), ignored -> new ArrayList<>()).add(tool);
        }
        List<Map<String, Object>> catalog = new ArrayList<>();
        catalog.add(implemented("filesystem", "Files & folders", "List, read, write, search, copy, move, and delete within your assigned workspace.", "Workspace root is isolated per account. Desktop access is available only in local mode.", implemented));
        catalog.add(implemented("documents", "Documents", "Create and edit plain text and Markdown files in your workspace.", "Supports .txt, .md, and .markdown files.", implemented));
        catalog.add(implemented("spreadsheets", "Spreadsheets", "Create, read, append, and filter CSV spreadsheets.", "CSV only; large reads are bounded to a safe preview.", implemented));
        Map<String, Object> webSearch = new LinkedHashMap<>(implemented("web", "Web search",
                "Search public web pages for current information and cite the returned sources.",
                "Set OLLAMA_API_KEY and grant web.search_web to each account that may use live search. Queries are sent to Ollama's hosted search API.", implemented));
        if (!tools.webSearchConfigured()) webSearch.put("status", "requires_configuration");
        catalog.add(Map.copyOf(webSearch));
        if (tools.browserConnected()) {
            catalog.add(implemented("browser", "Browser control", "Navigate approved sites, capture visible page text, and click by exact visible text in the paired local browser.",
                    "The per-tenant HTTPS host allowlist applies on both the server and the companion. Browser data stays on the user's computer except page text requested by the user.", implemented));
        } else {
            catalog.add(connector("browser", "Browser control", "Navigate approved sites and operate a private browser profile on the user's own computer.",
                    "Configure exact public HTTPS hosts in AGENTOS_COMPANION_CONFIG, install the companion's Chromium browser, and keep the companion running.",
                    List.of("open_browser_page", "capture_browser_page", "click_browser_element")));
        }
        if (tools.terminalConnected()) {
            catalog.add(implemented("terminal", "Terminal", "Run fixed, administrator-approved commands on the connected local computer.",
                    "Commands and arguments are fixed by the companion's local configuration and run in its configured working directory.", implemented));
        } else {
            catalog.add(connector("terminal", "Terminal", "Run fixed, administrator-approved commands on a user's own computer.",
                    "Configure AGENTOS_COMPANION_CONFIG and pair the local companion. Each command ID maps to fixed executable arguments on that computer; arbitrary shell input is not sent.",
                    List.of("run_approved_command", "read_command_output")));
        }
        if (tools.databasesConfigured()) {
            catalog.add(implemented("databases", "Databases", "Discover, describe, and read rows from allowlisted PostgreSQL or MySQL tables.",
                    "Read-only access only. Configure an explicit per-tenant table allowlist and use a database account with SELECT-only privileges.", implemented));
        } else {
            catalog.add(connector("databases", "Databases", "Discover, describe, and read rows from configured PostgreSQL or MySQL sources.",
                    "Set AGENTOS_DATABASE_CONNECTORS with per-tenant host, credentials, TLS mode, and explicit schema.table allowlists; grant only the needed databases.* permissions.",
                    List.of("list_database_tables", "describe_database_table", "read_database_table")));
        }
        if (tools.emailConfigured()) {
            catalog.add(implemented("email", "Email", "Search Gmail, create drafts, and send an existing draft.",
                    "Per-user OAuth connection. Search, draft creation, and sending each require a separate email.* permission. Sending is limited to an existing AgentOS draft.", implemented));
        } else {
            catalog.add(connector("email", "Email", "Search Gmail, create drafts, and send an existing draft.",
                    "Set AGENTOS_GOOGLE_CONNECTORS with per-user OAuth credentials and Gmail scopes. Grant only the needed email.* permissions.",
                    List.of("search_email", "create_email_draft", "send_email")));
        }
        if (tools.calendarConfigured()) {
            catalog.add(implemented("calendar", "Calendar", "List, create, and update events in the connected Google Calendar.",
                    "Per-user OAuth refresh-token connection. Viewing, creating, and updating events each require their own calendar.* permission.", implemented));
        } else {
            catalog.add(connector("calendar", "Calendar", "List, create, and update events in a connected Google Calendar.",
                    "Set AGENTOS_GOOGLE_CONNECTORS with per-user Google OAuth client credentials and a refresh token. Grant only the needed calendar.* permissions.",
                    List.of("list_calendar_events", "create_calendar_event", "update_calendar_event")));
        }
        if (tools.apiIntegrationsConfigured()) {
            catalog.add(implemented("integrations", "API integrations", "Call the HTTPS API operations configured for this account.",
                    "Services, paths, methods, query parameter names, and headers are configured by the deployment administrator per tenant. Arbitrary URLs and redirects are blocked.", implemented));
        } else {
            catalog.add(connector("integrations", "API integrations", "Connect to administrator-approved external API operations.",
                    "Set AGENTOS_API_CONNECTORS with per-tenant HTTPS services and explicitly allowed operations, then grant integrations.call_approved_api. Arbitrary URLs are blocked.",
                    List.of("call_approved_api")));
        }
        return List.copyOf(catalog);
    }

    public Map<String, Object> security() {
        return Map.of("mode", accessPolicy.mode(), "tenantId", accessPolicy.tenantMode() ? com.agentos.security.TenantContext.tenantId() : "local",
                "workspaceIsolation", accessPolicy.tenantMode(), "desktopAccess", !accessPolicy.tenantMode(),
                "rateLimitPerMinute", accessPolicy.tenantMode() ? 120 : 0);
    }

    private Map<String, Object> implemented(String id, String name, String description, String configuration,
                                             Map<String, List<Map<String, Object>>> groups) {
        List<Map<String, Object>> groupTools = groups.getOrDefault(id, List.of());
        long enabledCount = groupTools.stream().filter(tool -> Boolean.TRUE.equals(tool.get("enabled"))).count();
        String status = enabledCount > 0 ? "available" : "permission_required";
        return Map.of("id", id, "name", name, "description", description, "configuration", configuration,
                "status", status, "tools", groupTools, "enabledToolCount", enabledCount);
    }

    private static Map<String, Object> connector(String id, String name, String description, String configuration, List<String> toolNames) {
        List<Map<String, Object>> entries = toolNames.stream().map(tool -> Map.<String, Object>of(
                "name", tool, "description", "Configure this tenant's connector or companion to enable the operation.", "enabled", false, "status", "requires_connector")).toList();
        return Map.of("id", id, "name", name, "description", description, "configuration", configuration,
                "status", "requires_connector", "tools", entries, "enabledToolCount", 0);
    }
}
