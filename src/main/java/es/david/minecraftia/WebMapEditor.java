package es.david.minecraftia;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class WebMapEditor implements AutoCloseable {
    private static final String COOKIE = "__Secure-minecraftia-map";
    private static final Duration CODE_LIFETIME = Duration.ofMinutes(5);
    private static final Duration SESSION_LIFETIME = Duration.ofHours(8);
    private static final int BODY_LIMIT = 2048;
    private static final int ACCOUNT_LIMIT = 128;
    private static final Gson JSON = new Gson();
    private final String origin;
    private final String path;
    private final MarkerHandler place;
    private final HttpServer server;
    private final ThreadPoolExecutor workers;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Ticket> codes = new HashMap<>();
    private final Map<String, Ticket> sessions = new HashMap<>();

    record Marker(String world, double x, double y, double z, String label, GameActionRequest.Icon icon) {}
    interface MarkerHandler { void place(UUID player, Marker marker) throws IOException; }
    private record Ticket(UUID player, Instant expires) {}

    WebMapEditor(URI publicUrl, int port, MarkerHandler place) throws IOException {
        String publicPath = publicUrl.getRawPath();
        if (!"https".equals(publicUrl.getScheme()) || publicUrl.getHost() == null || publicUrl.getUserInfo() != null
                || publicUrl.getRawQuery() != null || publicUrl.getRawFragment() != null || publicPath == null
                || !publicPath.matches("/(?:[A-Za-z0-9_-]+/)+")) {
            throw new IllegalArgumentException("Usa una URL HTTPS terminada en / para el editor.");
        }
        origin = "https://" + publicUrl.getRawAuthority();
        path = publicPath;
        this.place = place;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 16);
        workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16),
                Thread.ofPlatform().name("MinecraftIA-web-", 0).daemon(true).factory());
        server.createContext("/", this::handle);
        server.setExecutor(workers);
        server.start();
    }

    int port() { return server.getAddress().getPort(); }

    synchronized String issue(UUID account) {
        prune(codes);
        codes.values().removeIf(existing -> existing.player().equals(account));
        if (codes.size() >= ACCOUNT_LIMIT) throw new IllegalStateException("Hay demasiados códigos pendientes. Inténtalo más tarde.");
        String code = token(18);
        codes.put(code, new Ticket(account, Instant.now().plus(CODE_LIFETIME)));
        return code;
    }

    private synchronized String exchangeCode(String code) {
        prune(codes);
        prune(sessions);
        Ticket ticket = codes.remove(code);
        if (ticket == null) return null;
        sessions.values().removeIf(existing -> existing.player().equals(ticket.player()));
        if (sessions.size() >= ACCOUNT_LIMIT) throw new IllegalStateException("Hay demasiadas sesiones activas.");
        String key = token(32);
        sessions.put(key, new Ticket(ticket.player(), Instant.now().plus(SESSION_LIFETIME)));
        return key;
    }

    private synchronized UUID account(String key) {
        prune(sessions);
        Ticket ticket = sessions.get(key);
        return ticket == null ? null : ticket.player();
    }

    private synchronized void logout(String key) { sessions.remove(key); }

    private static void prune(Map<String, Ticket> tickets) {
        Instant now = Instant.now();
        tickets.values().removeIf(ticket -> !now.isBefore(ticket.expires()));
    }

    private String token(int size) {
        byte[] token = new byte[size];
        random.nextBytes(token);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(token);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            String route = exchange.getRequestURI().getRawPath();
            String method = exchange.getRequestMethod();
            if (method.equals("GET")) {
                switch (route) {
                    case "/editor.js" -> asset(exchange, "editor.js", "text/javascript; charset=utf-8");
                    case "/editor.css" -> asset(exchange, "editor.css", "text/css; charset=utf-8");
                    case "/session" -> respond(exchange, 200, Map.of("signedIn", account(sessionKey(exchange)) != null));
                    default -> error(exchange, 404, "Ruta desconocida.");
                }
                return;
            }
            if (!method.equals("POST")) {
                error(exchange, 405, "Método no admitido.");
                return;
            }
            if (!origin.equals(exchange.getRequestHeaders().getFirst("Origin"))) {
                error(exchange, 403, "Abre el editor desde el mapa del servidor.");
                return;
            }
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType == null || !contentType.split(";", 2)[0].strip().equalsIgnoreCase("application/json")) {
                error(exchange, 415, "Se esperaba JSON.");
                return;
            }
            try {
                byte[] body = exchange.getRequestBody().readNBytes(BODY_LIMIT + 1);
                if (body.length > BODY_LIMIT) {
                    error(exchange, 413, "La solicitud es demasiado grande.");
                    return;
                }
                var decoded = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
                if (!decoded.isJsonObject()) throw new IllegalArgumentException();
                JsonObject payload = decoded.getAsJsonObject();
                switch (route) {
                    case "/login" -> login(exchange, string(payload, "code").strip());
                    case "/logout" -> {
                        logout(sessionKey(exchange));
                        cookie(exchange, "", 0);
                        respond(exchange, 200, Map.of("signedIn", false));
                    }
                    case "/marker" -> mark(exchange, payload);
                    default -> error(exchange, 404, "Ruta desconocida.");
                }
            } catch (SecurityException failure) {
                error(exchange, 403, "Tu cuenta no tiene permiso para crear marcadores.");
            } catch (IllegalArgumentException | JsonParseException failure) {
                error(exchange, 400, "Revisa los datos del marcador o el código.");
            } catch (IllegalStateException failure) {
                error(exchange, 409, "La operación no está disponible ahora mismo. Inténtalo en unos segundos.");
            } catch (IOException failure) {
                error(exchange, 503, "No se pudo guardar el marcador. Inténtalo en unos segundos.");
            }
        }
    }

    private void login(HttpExchange exchange, String code) throws IOException {
        String key = code.matches("[A-Za-z0-9_-]{24}") ? exchangeCode(code) : null;
        if (key == null) {
            error(exchange, 401, "El código es incorrecto, ha caducado o ya se utilizó.");
            return;
        }
        cookie(exchange, key, SESSION_LIFETIME.toSeconds());
        respond(exchange, 200, Map.of("signedIn", true));
    }

    private void mark(HttpExchange exchange, JsonObject data) throws IOException {
        UUID owner = account(sessionKey(exchange));
        if (owner == null) {
            error(exchange, 401, "Abre una sesión con /ia mapa.");
            return;
        }
        String world = string(data, "world");
        String label = string(data, "label").strip();
        if (!GameActionRequest.validLabel(label) || !world.matches("overworld|the_nether|the_end"))
            throw new IllegalArgumentException();
        double x = number(data, "x");
        double y = number(data, "y");
        double z = number(data, "z");
        if (Math.abs(x) >= 30_000_000 || Math.abs(z) >= 30_000_000 || Math.abs(y) > 4096)
            throw new IllegalArgumentException();
        GameActionRequest.Icon icon = GameActionRequest.Icon.valueOf(string(data, "icon"));
        place.place(owner, new Marker(world, x, y, z, label, icon));
        respond(exchange, 200, Map.of("message", "Marcador guardado en Dynmap y BlueMap."));
    }

    private static String string(JsonObject data, String key) {
        var value = data.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException();
        return value.getAsString();
    }

    private static double number(JsonObject data, String key) {
        var value = data.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException();
        double result = value.getAsDouble();
        if (!Double.isFinite(result)) throw new IllegalArgumentException();
        return result;
    }

    private void cookie(HttpExchange exchange, String token, long maxAge) {
        exchange.getResponseHeaders().set("Set-Cookie", COOKIE + "=" + token + "; Path=" + path
                + "; Max-Age=" + maxAge + "; Secure; HttpOnly; SameSite=Strict");
    }

    private static String sessionKey(HttpExchange exchange) {
        for (String header : exchange.getRequestHeaders().getOrDefault("Cookie", java.util.List.of())) {
            for (String entry : header.split(";")) {
                String value = entry.strip();
                if (value.startsWith(COOKIE + "=")) {
                    String key = value.substring(COOKIE.length() + 1);
                    if (key.matches("[A-Za-z0-9_-]{43}")) return key;
                }
            }
        }
        return "";
    }

    private static void asset(HttpExchange exchange, String name, String contentType) throws IOException {
        try (var input = WebMapEditor.class.getResourceAsStream("/web-markers/" + name)) {
            if (input == null) { error(exchange, 404, "Archivo no disponible."); return; }
            write(exchange, 200, contentType, input.readAllBytes());
        }
    }

    private static void error(HttpExchange exchange, int status, String message) throws IOException {
        respond(exchange, status, Map.of("message", message));
    }

    private static void respond(HttpExchange exchange, int status, Map<String, ?> content) throws IOException {
        write(exchange, status, "application/json; charset=utf-8", JSON.toJson(content).getBytes(StandardCharsets.UTF_8));
    }

    private static void write(HttpExchange exchange, int status, String type, byte[] content) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, content.length);
        exchange.getResponseBody().write(content);
    }

    @Override public void close() {
        server.stop(0);
        workers.shutdownNow();
    }
}
