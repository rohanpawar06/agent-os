package com.agentos.service;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

/** Per-tenant Google Calendar connector using restricted OAuth refresh-token configuration. */
@Service
public class GoogleCalendarService {
    private static final int MAX_DESCRIPTION = 4_000;
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private final Map<String, CalendarAccount> accounts;
    private final AgentOsAccessPolicy accessPolicy;
    private final ObjectMapper objectMapper;
    private final RestClient googleClient;
    private final RestClient oauthClient;

    public GoogleCalendarService(@Value("${agentos.google-connectors:}") String connectorJson,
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
        Map<String, Object> eventFields = Map.of(
                "summary", Map.of("type", "string", "description", "Event title."),
                "description", Map.of("type", "string", "description", "Optional plain-text event description, up to 4,000 characters."),
                "location", Map.of("type", "string", "description", "Optional event location."),
                "start", Map.of("type", "string", "description", "Event start as RFC 3339 date-time with timezone offset."),
                "end", Map.of("type", "string", "description", "Event end as RFC 3339 date-time with timezone offset."));
        Map<String, Object> listProperties = new LinkedHashMap<>();
        listProperties.put("time_min", Map.of("type", "string", "description", "Optional RFC 3339 lower bound."));
        listProperties.put("time_max", Map.of("type", "string", "description", "Optional RFC 3339 upper bound."));
        listProperties.put("max_results", Map.of("type", "integer", "description", "Maximum events to return (1-100, default 25)."));
        Map<String, Object> createProperties = new LinkedHashMap<>(eventFields);
        createProperties.put("send_updates", Map.of("type", "string", "enum", List.of("none", "all", "externalOnly"),
                "description", "Whether to notify attendees; defaults to none."));
        Map<String, Object> updateProperties = new LinkedHashMap<>(eventFields);
        updateProperties.put("event_id", Map.of("type", "string", "description", "ID of an event on your configured calendar."));
        return List.of(
                tool("list_calendar_events", "List events in the configured Google Calendar within an optional time range.", listProperties, List.of()),
                tool("create_calendar_event", "Create an event in the configured Google Calendar. Attendee invitations are not supported.", createProperties, List.of("summary", "start", "end")),
                tool("update_calendar_event", "Update the title, description, location, or time of an event on the configured Google Calendar.", updateProperties, List.of("event_id")));
    }

    public FileSystemService.ToolOutput execute(String tool, Map<String, Object> input) {
        CalendarAccount account = accounts.get(TenantContext.tenantId());
        if (account == null) throw new IllegalStateException("Google Calendar is not connected for this account.");
        if (accessPolicy != null) accessPolicy.require("calendar." + tool);
        try {
            return switch (tool) {
                case "list_calendar_events" -> listEvents(account, input);
                case "create_calendar_event" -> createEvent(account, input);
                case "update_calendar_event" -> updateEvent(account, input);
                default -> throw new IllegalArgumentException("Unsupported Calendar operation.");
            };
        } catch (RestClientException exception) {
            throw new IllegalStateException("Google Calendar could not complete the request. Check the account connection, granted scopes, and calendar access.");
        }
    }

    private FileSystemService.ToolOutput listEvents(CalendarAccount account, Map<String, Object> input) {
        String timeMin = optionalText(input.get("time_min"), "time_min must be text.");
        String timeMax = optionalText(input.get("time_max"), "time_max must be text.");
        validateDateTime(timeMin, "time_min");
        validateDateTime(timeMax, "time_max");
        if (timeMin != null && timeMax != null && !OffsetDateTime.parse(timeMax).isAfter(OffsetDateTime.parse(timeMin))) {
            throw new IllegalArgumentException("time_max must be later than time_min.");
        }
        int maxResults = integer(input.get("max_results"), 25, 1, 100);
        UriComponentsBuilder uri = calendarEventsUri(account).queryParam("singleEvents", true)
                .queryParam("orderBy", "startTime").queryParam("maxResults", maxResults)
                .queryParam("fields", "items(id,summary,description,location,start,end,htmlLink,status),nextPageToken");
        if (timeMin != null) uri.queryParam("timeMin", timeMin);
        if (timeMax != null) uri.queryParam("timeMax", timeMax);
        Map<?, ?> response = request(account, uri.build().encode().toUri(), null, false);
        List<Map<String, Object>> events = new ArrayList<>();
        if (response.get("items") instanceof List<?> items) {
            for (Object item : items) {
                if (item instanceof Map<?, ?> event) events.add(normalizeEvent(event));
                if (events.size() >= maxResults) break;
            }
        }
        return new FileSystemService.ToolOutput(Map.of("calendar", account.calendarId(), "events", events,
                "nextPageAvailable", response.get("nextPageToken") instanceof String), null);
    }

