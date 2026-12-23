package mk.ripp.desktop;

import mk.ripp.file.FileSplitter;
import mk.ripp.peer.Rtc;
import mk.ripp.peer.downloader.PeerConnector;
import mk.ripp.peer.seeder.PeerAcceptor;
import mk.ripp.peer.seeder.PartialSource;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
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
    private Set<UUID> announced = Set.of();
    private volatile UUID self;
    private volatile PartialSource partial;
    private List<UUID> partialIds = List.of();
    private List<UUID> checked = List.of();
    private Instant refreshAt = Instant.MIN;
    private Instant retryAt = Instant.MIN;
    private String retryStatus = "Waiting for tracker";
    private long seedRevision;
    private boolean closed;
    private AnnounceMode announceMode = AnnounceMode.UNKNOWN;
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
        var incoming = new PeerAcceptor(next, rtc, peer -> {
            var active = partial;
            if (active != null && active.id().equals(peer.ripId())) {
                active.seeder().serve(peer);
                return;
            }
            synchronized (seeder) {
                if (serving.containsKey(peer.ripId())) {
                    seeder.serve(peer);
                    return;
                }
            }
            peer.close();
        });
        var outgoing = new PeerConnector(next, rtc);
        try {
            next.connect();
        } catch (Exception e) {
            next.close();
            incoming.close();
            outgoing.close();
            throw e;
        }
        self = null;
        socket = next;
        connector = outgoing;
        acceptor = incoming;
        refreshAt = Instant.MIN;
        announceMode = AnnounceMode.UNKNOWN;
        return connector;
    }

    UUID self() {
        return self;
    }

    boolean sharing(UUID id) {
        var active = partial;
        return active != null && active.id().equals(id);
    }

    synchronized void share(PartialSource source) {
        if (closed || partial != null || serving.containsKey(source.id())) return;
        seedRevision++;
        partial = source;
        partialIds = List.of(source.id());
        updateSharing();
    }

    void withdraw(PartialSource source) {
        try {
            synchronized (this) {
                if (partial != source) return;
                seedRevision++;
                partial = null;
                partialIds = List.of();
                updateSharing();
            }
        } finally {
            source.seeder().close();
        }
    }

    private void updateSharing() {
        refreshAt = Instant.MIN;
        retryAt = Instant.MIN;
        try {
            announce(new HashMap<>(serving), new HashMap<>());
        } catch (Exception e) {
            // The regular refresh will republish on a fresh socket.
            disconnect();
            System.err.println("Could not update partial peers: " + e.getMessage());
        }
    }

    List<SeedStatus> statuses() {
        return statuses;
    }

    void refresh() {
        List<StoredRip> saved;
        long revision;
        synchronized (this) {
            revision = seedRevision;
            try (var store = new SeedingRipStore(address)) {
                saved = store.rips();
            } catch (RuntimeException e) {
                statuses = statuses.stream()
                        .map(row -> new SeedStatus(address, row.rip(), "Could not read saved rips"))
                        .toList();
                System.err.println("Could not read seeds for " + address + ": " + e);
                return;
            }
        }
        Map<UUID, String> messages = new HashMap<>();
        Map<UUID, StoredRip> available = new HashMap<>();
        for (var rip : saved) {
            var id = rip.source().id();
            try {
                if (verify(rip)) {
                    available.put(id, rip);
                } else {
                    messages.put(id, "File changed or missing");
                }
            } catch (IOException | RuntimeException e) {
                messages.put(id, "File changed or unavailable");
            }
        }
        verified.keySet().retainAll(available.keySet());
        synchronized (this) {
            if (revision != seedRevision || closed) return;
            if (partial != null) available.remove(partial.id());
            Map<UUID, StoredRip> stillValid = new HashMap<>(serving);
            stillValid.keySet().retainAll(available.keySet());
            serving = Map.copyOf(stillValid);
            if (!Instant.now().isBefore(retryAt)) {
                try {
                    announce(available, messages);
                    retryAt = Instant.MIN;
                } catch (Exception e) {
                    String reason = e instanceof TimeoutException ? "tracker timed out" : DesktopWindow.message(e);
                    retryStatus = "Will retry: " + reason;
                    retryAt = Instant.now().plusSeconds(10);
                    System.err.println("Seeding on " + address + ": " + e);
                }
            }
            if (Instant.now().isBefore(retryAt)) {
                for (var id : available.keySet()) messages.putIfAbsent(id, retryStatus);
            }
            statuses = saved.stream().map(rip -> new SeedStatus(address, rip.source(),
                    messages.getOrDefault(rip.source().id(), "Seeding"))).toList();
        }
    }

    void removeSeed(UUID id) {
        synchronized (this) {
            try (var store = new SeedingRipStore(address)) {
                store.remove(id);
            }
            seedRevision++;
            var remaining = new HashMap<>(serving);
            remaining.remove(id);
            serving = Map.copyOf(remaining);
            statuses = statuses.stream().filter(row -> !row.rip().id().equals(id)).toList();
            retryAt = Instant.MIN;
        }
        seeder.stopRip(id);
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
        if (candidates.isEmpty() && partialIds.isEmpty()
                && (socket == null || announceMode == AnnounceMode.UNKNOWN)) return;
        connector();
        if (candidates.equals(checked) && Instant.now().isBefore(refreshAt)) {
            applyAnnounce(available, messages);
            return;
        }
        serving = Map.copyOf(available);
        try {
            UUID probe = !partialIds.isEmpty() ? partialIds.getFirst()
                    : candidates.isEmpty() ? null : candidates.getFirst();
            if (announceMode == AnnounceMode.SWARM || (probe != null && client.supportsSwarm(probe))) {
                var result = socket.swarm(candidates, partialIds);
                self = result.peerId();
                announced = result.accepted().stream().filter(id -> !partialIds.contains(id))
                        .collect(java.util.stream.Collectors.toUnmodifiableSet());
                announceMode = AnnounceMode.SWARM;
            } else if (announceMode == AnnounceMode.LEGACY) {
                announced = announceLegacy(candidates);
            } else {
                try {
                    var result = socket.announce(candidates);
                    announced = Set.copyOf(result.accepted());
                    announceMode = AnnounceMode.CONFIRMED;
                } catch (TimeoutException e) {
                    if (announceMode == AnnounceMode.CONFIRMED) throw e;
                    // Older trackers send no reply. Use a fresh socket so a late reply cannot
                    // be mistaken for the result of a later announce on this session.
                    disconnect();
                    connector();
                    serving = Map.copyOf(available);
                    announced = announceLegacy(candidates);
                    announceMode = AnnounceMode.LEGACY;
                }
            }
        } catch (Exception e) {
            disconnect();
            throw e;
        }
        checked = candidates;
        refreshAt = Instant.now().plus(Duration.ofMinutes(announced.size() == candidates.size() ? 30 : 1));
        applyAnnounce(available, messages);
    }

    private Set<UUID> announceLegacy(List<UUID> candidates) throws Exception {
        var known = new ArrayList<UUID>();
        for (var id : candidates) {
            if (client.hasRip(id)) known.add(id);
        }
        socket.announceWithoutResult(known);
        return Set.copyOf(known);
    }

    private void applyAnnounce(Map<UUID, StoredRip> available, Map<UUID, String> messages) {
        available.keySet().removeIf(id -> {
            if (!announced.contains(id)) {
                messages.put(id, "Rip missing from tracker");
                return true;
            }
            if (announceMode == AnnounceMode.LEGACY) messages.put(id, "Announced (unconfirmed)");
            return false;
        });
        serving = Map.copyOf(available);
    }

    private void disconnect() {
        serving = Map.of();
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
        if (partial != null) partial.seeder().close();
        seeder.close();
        client.close();
    }

    record SeedStatus(URI tracker, SeedingRipStore.SeededRip rip, String status) {}
    private enum AnnounceMode { UNKNOWN, CONFIRMED, LEGACY, SWARM }
    private record Verified(java.nio.file.Path file, long size, int chunkSize,
                            List<mk.ripp.file.model.FileChunkHash> hashes, FileTime modified, Object fileKey) {}
}
