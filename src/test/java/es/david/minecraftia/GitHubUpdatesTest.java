package es.david.minecraftia;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GitHubUpdatesTest {
    @Test void comparesAllNumericPartsAndAcceptsOldTags() {
        assertTrue(GitHubUpdates.compare("v1.26.11.22.10", "1.26.11.22.2") > 0);
        assertTrue(GitHubUpdates.compare("v1.2.0", "1.26.11.22.2") < 0);
        assertTrue(GitHubUpdates.compare("v1.26.12.1.1", "1.26.11.30.9") > 0);
        assertEquals(0, GitHubUpdates.compare("v1.26.11.22.2", "1.26.11.22.2"));
    }

    @Test void rejectsRedirectsOutsideThePublicRepository() {
        assertTrue(GitHubUpdates.newerRelease("/davidmotog/IA-Minecraft-chat/releases/tag/v1.2.0", "1.2.0").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> GitHubUpdates.newerRelease(
                "https://example.com/davidmotog/IA-Minecraft-chat/releases/tag/v8.0", "1.2.0"));
        assertThrows(IllegalArgumentException.class, () -> GitHubUpdates.newerRelease(
                "/other/other-repository/releases/tag/v8.0", "1.2.0"));
        assertThrows(IllegalArgumentException.class, () -> GitHubUpdates.newerRelease(
                "/davidmotog/IA-Minecraft-chat/releases/tag/v8.0%2F..", "1.2.0"));
    }

    @Test void asynchronousRequestFindsNewerReleaseAndUsesTheTrustedRepositoryUrl() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("Location", "https://github.com/davidmotog/IA-Minecraft-chat/releases/tag/v1.26.11.22.3");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
        try (GitHubUpdates github = new GitHubUpdates(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))) {
            var result = github.check("1.26.11.22.2").get(5, TimeUnit.SECONDS).orElseThrow();
            assertEquals("v1.26.11.22.3", result.tag());
            assertEquals("https://github.com/davidmotog/IA-Minecraft-chat/releases/tag/v1.26.11.22.3", result.url());
        } finally { server.stop(0); }
    }
}