    private FileSystemService.ToolOutput createEvent(CalendarAccount account, Map<String, Object> input) {
        Map<String, Object> body = eventBody(input, true);
        String sendUpdates = optionalText(input.get("send_updates"), "send_updates must be text.");
        if (sendUpdates == null) sendUpdates = "none";
        if (!List.of("none", "all", "externalOnly").contains(sendUpdates)) throw new IllegalArgumentException("send_updates must be none, all, or externalOnly.");
        URI uri = calendarEventsUri(account).queryParam("sendUpdates", sendUpdates).build().encode().toUri();
        Map<?, ?> event = request(account, uri, body, true);
        return new FileSystemService.ToolOutput(Map.of("calendar", account.calendarId(), "event", normalizeEvent(event)), null);
    }

    private FileSystemService.ToolOutput updateEvent(CalendarAccount account, Map<String, Object> input) {
        String eventId = requiredText(input.get("event_id"), "Choose an event_id returned by list_calendar_events.");
        if (eventId.length() > 1_024 || eventId.contains("/") || eventId.contains("\\")) throw new IllegalArgumentException("event_id is invalid.");
        Map<String, Object> body = eventBody(input, false);
        body.remove("start");
        body.remove("end");
        if (body.isEmpty()) {
            Object start = input.get("start");
            Object end = input.get("end");
            if (start != null) body.put("start", Map.of("dateTime", validDateTime(start, "start")));
            if (end != null) body.put("end", Map.of("dateTime", validDateTime(end, "end")));
        } else {
            if (input.get("start") != null) body.put("start", Map.of("dateTime", validDateTime(input.get("start"), "start")));
            if (input.get("end") != null) body.put("end", Map.of("dateTime", validDateTime(input.get("end"), "end")));
        }
        if (body.isEmpty()) throw new IllegalArgumentException("Provide at least one event field to update.");
        URI uri = calendarEventsUri(account).pathSegment(eventId).build().encode().toUri();
        Map<?, ?> event = request(account, uri, body, true, true);
        return new FileSystemService.ToolOutput(Map.of("calendar", account.calendarId(), "event", normalizeEvent(event)), null);
    }

    private static Map<String, Object> eventBody(Map<String, Object> input, boolean requireTimes) {
        Map<String, Object> body = new LinkedHashMap<>();
        String summary = optionalText(input.get("summary"), "summary must be text.");
        if (summary != null) {
            if (summary.length() > 500) throw new IllegalArgumentException("Event titles must be 500 characters or shorter.");
            body.put("summary", summary);
        } else if (requireTimes) throw new IllegalArgumentException("Enter an event title.");
        String description = optionalText(input.get("description"), "description must be text.");
        if (description != null) {
            if (description.length() > MAX_DESCRIPTION) throw new IllegalArgumentException("Event descriptions must be 4,000 characters or shorter.");
            body.put("description", description);
        }
        String location = optionalText(input.get("location"), "location must be text.");
        if (location != null) {
            if (location.length() > 500) throw new IllegalArgumentException("Event locations must be 500 characters or shorter.");
            body.put("location", location);
        }
        String start = input.get("start") == null ? null : validDateTime(input.get("start"), "start");
        String end = input.get("end") == null ? null : validDateTime(input.get("end"), "end");
        if (requireTimes && (start == null || end == null)) throw new IllegalArgumentException("An event needs both start and end times.");
        if (start != null) body.put("start", Map.of("dateTime", start));
        if (end != null) body.put("end", Map.of("dateTime", end));
        if (start != null && end != null && !OffsetDateTime.parse(end).isAfter(OffsetDateTime.parse(start))) {
            throw new IllegalArgumentException("The event end must be after the start.");
        }
        return body;
    }

    private Map<?, ?> request(CalendarAccount account, URI uri, Object body, boolean write) {
        return request(account, uri, body, write, false);
    }

    private Map<?, ?> request(CalendarAccount account, URI uri, Object body, boolean write, boolean patch) {
        String token = accessToken(account);
        RestClient.RequestBodySpec request = body == null
                ? googleClient.method(org.springframework.http.HttpMethod.GET).uri(uri)
                : googleClient.method(patch ? org.springframework.http.HttpMethod.PATCH : org.springframework.http.HttpMethod.POST).uri(uri)
                        .contentType(MediaType.APPLICATION_JSON).body(body);
        Map<?, ?> response = request.header("Authorization", "Bearer " + token).accept(MediaType.APPLICATION_JSON)
                .exchange((clientRequest, clientResponse) -> {
                    if (!clientResponse.getStatusCode().is2xxSuccessful()) {
                        throw new IllegalStateException("Google Calendar returned HTTP " + clientResponse.getStatusCode().value() + ".");
                    }
                    byte[] bytes = clientResponse.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
                    if (bytes.length > MAX_RESPONSE_BYTES) throw new IllegalStateException("Google Calendar response exceeded the size limit.");
                    return objectMapper.readValue(bytes, new TypeReference<Map<String, Object>>() { });
                });
        if (response == null) throw new IllegalStateException("Google Calendar returned an empty response.");
        return response;
    }

