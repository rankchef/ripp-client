package mk.ripp.desktop;

import mk.ripp.file.FileSplitter;
import mk.ripp.peer.Rtc;
import mk.ripp.peer.downloader.PeerConnector;
import mk.ripp.peer.seeder.PeerAcceptor;
import mk.ripp.peer.seeder.RipDataSource;
import mk.ripp.peer.seeder.Seeder;
import mk.ripp.store.SeedingRipStore;
import mk.ripp.store.SeedingRipStore.StoredRip;
import mk.ripp.tracker.TrackerClient;
import mk.ripp.tracker.TrackerSocket;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

final class TrackerSession implements AutoCloseable {
    private final URI address;
    private final Rtc rtc;
    private final TrackerClient client;
    private final Seeder seeder;
    private final Map<UUID, Verified> verified = new HashMap<>();
    final AtomicBoolean refreshing = new AtomicBoolean();
    private volatile Map<UUID, StoredRip> serving = Map.of();
    private TrackerSocket socket;
    private PeerConnector connector;
    private PeerAcceptor acceptor;
    private List<UUID> announced = List.of();
    private List<UUID> checked = List.of();
    private Instant refreshAt = Instant.MIN;
    private boolean closed;
    private volatile List<SeedStatus> statuses = List.of();

    TrackerSession(URI address, Rtc rtc) {
        this.address = address;
        this.rtc = rtc;
        client = new TrackerClient(address);
        seeder = new Seeder(new RipDataSource(id -> Optional.ofNullable(serving.get(id))));
    }

    TrackerClient client() {
        return client;
    }

    synchronized PeerConnector connector() throws Exception {
        if (closed) throw new IOException("Tracker session is closed.");
        if (socket != null && !socket.isDisconnected()) return connector;
        disconnect();
        var next = new TrackerSocket(address);
        var incoming = new PeerAcceptor(next, rtc, seeder::serve);
        var outgoing = new PeerConnector(next, rtc);
        try {
            next.connect();
        } catch (Exception e) {
            next.close();
            incoming.close();
            outgoing.close();
            throw e;
        }
        socket = next;
        connector = outgoing;
        acceptor = incoming;
        refreshAt = Instant.MIN;
        return connector;
    }

    List<SeedStatus> statuses() {
        return statuses;
    }

    void refresh() {
        List<StoredRip> saved;
        try (var store = new SeedingRipStore(address)) {
            saved = store.rips();
        }
        Map<UUID, String> messages = new HashMap<>();
        Map<UUID, StoredRip> available = new HashMap<>();
        try {
            for (var rip : saved) {
                var id = rip.source().id();
                try {
                    if (verify(rip)) {
                        available.put(id, rip);
                    } else {
                        messages.put(id, "File changed or missing");
                    }
                } catch (IOException e) {
                    messages.put(id, "File changed or missing");
                }
            }
            verified.keySet().retainAll(available.keySet());
            // Stop serving files that disappeared or changed before contacting the tracker.
            Map<UUID, StoredRip> stillValid = new HashMap<>(serving);
            stillValid.keySet().retainAll(available.keySet());
            serving = Map.copyOf(stillValid);
            announce(available, messages);
        } catch (Exception e) {
            available.keySet().forEach(id -> messages.putIfAbsent(id, "Waiting for tracker"));
            System.err.println("Seeding on " + address + ": " + e);
        } finally {
            statuses = saved.stream().map(rip -> new SeedStatus(address, rip.source(),
                    messages.getOrDefault(rip.source().id(), "Seeding"))).toList();
        }
    }

    private boolean verify(StoredRip rip) throws IOException {
        var path = rip.source().file();
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.size() != rip.metadata().getFileSize()) return false;
        var stamp = new Verified(path, attrs.size(), rip.source().chunkSize(), rip.metadata().getChunkHashes(),
                attrs.lastModifiedTime(), attrs.fileKey());
        if (stamp.equals(verified.get(rip.source().id()))) return true;
        var actual = new FileSplitter().createMetadata(path, rip.source().chunkSize());
        var after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (actual.getFileSize() != attrs.size() || !actual.getChunkHashes().equals(rip.metadata().getChunkHashes())
                || !after.isRegularFile() || after.size() != attrs.size()
                || !after.lastModifiedTime().equals(attrs.lastModifiedTime())
                || !java.util.Objects.equals(after.fileKey(), attrs.fileKey())) return false;
        verified.put(rip.source().id(), stamp);
        return true;
    }

    private synchronized void announce(Map<UUID, StoredRip> available, Map<UUID, String> messages) throws Exception {
        var candidates = available.keySet().stream().sorted().toList();
        if (candidates.isEmpty() && socket == null) return;
        connector();
        if (candidates.equals(checked) && Instant.now().isBefore(refreshAt)) {
            for (var id : candidates) {
                if (!announced.contains(id)) {
                    available.remove(id);
                    messages.put(id, "Rip missing from tracker");
                }
            }
            serving = Map.copyOf(available);
            return;
        }
        for (var id : candidates) {
            if (!client.hasRip(id)) {
                available.remove(id);
                messages.put(id, "Rip missing from tracker");
            }
        }
        var ids = available.keySet().stream().sorted().toList();
        var previous = serving;
        serving = Map.copyOf(available);
        try {
            socket.announce(ids);
        } catch (RuntimeException e) {
            serving = previous;
            disconnect();
            throw e;
        }
        announced = ids;
        checked = candidates;
        refreshAt = Instant.now().plus(Duration.ofMinutes(ids.size() == candidates.size() ? 30 : 1));
    }

    private void disconnect() {
        if (socket == null) return;
        socket.close();
        acceptor.close();
        connector.close();
        socket = null;
    }

    @Override
    public synchronized void close() {
        closed = true;
        disconnect();
        seeder.close();
        client.close();
    }

    record SeedStatus(URI tracker, SeedingRipStore.SeededRip rip, String status) {}
    private record Verified(java.nio.file.Path file, long size, int chunkSize,
                            List<mk.ripp.file.model.FileChunkHash> hashes, FileTime modified, Object fileKey) {}
}
