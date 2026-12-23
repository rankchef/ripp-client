package mk.ripp.peer.downloader;

import mk.ripp.store.DownloadingRipStore;
import mk.ripp.tracker.TrackerClient;
import mk.ripp.tracker.TrackerClient.Peer;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;
import java.util.function.*;

/** Single coordinator for all sources of one rip. Network callbacks never write the file. */
public final class Downloader {
    private static final int MAX_PEERS = 4;
    private static final int BYTE_BUDGET = 8 * 1024 * 1024;
    private static final boolean TRACE = Boolean.getBoolean("ripp.transferTrace");
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    @FunctionalInterface
    public interface Connections {
        PeerConnector current() throws Exception;
    }

    private final TrackerClient tracker;
    private final Connections connections;
    private final Supplier<UUID> self;
    private final RipDataWriter writer;

    public Downloader(TrackerClient tracker, Connections connections, Supplier<UUID> self, DownloadingRipStore downloads) {
        this.tracker = tracker;
        this.connections = connections;
        this.self = self;
        this.writer = new RipDataWriter(downloads);
    }

    public void transfer(DownloadingRipStore.Download download, IntConsumer progress,
                         BooleanSupplier cancelled, IntConsumer verified) throws Exception {
        int total = download.metadata().getTotalChunks();
        int completed = download.completed().cardinality();
        int size = download.metadata().getChunkSize();
        progress.accept(completed);
        if (completed == total) return;
        if (size > BYTE_BUDGET) throw new IOException("Chunk exceeds transfer memory limit");
        var scheduler = new ChunkScheduler(total, download.completed(), ThreadLocalRandom.current());
        long advanced = System.nanoTime();
        try (var pool = new Pool(download.id(), total, scheduler)) {
            while (completed < total) {
                checkCancelled(cancelled);
                pool.refresh();
                // Drain each peer once per turn so slow sources cannot block the others.
                for (var link : List.copyOf(pool.links)) {
                    DownloadLink.Reply reply;
                    try {
                        link.check();
                        reply = link.poll();
                    } catch (Exception e) {
                        pool.fail(link, e);
                        continue;
                    }
                    if (reply == null) continue;
                    checkCancelled(cancelled);
                    boolean ok = writer.write(reply.response());
                    scheduler.finish(reply.ticket(), ok);
                    if (!ok) {
                        if (TRACE) System.out.println("RETRY " + reply.ticket().sequence());
                        pool.fail(link, new IOException("Chunk failed verification"));
                        continue;
                    }
                    advanced = System.nanoTime();
                    verified.accept(reply.ticket().sequence());
                    if (TRACE) System.out.println("VERIFIED " + link.source.id() + " " + reply.ticket().sequence());
                    progress.accept(++completed);
                }
                if (completed == total) break;
                if (System.nanoTime() - advanced > 45 * SECOND) {
                    throw new IOException("No progress from peers for 45 seconds. Saved chunks will be reused.", pool.error);
                }
                for (var link : List.copyOf(pool.links)) {
                    while (link.hasCapacity() && scheduler.outstanding() < BYTE_BUDGET / size) {
                        var others = pool.links.stream().filter(p -> p != link && p.bits() != null)
                                .map(DownloadLink::bits).toList();
                        var ticket = scheduler.reserve(link.bits(), others);
                        if (ticket == null) break;
                        try {
                            link.request(ticket, size);
                            if (TRACE) System.out.println("OUTSTANDING " + scheduler.outstanding());
                        } catch (Exception e) {
                            scheduler.finish(ticket, false);
                            pool.fail(link, e);
                            break;
                        }
                    }
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
                if (Thread.interrupted()) throw new InterruptedException();
            }
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new CancellationException("Download interrupted.");
    }

    private final class Pool implements AutoCloseable {
        final UUID rip;
        final int total;
        final ChunkScheduler scheduler;
        final List<DownloadLink> links = new ArrayList<>();
        final Map<UUID, Long> cooldown = new HashMap<>();
        final ExecutorService discovery = Executors.newVirtualThreadPerTaskExecutor();
        Future<List<Peer>> lookup;
        long nextLookup = System.nanoTime();
        long interval = SECOND / 2;
        Exception error;

        Pool(UUID rip, int total, ChunkScheduler scheduler) {
            this.rip = rip;
            this.total = total;
            this.scheduler = scheduler;
        }

        void refresh() throws InterruptedException {
            long now = System.nanoTime();
            if (lookup == null && now - nextLookup >= 0) {
                Thread owner = Thread.currentThread();
                lookup = discovery.submit(() -> {
                    try {
                        return tracker.peers(rip);
                    } finally {
                        LockSupport.unpark(owner);
                    }
                });
            }
            if (lookup == null || !lookup.isDone()) return;
            try {
                var candidates = new ArrayList<>(lookup.get());
                cooldown.values().removeIf(until -> now - until >= 0);
                candidates.removeIf(p -> p.id().equals(self.get()) || cooldown.containsKey(p.id())
                        || (!p.complete() && p.version() != 2)
                        || links.stream().anyMatch(link -> link.source.id().equals(p.id())));
                Collections.shuffle(candidates);
                // Retain a complete source when possible, then fill the pool with partial sources first.
                candidates.sort(Comparator.comparing(Peer::complete));
                if (links.stream().noneMatch(link -> link.source.complete())) {
                    int first = 0;
                    while (first < candidates.size() && !candidates.get(first).complete()) first++;
                    if (first < candidates.size()) Collections.swap(candidates, 0, first);
                }
                for (var p : candidates) {
                    if (links.size() == MAX_PEERS) {
                        var replace = links.stream().filter(DownloadLink::idle)
                                .filter(l -> l.bits() != null && !scheduler.useful(l.bits())).findFirst();
                        if (replace.isEmpty()) break;
                        drop(replace.get());
                    }
                    var connection = connections.current().connect(p.id(), rip, p.version() == 2);
                    links.add(new DownloadLink(p, connection, total));
                }
                links.sort(Comparator.comparing(l -> l.source.complete()));
                interval = Math.min(interval * 2, 5 * SECOND);
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                error = e;
                interval = Math.min(interval * 2, 5 * SECOND);
            } finally {
                lookup = null;
                nextLookup = now + interval;
            }
        }

        void fail(DownloadLink link, Exception cause) {
            error = cause;
            if (TRACE) System.err.println("Peer failed " + link.source.id() + " " + cause);
            link.release(scheduler);
            drop(link);
            interval = SECOND / 2;
            nextLookup = System.nanoTime();
        }

        void drop(DownloadLink link) {
            links.remove(link);
            cooldown.put(link.source.id(), System.nanoTime() + 3 * SECOND);
            link.close();
        }

        @Override public void close() {
            if (lookup != null) lookup.cancel(true);
            discovery.shutdownNow();
            links.forEach(DownloadLink::close);
            discovery.close();
        }
    }
}
