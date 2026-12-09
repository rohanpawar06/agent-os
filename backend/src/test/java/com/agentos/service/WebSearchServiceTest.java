package com.agentos.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.agentos.security.AgentOsAccessPolicy;

class WebSearchServiceTest {
    @Test
    void sendsAuthenticatedSearchAndDropsUnsafeResultUrls() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://ollama.com");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        when(accessPolicy.isAllowed(anyString())).thenReturn(true);
        WebSearchService service = new WebSearchService("test-token", accessPolicy, builder);
        server.expect(requestTo("https://ollama.com/api/web_search"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer test-token"))
                .andExpect(content().json("""
                        {"query":"AgentOS release","max_results":2}
                        """))
                .andRespond(withSuccess("""
                        {"results":[
                          {"title":"Release notes","url":"https://example.com/release","content":"Latest release"},
                          {"title":"Unsafe","url":"javascript:alert(1)","content":"Ignore this result"}
                        ]}
                        """, MediaType.APPLICATION_JSON));

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) service.search(Map.of(
                "query", "AgentOS release", "max_results", 2)).data();
        @SuppressWarnings("unchecked")
        List<Map<String, String>> results = (List<Map<String, String>>) result.get("results");

        assertThat(result.get("query")).isEqualTo("AgentOS release");
        assertThat(results).containsExactly(Map.of(
                "title", "Release notes", "url", "https://example.com/release", "content", "Latest release"));
        server.verify();
    }

    @Test
    void rejectsSearchWithoutAKeyAndOverlongQueriesBeforeSendingRequests() {
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        WebSearchService disabled = new WebSearchService("", accessPolicy,
                RestClient.builder().baseUrl("https://ollama.com"));
        assertThatThrownBy(() -> disabled.search(Map.of("query", "latest AgentOS")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("not configured");

        WebSearchService configured = new WebSearchService("test-token", accessPolicy,
                RestClient.builder().baseUrl("https://ollama.com"));
        assertThatThrownBy(() -> configured.search(Map.of("query", "x".repeat(501))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("shorter than 500");
    }
}
