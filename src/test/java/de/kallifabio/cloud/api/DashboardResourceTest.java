package de.kallifabio.cloud.api;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class DashboardResourceTest {

    @Test
    void buildDoesNotReplaceTheJavaScriptTemplates() throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/dashboard/index.html")) {
            assertNotNull(in);
            String html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            // Maven-Filtern wuerde ${name} durch den Projektnamen und ${id} durch die Artefakt-ID ersetzen.
            assertTrue(html.contains("${name}"), "template variable was filtered away");
            assertFalse(html.contains("de.kallifabio.cloudsystem:"), "maven coordinates leaked into the dashboard");
        }
    }
}
