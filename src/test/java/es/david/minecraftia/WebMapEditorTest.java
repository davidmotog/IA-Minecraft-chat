package es.david.minecraftia;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class WebMapEditorTest {
    private static final String ORIGIN = "https://example.test";
    private static final URI PUBLIC_URL = URI.create(ORIGIN + "/mapa/editor/");
    private static final String MARKER = """
            {"world":"the_nether","x":74,"y":129,"z":69,"label":"Granja","icon":"POINT"}
            """;

    @Test void oneTimeCodeAuthenticatesTheAccountAndProtectsMarkerWrites() throws Exception {
        UUID player = UUID.randomUUID();
        var seenPlayer = new AtomicReference<UUID>();
        var seenMarker = new AtomicReference<WebMapEditor.Marker>();
        try (var editor = new WebMapEditor(PUBLIC_URL, 0, (account, marker) -> {
            seenPlayer.set(account);
            seenMarker.set(marker);
        }); var http = HttpClient.newHttpClient()) {
            assertEquals(401, post(editor, http, "marker", MARKER, ORIGIN, "").statusCode());
            String code = editor.issue(player);
            String credentials = "{\"code\":\"" + code + "\"}";
            assertEquals(403, post(editor, http, "login", credentials, "https://another.test", "").statusCode());
            var login = post(editor, http, "login", credentials, ORIGIN, "");
            assertEquals(200, login.statusCode());
            assertEquals(401, post(editor, http, "login", credentials, ORIGIN, "").statusCode());
            String header = login.headers().firstValue("Set-Cookie").orElseThrow();
            assertTrue(header.contains("Path=/mapa/editor/"));
            assertTrue(header.contains("; Secure; HttpOnly; SameSite=Strict"));
            String cookie = header.split(";", 2)[0];

            assertEquals(400, post(editor, http, "marker", MARKER.replace("Granja", "<b>"), ORIGIN, cookie).statusCode());
            assertEquals(400, post(editor, http, "marker", MARKER.replace("the_nether", "unknown"), ORIGIN, cookie).statusCode());
            assertEquals(400, post(editor, http, "marker", MARKER.replace("74", "1e500"), ORIGIN, cookie).statusCode());
            assertNull(seenMarker.get());
            assertEquals(200, post(editor, http, "marker", MARKER, ORIGIN, cookie).statusCode());
            assertEquals(player, seenPlayer.get());
            assertEquals(new WebMapEditor.Marker("the_nether", 74, 129, 69, "Granja", GameActionRequest.Icon.POINT),
                    seenMarker.get());
            assertEquals(200, post(editor, http, "logout", "{}", ORIGIN, cookie).statusCode());
            assertEquals(401, post(editor, http, "marker", MARKER, ORIGIN, cookie).statusCode());
        }
    }

    @Test void issuingANewCodeInvalidatesThePreviousAndPreservesPermissionChecks() throws Exception {
        UUID player = UUID.randomUUID();
        try (var editor = new WebMapEditor(PUBLIC_URL, 0, (account, marker) -> { throw new SecurityException(); });
             var http = HttpClient.newHttpClient()) {
            String old = editor.issue(player);
            String next = editor.issue(player);
            assertEquals(401, post(editor, http, "login", "{\"code\":\"" + old + "\"}", ORIGIN, "").statusCode());
            var login = post(editor, http, "login", "{\"code\":\"" + next + "\"}", ORIGIN, "");
            assertEquals(200, login.statusCode());
            String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
            assertEquals(403, post(editor, http, "marker", MARKER, ORIGIN, cookie).statusCode());
            assertEquals(413, post(editor, http, "marker", "x".repeat(2049), ORIGIN, cookie).statusCode());
        }
    }

    private static HttpResponse<String> post(WebMapEditor editor, HttpClient client, String path,
                                             String body, String origin, String cookie) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + editor.port() + "/" + path))
                .header("Origin", origin).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (!cookie.isBlank()) request.header("Cookie", cookie);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