    private String accessToken(CalendarAccount account) {
        synchronized (account) {
            if (account.accessToken != null && Instant.now().isBefore(account.expiresAt.minusSeconds(60))) return account.accessToken;
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("client_id", account.clientId());
            form.add("client_secret", account.clientSecret());
            form.add("refresh_token", account.refreshToken());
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

    private UriComponentsBuilder calendarEventsUri(CalendarAccount account) {
        return UriComponentsBuilder.fromUriString("https://www.googleapis.com/calendar/v3/calendars")
                .pathSegment(account.calendarId()).pathSegment("events");
    }

    private static Map<String, Object> normalizeEvent(Map<?, ?> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        copyText(raw, result, "id", 1024);
        copyText(raw, result, "summary", 500);
        copyText(raw, result, "description", MAX_DESCRIPTION);
        copyText(raw, result, "location", 500);
        copyText(raw, result, "htmlLink", 2048);
        copyText(raw, result, "status", 40);
        for (String field : List.of("start", "end")) {
            if (raw.get(field) instanceof Map<?, ?> date) {
                Object value = date.get("dateTime");
                if (!(value instanceof String)) value = date.get("date");
                if (value instanceof String text) result.put(field, text.length() > 128 ? text.substring(0, 128) : text);
            }
        }
        return Map.copyOf(result);
    }

    private static void copyText(Map<?, ?> source, Map<String, Object> target, String field, int limit) {
        if (source.get(field) instanceof String text) target.put(field, text.length() > limit ? text.substring(0, limit) + "…" : text);
    }

    private static Map<String, CalendarAccount> parseAccounts(String json, ObjectMapper mapper) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            Map<String, Object> tenants = mapper.readValue(json, new TypeReference<Map<String, Object>>() { });
            Map<String, CalendarAccount> result = new LinkedHashMap<>();
            for (Map.Entry<String, Object> tenant : tenants.entrySet()) {
                if (!tenant.getKey().matches("[A-Za-z0-9_-]{1,64}") || !(tenant.getValue() instanceof Map<?, ?> config)) {
                    throw new IllegalStateException("AGENTOS_GOOGLE_CONNECTORS must map tenant IDs to account credentials.");
                }
                Object clientId = config.get("clientId");
                Object clientSecret = config.get("clientSecret");
                Object refreshToken = config.get("refreshToken");
                Object calendarId = config.get("calendarId");
                if (!(clientId instanceof String id) || id.isBlank() || !(clientSecret instanceof String secret) || secret.isBlank()
                        || !(refreshToken instanceof String refresh) || refresh.isBlank()) {
                    throw new IllegalStateException("Each Google account requires clientId, clientSecret, and refreshToken.");
                }
                if (id.length() > 256 || secret.length() > 512 || refresh.length() > 4096) throw new IllegalStateException("Google account credentials exceed configured limits.");
                String configuredCalendar = calendarId instanceof String value && !value.isBlank() ? value.trim() : "primary";
                if (configuredCalendar.length() > 256 || configuredCalendar.contains("/") || configuredCalendar.contains("\\")) {
                    throw new IllegalStateException("Google Calendar ID is invalid.");
                }
                result.put(tenant.getKey(), new CalendarAccount(id.trim(), secret.trim(), refresh.trim(), configuredCalendar));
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
        String text = optionalText(value, message);
        if (text == null) throw new IllegalArgumentException(message);
        return text;
    }

    private static String optionalText(Object value, String message) {
        if (value == null) return null;
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException(message);
        return text.trim();
    }

    private static String validDateTime(Object value, String name) {
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException(name + " must be an RFC 3339 date-time.");
        try {
            OffsetDateTime.parse(text.trim());
            return text.trim();
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException(name + " must include a timezone offset, for example 2026-12-05T10:00:00+05:30.");
        }
    }

    private static void validateDateTime(String value, String name) {
        if (value != null) validDateTime(value, name);
    }

    private static int integer(Object raw, int fallback, int min, int max) {
        if (raw == null) return fallback;
        if (!(raw instanceof Number value) || value.doubleValue() != value.intValue() || value.intValue() < min || value.intValue() > max) {
            throw new IllegalArgumentException("max_results must be an integer between 1 and 100.");
        }
        return value.intValue();
    }

    private static final class CalendarAccount {
        private final String clientId;
        private final String clientSecret;
        private final String refreshToken;
        private final String calendarId;
        private String accessToken;
        private Instant expiresAt = Instant.EPOCH;

        private CalendarAccount(String clientId, String clientSecret, String refreshToken, String calendarId) {
            this.clientId = clientId;
            this.clientSecret = clientSecret;
            this.refreshToken = refreshToken;
            this.calendarId = calendarId;
        }
        String clientId() { return clientId; }
        String clientSecret() { return clientSecret; }
        String refreshToken() { return refreshToken; }
        String calendarId() { return calendarId; }
    }
}
