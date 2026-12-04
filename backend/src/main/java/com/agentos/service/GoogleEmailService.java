package com.agentos.service;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import com.agentos.security.AgentOsAccessPolicy;
import com.agentos.security.TenantContext;

/** Per-tenant Gmail connector with search, draft creation, and explicit draft sending. */
@Service
public class GoogleEmailService {
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,63}");
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private final Map<String, GoogleAccount> accounts;
    private final AgentOsAccessPolicy accessPolicy;
    private final ObjectMapper objectMapper;
    private final RestClient googleClient;
    private final RestClient oauthClient;

    public GoogleEmailService(@Value("${agentos.google-connectors:}") String connectorJson,
                              AgentOsAccessPolicy accessPolicy, ObjectMapper objectMapper) {
        this.accessPolicy = accessPolicy;
        this.objectMapper = objectMapper;
        this.accounts = parseAccounts(connectorJson, objectMapper);
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory();
        requestFactory.setReadTimeout(Duration.ofSeconds(20));
        this.googleClient = RestClient.builder().requestFactory(requestFactory).build();
        JdkClientHttpRequestFactory tokenRequestFactory = new JdkClientHttpRequestFactory();
        tokenRequestFactory.setReadTimeout(Duration.ofSeconds(10));
        this.oauthClient = RestClient.builder().requestFactory(tokenRequestFactory).build();
    }

    public boolean configuredForCurrentTenant() {
        return accounts.containsKey(TenantContext.tenantId());
    }

    public List<Map<String, Object>> allTools() {
        if (!configuredForCurrentTenant()) return List.of();
        Map<String, Object> searchProperties = new LinkedHashMap<>();
        searchProperties.put("query", Map.of("type", "string", "description", "Gmail search query, for example from:alice@example.com or newer_than:7d."));
        searchProperties.put("max_results", Map.of("type", "integer", "description", "Maximum messages to return (1-10, default 5)."));
        Map<String, Object> draftProperties = new LinkedHashMap<>();
        draftProperties.put("to", Map.of("type", "array", "items", Map.of("type", "string"), "description", "Recipient email addresses, up to 10."));
        draftProperties.put("subject", Map.of("type", "string", "description", "Email subject, up to 500 characters."));
        draftProperties.put("body", Map.of("type", "string", "description", "Plain text email body, up to 10,000 characters."));
        Map<String, Object> sendProperties = Map.of("draft_id", Map.of("type", "string", "description", "ID returned by create_email_draft."));
        return List.of(
                tool("search_email", "Search the connected Gmail account and return bounded message metadata and snippets.", searchProperties, List.of("query")),
                tool("create_email_draft", "Create a plain-text Gmail draft without sending it.", draftProperties, List.of("to", "subject", "body")),
                tool("send_email", "Send an existing Gmail draft created through AgentOS.", sendProperties, List.of("draft_id")));
    }

    public FileSystemService.ToolOutput execute(String tool, Map<String, Object> input) {
        GoogleAccount account = accounts.get(TenantContext.tenantId());
        if (account == null) throw new IllegalStateException("Gmail is not connected for this account.");
        if (accessPolicy != null) accessPolicy.require("email." + tool);
        try {
            return switch (tool) {
                case "search_email" -> search(account, input);
                case "create_email_draft" -> createDraft(account, input);
                case "send_email" -> sendDraft(account, input);
                default -> throw new IllegalArgumentException("Unsupported Email operation.");
            };
        } catch (RestClientException exception) {
            throw new IllegalStateException("Gmail could not complete the request. Check the account connection and granted Gmail scopes.");
        }
    }

    private FileSystemService.ToolOutput search(GoogleAccount account, Map<String, Object> input) {
        String query = requiredText(input.get("query"), "Enter a Gmail search query.");
        if (query.length() > 500) throw new IllegalArgumentException("Gmail search queries must be 500 characters or shorter.");
        int maxResults = integer(input.get("max_results"), 5, 1, 10);
        URI listUri = UriComponentsBuilder.fromUriString("https://gmail.googleapis.com/gmail/v1/users/me/messages")
                .queryParam("q", query).queryParam("maxResults", maxResults).build().encode().toUri();
        Map<?, ?> response = request(account, listUri, null, org.springframework.http.HttpMethod.GET);
        List<Map<String, Object>> messages = new ArrayList<>();
        if (response.get("messages") instanceof List<?> items) {
            for (Object item : items.stream().limit(maxResults).toList()) {
                if (!(item instanceof Map<?, ?> message) || !(message.get("id") instanceof String id)
                        || id.length() > 1024 || id.contains("/")) continue;
                URI metadataUri = UriComponentsBuilder.fromUriString("https://gmail.googleapis.com/gmail/v1/users/me/messages")
                        .pathSegment(id).queryParam("format", "metadata").queryParam("metadataHeaders", "From")
                        .queryParam("metadataHeaders", "To").queryParam("metadataHeaders", "Subject")
                        .queryParam("metadataHeaders", "Date")
                        .queryParam("fields", "id,threadId,snippet,internalDate,payload(headers(name,value))")
                        .build().encode().toUri();
                Map<?, ?> detail = request(account, metadataUri, null, org.springframework.http.HttpMethod.GET);
                messages.add(normalizeMessage(detail));
            }
        }
        return new FileSystemService.ToolOutput(Map.of("query", query, "messages", messages,
                "nextPageAvailable", response.get("nextPageToken") instanceof String), null);
    }

    private FileSystemService.ToolOutput createDraft(GoogleAccount account, Map<String, Object> input) {
        List<String> recipients = recipients(input.get("to"));
        String subject = requiredText(input.get("subject"), "Enter an email subject.");
        String body = requiredText(input.get("body"), "Enter the email body.");
        if (subject.length() > 500 || containsLineBreak(subject)) throw new IllegalArgumentException("Email subjects must be 500 characters or shorter and cannot contain line breaks.");
        if (body.length() > 10_000) throw new IllegalArgumentException("Email bodies must be 10,000 characters or shorter.");
        String encodedSubject = Base64.getEncoder().encodeToString(subject.getBytes(StandardCharsets.UTF_8));
        String mime = "To: " + String.join(", ", recipients) + "\r\n"
                + "Subject: =?UTF-8?B?" + encodedSubject + "?=\r\n"
                + "MIME-Version: 1.0\r\nContent-Type: text/plain; charset=UTF-8\r\n"
                + "Content-Transfer-Encoding: base64\r\n\r\n"
                + Base64.getMimeEncoder(76, "\r\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(body.getBytes(StandardCharsets.UTF_8));
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(mime.getBytes(StandardCharsets.UTF_8));
        URI uri = URI.create("https://gmail.googleapis.com/gmail/v1/users/me/drafts");
        Map<?, ?> response = request(account, uri, Map.of("message", Map.of("raw", raw)), org.springframework.http.HttpMethod.POST);
        Map<String, Object> output = new LinkedHashMap<>();
        copyText(response, output, "id", 1024);
        output.put("to", recipients);
        output.put("subject", subject);
        output.put("status", "draft");
        if (response.get("id") == null) throw new IllegalStateException("Gmail did not return a draft ID.");
        return new FileSystemService.ToolOutput(output, null);
    }

    private FileSystemService.ToolOutput sendDraft(GoogleAccount account, Map<String, Object> input) {
        String draftId = requiredText(input.get("draft_id"), "Choose the ID returned by create_email_draft.");
        if (draftId.length() > 1024 || draftId.contains("/") || draftId.contains("\\")) throw new IllegalArgumentException("draft_id is invalid.");
        URI uri = URI.create("https://gmail.googleapis.com/gmail/v1/users/me/drafts/send");
        Map<?, ?> response = request(account, uri, Map.of("id", draftId), org.springframework.http.HttpMethod.POST);
        Map<String, Object> output = new LinkedHashMap<>();
        copyText(response, output, "id", 1024);
        copyText(response, output, "threadId", 1024);
        output.put("status", "sent");
        return new FileSystemService.ToolOutput(output, null);
    }

    private Map<?, ?> request(GoogleAccount account, URI uri, Object body, org.springframework.http.HttpMethod method) {
        String token = accessToken(account);
        RestClient.RequestBodySpec request = googleClient.method(method).uri(uri)
                .header("Authorization", "Bearer " + token).accept(MediaType.APPLICATION_JSON);
        if (body != null) request.contentType(MediaType.APPLICATION_JSON);
        return (body == null ? request : request.body(body)).exchange((clientRequest, response) -> {
            if (!response.getStatusCode().is2xxSuccessful()) throw new IllegalStateException("Gmail returned HTTP " + response.getStatusCode().value() + ".");
            byte[] bytes = response.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_RESPONSE_BYTES) throw new IllegalStateException("Gmail response exceeded the size limit.");
            return objectMapper.readValue(bytes, new TypeReference<Map<String, Object>>() { });
        });
    }

    private String accessToken(GoogleAccount account) {
        synchronized (account) {
            if (account.accessToken != null && Instant.now().isBefore(account.expiresAt.minusSeconds(60))) return account.accessToken;
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("client_id", account.clientId);
            form.add("client_secret", account.clientSecret);
            form.add("refresh_token", account.refreshToken);
            form.add("grant_type", "refresh_token");
            Map<?, ?> response = oauthClient.post().uri("https://oauth2.googleapis.com/token")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).retrieve().body(Map.class);
            if (response == null || !(response.get("access_token") instanceof String token)
                    || !(response.get("expires_in") instanceof Number seconds) || token.isBlank()) {
                throw new IllegalStateException("Google OAuth did not return a valid access token.");
            }
            account.accessToken = token;
            account.expiresAt = Instant.now().plusSeconds(Math.max(60, seconds.longValue()));
            return token;
        }
    }

    private static List<String> recipients(Object raw) {
        if (!(raw instanceof List<?> values) || values.isEmpty() || values.size() > 10) {
            throw new IllegalArgumentException("to must contain between 1 and 10 email addresses.");
        }
        List<String> result = new ArrayList<>();
        for (Object value : values) {
            if (!(value instanceof String address) || !EMAIL.matcher(address.trim()).matches()) {
                throw new IllegalArgumentException("Every recipient must be a valid email address.");
            }
            result.add(address.trim());
        }
        return List.copyOf(result);
    }

    private static Map<String, Object> normalizeMessage(Map<?, ?> raw) {
        Map<String, Object> message = new LinkedHashMap<>();
        copyText(raw, message, "id", 1024);
        copyText(raw, message, "threadId", 1024);
        copyText(raw, message, "snippet", 2_000);
        copyText(raw, message, "internalDate", 32);
        Map<String, String> headers = new LinkedHashMap<>();
        if (raw.get("payload") instanceof Map<?, ?> payload && payload.get("headers") instanceof List<?> values) {
            for (Object value : values) {
                if (value instanceof Map<?, ?> header && header.get("name") instanceof String name && header.get("value") instanceof String text) {
                    if (List.of("from", "to", "subject", "date").contains(name.toLowerCase(java.util.Locale.ROOT))) {
                        headers.put(name.toLowerCase(java.util.Locale.ROOT), text.substring(0, Math.min(500, text.length())));
                    }
                }
            }
        }
        message.put("headers", headers);
        return Map.copyOf(message);
    }

    private static void copyText(Map<?, ?> source, Map<String, Object> target, String field, int limit) {
        if (source.get(field) instanceof String text) target.put(field, text.length() > limit ? text.substring(0, limit) + "…" : text);
    }

    private static Map<String, GoogleAccount> parseAccounts(String json, ObjectMapper mapper) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            Map<String, Object> tenants = mapper.readValue(json, new TypeReference<Map<String, Object>>() { });
            Map<String, GoogleAccount> result = new LinkedHashMap<>();
            for (Map.Entry<String, Object> tenant : tenants.entrySet()) {
                if (!tenant.getKey().matches("[A-Za-z0-9_-]{1,64}") || !(tenant.getValue() instanceof Map<?, ?> config)) {
                    throw new IllegalStateException("AGENTOS_GOOGLE_CONNECTORS must map tenant IDs to account credentials.");
                }
                Object id = config.get("clientId");
                Object secret = config.get("clientSecret");
                Object refresh = config.get("refreshToken");
                if (!(id instanceof String clientId) || clientId.isBlank() || !(secret instanceof String clientSecret) || clientSecret.isBlank()
                        || !(refresh instanceof String refreshToken) || refreshToken.isBlank()) {
                    throw new IllegalStateException("Each Google account requires clientId, clientSecret, and refreshToken.");
                }
                if (clientId.length() > 256 || clientSecret.length() > 512 || refreshToken.length() > 4096) {
                    throw new IllegalStateException("Google account credentials exceed configured limits.");
                }
                result.put(tenant.getKey(), new GoogleAccount(clientId.trim(), clientSecret.trim(), refreshToken.trim()));
            }
            return Map.copyOf(result);
        } catch (RuntimeException exception) {
            if (exception instanceof IllegalStateException state) throw state;
            throw new IllegalStateException("AGENTOS_GOOGLE_CONNECTORS must contain valid Google OAuth configuration.", exception);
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

    private static int integer(Object raw, int fallback, int min, int max) {
        if (raw == null) return fallback;
        if (!(raw instanceof Number value) || value.doubleValue() != value.intValue() || value.intValue() < min || value.intValue() > max) {
            throw new IllegalArgumentException("max_results must be an integer between 1 and 10.");
        }
        return value.intValue();
    }

    private static boolean containsLineBreak(String text) {
        return text.contains("\r") || text.contains("\n");
    }

    private static final class GoogleAccount {
        private final String clientId;
        private final String clientSecret;
        private final String refreshToken;
        private String accessToken;
        private Instant expiresAt = Instant.EPOCH;

        private GoogleAccount(String clientId, String clientSecret, String refreshToken) {
            this.clientId = clientId;
            this.clientSecret = clientSecret;
            this.refreshToken = refreshToken;
        }
    }
}
