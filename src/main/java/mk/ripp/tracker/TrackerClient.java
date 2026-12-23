package mk.ripp.tracker;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import mk.ripp.file.model.FileChunkHash;
import mk.ripp.file.model.FileMetadata;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class TrackerClient implements AutoCloseable {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).connectTimeout(TIMEOUT).build();
    private final ObjectMapper json = new ObjectMapper();
    private final URI baseUri;
    private final URI createUri;

    public TrackerClient(URI baseUri) {
        this.baseUri = baseUri;
        this.createUri = endpoint("rips/create");
    }

    public FileMetadata metadata(UUID id) throws IOException, InterruptedException {
        HttpResponse<byte[]> response = get("rips/" + id);
        if (response.statusCode() != 200) {
            throw new IOException("Rip metadata failed: " + response.statusCode() + " " + body(response));
        }
        CreatedRip rip = json.readValue(response.body(), CreatedRip.class);
        if (!id.equals(rip.id())) {
            throw new IOException("Tracker returned metadata for a different rip");
        }
        List<FileChunkHash> hashes = rip.chunkHashes().stream().map(FileChunkHash::new).toList();
        return new FileMetadata(rip.fileName(), rip.fileSize(), rip.chunkSize(), hashes);
    }

    public boolean hasRip(UUID id) throws IOException, InterruptedException {
        var response = get("rips/" + id + "/seeders");
        if (response.statusCode() == 404) {
            return false;
        }
        if (response.statusCode() != 200) {
            throw new IOException("Tracker rip lookup failed: HTTP " + response.statusCode());
        }
        return true;
    }

    public List<UUID> seeders(UUID id) throws IOException, InterruptedException {
        HttpResponse<byte[]> response = get("rips/" + id + "/seeders");
        if (response.statusCode() != 200) {
            throw new IOException("Seeders failed: " + response.statusCode() + " " + body(response));
        }
        return List.of(json.readValue(response.body(), UUID[].class));
    }

    public record Peer(UUID id, boolean complete, int version) {
        public Peer {
            if (id == null || version < 1) throw new IllegalArgumentException("Invalid peer");
        }
    }

    private volatile Boolean supportsSwarm;

    public boolean supportsSwarm(UUID ripId) throws IOException, InterruptedException {
        if (Boolean.getBoolean("ripp.disableSwarm")) return false;
        if (supportsSwarm == null) {
            try {
                peers(ripId);
            } catch (IOException e) {
                // An old local seed may have vanished from a reset tracker. Let the
                // normal announcement handle missing IDs without caching a downgrade.
                if (!hasRip(ripId)) return false;
                throw e;
            }
        }
        return Boolean.TRUE.equals(supportsSwarm);
    }

    public List<Peer> peers(UUID id) throws IOException, InterruptedException {
        if (!Boolean.getBoolean("ripp.disableSwarm") && !Boolean.FALSE.equals(supportsSwarm)) {
            var response = get("rips/" + id + "/peers");
            if (response.statusCode() == 200) {
                var peers = List.of(json.readValue(response.body(), Peer[].class));
                supportsSwarm = true;
                return peers;
            }
            if (response.statusCode() != 404 && response.statusCode() != 405) {
                throw new IOException("Peer discovery failed: HTTP " + response.statusCode());
            }
        }
        var complete = seeders(id);
        // A 404 for both endpoints means a missing rip, not a legacy tracker.
        supportsSwarm = false;
        return complete.stream().map(peer -> new Peer(peer, true, 1)).toList();
    }

    private HttpResponse<byte[]> get(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(endpoint(path)).timeout(TIMEOUT).GET().build();
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            return pending.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new IOException("Tracker request timed out", e);
        } catch (ExecutionException e) {
            throw new IOException("Tracker request failed", e.getCause());
        } catch (InterruptedException e) {
            pending.cancel(true);
            throw e;
        }
    }

    private URI endpoint(String path) {
        String base = baseUri.toASCIIString();
        return URI.create(base + (base.endsWith("/") ? "" : "/") + path);
    }

    @Override
    public void close() {
        http.close();
    }

    private static String body(HttpResponse<byte[]> response) {
        return new String(response.body(), StandardCharsets.UTF_8);
    }

    public UUID create(FileMetadata metadata, String ripName) throws IOException, InterruptedException {
        CreateRip body = new CreateRip(
                metadata.getFileName(),
                metadata.getFileSize(),
                metadata.getChunkSize(),
                metadata.getChunkHashes().stream().map(FileChunkHash::getBytes).toList(),
                ripName
        );
        HttpRequest request = HttpRequest.newBuilder(createUri)
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)))
                .build();
        HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 201 && response.statusCode() != 200) {
            String message = new String(response.body(), StandardCharsets.UTF_8);
            throw new IOException("Create rip failed: " + response.statusCode() + " " + message);
        }
        UUID id = json.readValue(response.body(), CreatedRip.class).id();
        if (id == null) throw new IOException("The tracker did not return a rip ID.");
        return id;
    }

    private record CreateRip(String fileName, long fileSize, int chunkSize, List<byte[]> chunkHashes,
                             @JsonInclude(JsonInclude.Include.NON_NULL) String ripName) {}

    private record CreatedRip(UUID id, String fileName, long fileSize, int chunkSize, List<byte[]> chunkHashes) {}
}
