package com.agentos.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.agentos.security.AgentOsAccessPolicy;

class DocumentServiceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void createsReadsAppendsAndReplacesWorkspaceDocuments() throws Exception {
        Path workspace = Files.createDirectories(temporaryDirectory.resolve("workspace"));
        Path desktop = Files.createDirectories(temporaryDirectory.resolve("desktop"));
        FileSystemService fileSystem = new FileSystemService(workspace, desktop);
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        when(accessPolicy.isAllowed(anyString())).thenReturn(true);
        DocumentService service = new DocumentService(fileSystem, accessPolicy);

        service.execute("create_document", Map.of("path", "workspace/notes.md", "content", "# First"));
        service.execute("append_document", Map.of("path", "workspace/notes.md", "content", "Second"));
        service.execute("replace_document_text", Map.of(
                "path", "workspace/notes.md", "search", "Second", "replacement", "Updated"));
        FileSystemService.ToolOutput output = service.execute("read_document", Map.of("path", "workspace/notes.md"));

        assertThat(output.text()).isEqualTo("# First\nUpdated");
        assertThat(fileSystem.readFile("notes.md")).isEqualTo("# First\nUpdated");
    }

    @Test
    void rejectsUnsupportedDocumentExtensionsAndMissingSearchText() throws Exception {
        Path workspace = temporaryDirectory.resolve("workspace");
        FileSystemService fileSystem = new FileSystemService(workspace, temporaryDirectory.resolve("desktop"));
        AgentOsAccessPolicy accessPolicy = mock(AgentOsAccessPolicy.class);
        when(accessPolicy.isAllowed(anyString())).thenReturn(true);
        DocumentService service = new DocumentService(fileSystem, accessPolicy);
        service.execute("create_document", Map.of("path", "notes.md", "content", "Existing text"));

        assertThatThrownBy(() -> service.execute("create_document", Map.of("path", "notes.pdf", "content", "text")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(".txt, .md, or .markdown");
        assertThatThrownBy(() -> service.execute("replace_document_text", Map.of(
                "path", "notes.md", "search", "missing", "replacement", "new")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not found");
    }
}
