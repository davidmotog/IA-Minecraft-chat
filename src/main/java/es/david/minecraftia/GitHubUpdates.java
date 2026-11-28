package es.david.minecraftia;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

final class GitHubUpdates implements AutoCloseable {
    private static final String REPOSITORY = "davidmotog/IA-Minecraft-chat";
    private static final String RELEASES_PATH = "/" + REPOSITORY + "/releases";
    private static final URI LATEST = URI.create("https://github.com" + RELEASES_PATH + "/latest");
    private static final Pattern VERSION = Pattern.compile("[vV]?[0-9]{1,9}(?:\\.[0-9]{1,9}){1,7}");
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final URI endpoint;

    record Release(String tag) {
        String url() { return "https://github.com/" + REPOSITORY + "/releases/tag/" + tag; }
    }

    GitHubUpdates() { this(LATEST); }
    GitHubUpdates(URI endpoint) { this.endpoint = endpoint; }

    CompletableFuture<Optional<Release>> check(String installed) {
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(8))
                .header("User-Agent", "MinecraftIA-update-checker")
                .GET().build();
        return client.sendAsync(request, HttpResponse.BodyHandlers.discarding()).thenApply(response -> {
            if (response.statusCode() == 404) return Optional.empty();
            // GitHub's public latest-release permalink redirects to the stable tag.
            if (response.statusCode() != 302 && response.statusCode() != 301
                    && response.statusCode() != 303 && response.statusCode() != 307 && response.statusCode() != 308)
                throw new IllegalStateException("GitHub HTTP " + response.statusCode());
            String location = response.headers().firstValue("Location").orElseThrow();
            return newerRelease(location, installed);
        });
    }

    static Optional<Release> newerRelease(String location, String installed) {
        URI target = LATEST.resolve(location);
        if (!"https".equalsIgnoreCase(target.getScheme()) || !"github.com".equalsIgnoreCase(target.getHost())
                || target.getUserInfo() != null || (target.getPort() != -1 && target.getPort() != 443)
                || target.getRawQuery() != null || target.getRawFragment() != null)
            throw new IllegalArgumentException("Destino de actualización no válido.");
        String path = target.getRawPath();
        if (RELEASES_PATH.equals(path)) return Optional.empty();
        String prefix = RELEASES_PATH + "/tag/";
        if (!path.startsWith(prefix)) throw new IllegalArgumentException("La versión pertenece a otro repositorio.");
        String tag = path.substring(prefix.length());
        return compare(tag, installed) > 0 ? Optional.of(new Release(tag)) : Optional.empty();
    }

    static int compare(String left, String right) {
        String[] first = parts(left);
        String[] second = parts(right);
        for (int i = 0; i < Math.max(first.length, second.length); i++) {
            int a = i < first.length ? Integer.parseInt(first[i]) : 0;
            int b = i < second.length ? Integer.parseInt(second[i]) : 0;
            if (a != b) return Integer.compare(a, b);
        }
        return 0;
    }

    private static String[] parts(String version) {
        if (!VERSION.matcher(version).matches()) throw new IllegalArgumentException("Formato de versión no compatible.");
        return (version.toLowerCase(Locale.ROOT).startsWith("v") ? version.substring(1) : version).split("\\.");
    }

    @Override public void close() { client.shutdownNow(); }
}
