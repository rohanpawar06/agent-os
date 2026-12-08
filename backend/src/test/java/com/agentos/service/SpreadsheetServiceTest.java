package com.agentos.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.agentos.security.AgentOsAccessPolicy;

class SpreadsheetServiceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void createsReadsAppendsAndFiltersQuotedCsvValues() throws Exception {
        Path workspace = Files.createDirectories(temporaryDirectory.resolve("workspace"));
        FileSystemService fileSystem = new FileSystemService(workspace, temporaryDirectory.resolve("desktop"));
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        when(accessPolicy.isAllowed(anyString())).thenReturn(true);
        SpreadsheetService service = new SpreadsheetService(fileSystem, accessPolicy);

        service.execute("create_spreadsheet", Map.of(
                "path", "workspace/people.csv",
                "headers", List.of("name", "note"),
                "rows", List.of(List.of("Rohan", "hello, world"), List.of("Maya", "line one\nline two"))));
        service.execute("append_spreadsheet_row", Map.of(
                "path", "workspace/people.csv", "values", List.of("Ira", "a quote: \"hello\"")));
        @SuppressWarnings("unchecked")
        Map<String, Object> filtered = (Map<String, Object>) service.execute("filter_spreadsheet", Map.of(
                "path", "workspace/people.csv", "column", "note", "value", "a quote: \"hello\"")).data();
        @SuppressWarnings("unchecked")
        List<List<String>> rows = (List<List<String>>) filtered.get("rows");

        assertThat(fileSystem.readFile("people.csv")).contains("\"hello, world\"", "\"line one\nline two\"", "\"a quote: \"\"hello\"\"\"");
        assertThat(filtered.get("headers")).isEqualTo(List.of("name", "note"));
        assertThat(rows).containsExactly(List.of("Ira", "a quote: \"hello\""));
    }

    @Test
    void rejectsWrongWidthsAndNonCsvPaths() {
        Path workspace = temporaryDirectory.resolve("workspace");
        FileSystemService fileSystem = new FileSystemService(workspace, temporaryDirectory.resolve("desktop"));
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        when(accessPolicy.isAllowed(anyString())).thenReturn(true);
        SpreadsheetService service = new SpreadsheetService(fileSystem, accessPolicy);

        assertThatThrownBy(() -> service.execute("create_spreadsheet", Map.of(
                "path", "people.csv", "headers", List.of("name"), "rows", List.of(List.of("Rohan", "extra")))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must have 1 values");
        assertThatThrownBy(() -> service.execute("read_spreadsheet", Map.of("path", "people.txt")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(".csv");
    }
}
