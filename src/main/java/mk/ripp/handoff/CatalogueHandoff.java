package mk.ripp.handoff;

import com.fasterxml.jackson.databind.ObjectMapper;
import mk.ripp.config.DemoEnvironment;
import mk.ripp.file.model.FileMetadata;
import mk.ripp.tracker.TrackerClient;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class CatalogueHandoff {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    static Resolved resolve(DownloadLink link) throws Exception {
        URI catalogue = catalogueBase();
        URI detail = endpoint(catalogue, "api/catalogue/rips/" + link.trackerId() + "/" + link.ripId());
        HttpRequest request = HttpRequest.newBuilder(detail).timeout(TIMEOUT).GET().build();
        HttpResponse<byte[]> response;
        try (var http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build()) {
            var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
            try {
                response = pending.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            } catch (TimeoutException | InterruptedException e) {
                pending.cancel(true);
                throw e;
            }
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("Could not reach the RIPP catalogue. Try again.", e);
        }
        if (response.statusCode() == 404) {
            throw new IOException("This rip could not be found on the selected tracker.");
        }
        if (response.statusCode() != 200) {
            throw new IOException("The RIPP catalogue returned HTTP " + response.statusCode() + ". Try again.");
        }
        var rip = new ObjectMapper().readTree(response.body());
        if (!link.trackerId().equals(rip.path("trackerId").asText())
                || !link.ripId().toString().equals(rip.path("ripId").asText())) {
            throw new IOException("The catalogue returned a different tracker or rip.");
        }
        URI tracker = httpBase(rip.path("trackerBaseUrl").textValue(), "The catalogue has no valid address for this tracker.");
        try (var client = new TrackerClient(tracker)) {
            return new Resolved(tracker, client.metadata(link.ripId()));
        } catch (IOException e) {
            throw new IOException("Could not load file details from tracker " + link.trackerId() + ". Try again.", e);
        }
    }

    static Path stateRoot() {
        String appData = System.getenv("LOCALAPPDATA");
        return appData == null || appData.isBlank()
                ? Path.of(System.getProperty("user.home"), ".ripp")
                : Path.of(appData, "RIPP");
    }

    static URI catalogueBase() throws IOException {
        String configured = System.getProperty("ripp.catalogueBaseUrl", System.getenv("RIPP_CATALOGUE_BASE_URL"));
        if (configured == null) {
            try {
                Path code = Path.of(CatalogueHandoff.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                if (Files.isRegularFile(code)) {
                    Path installedConfig = code.resolveSibling("catalogue-url.txt");
                    if (Files.isRegularFile(installedConfig)) {
                        configured = Files.readString(installedConfig).strip();
                    }
                }
            } catch (URISyntaxException e) {
                throw new IOException("Could not locate the RIPP installation settings.", e);
            }
        }
        if (configured == null) {
            var env = DemoEnvironment.load();
            configured = env.getOrDefault("RIPP_CATALOGUE_BASE_URL", env.get("RIPP_CATALOGUE_URL"));
        }
        return httpBase(configured, "Configure the catalogue address during installation or set RIPP_CATALOGUE_BASE_URL.");
    }

    private static URI httpBase(String value, String error) throws IOException {
        try {
            URI uri = URI.create(value == null ? "" : value);
            if (("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getPort() != 0 && uri.getPort() <= 65535
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // Report the setting without displaying its value.
        }
        throw new IOException(error);
    }

    private static URI endpoint(URI base, String path) {
        String url = base.toASCIIString();
        return URI.create(url + (url.endsWith("/") ? "" : "/") + path);
    }

    record Resolved(URI tracker, FileMetadata metadata) {}
}
