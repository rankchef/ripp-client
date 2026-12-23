package mk.ripp.desktop;

import mk.ripp.file.DownloadFileName;
import mk.ripp.file.FileSplitter;
import mk.ripp.peer.Rtc;
import mk.ripp.rip.RipCreator;
import mk.ripp.store.SeedingRipStore;
import mk.ripp.tracker.TrackerClient;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class DesktopClient implements AutoCloseable {
    private final Rtc rtc;
    private final DownloadQueue queue;
    private final Map<URI, TrackerSession> trackers = new ConcurrentHashMap<>();
    private final Map<DownloadQueue.Key, Transfer> jobs = new LinkedHashMap<>();
    private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final java.util.concurrent.ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean closing;
    private Transfer active;

    DesktopClient() throws Exception {
        queue = new DownloadQueue();
        try {
            for (var job : queue.load()) jobs.put(job.key(), new Transfer(job));
            rtc = new Rtc();
        } catch (Exception | LinkageError e) {
            queue.close();
            throw e;
        }
        scheduler.scheduleWithFixedDelay(this::tick, 0, 3, TimeUnit.SECONDS);
    }

    private void tick() {
        if (closing) return;
        try {
            startNext();
            var addresses = new HashSet<>(SeedingRipStore.trackers());
            // Keep refreshing open trackers so removing the last rip sends an empty announce.
            addresses.addAll(trackers.keySet());
            addresses.forEach(this::refresh);
        } catch (RuntimeException e) {
            System.err.println("Could not refresh RIPP: " + e);
        }
    }

    private TrackerSession session(URI address) {
        URI tracker = SeedingRipStore.trackerUri(address);
        return trackers.computeIfAbsent(tracker, key -> new TrackerSession(key, rtc));
    }

    private void refresh(URI tracker) {
        if (closing) return;
        var session = session(tracker);
        if (session.refreshing.compareAndSet(false, true)) {
            workers.submit(() -> {
                try {
                    session.refresh();
                } catch (RuntimeException e) {
                    System.err.println("Could not refresh seeding on " + tracker + ": " + e);
                } finally {
                    session.refreshing.set(false);
                }
            });
        }
    }

    List<TrackerSession.SeedStatus> seeds() {
        return trackers.values().stream().flatMap(tracker -> tracker.statuses().stream())
                .sorted(Comparator.comparing((TrackerSession.SeedStatus row) -> row.tracker().toString())
                        .thenComparing(row -> row.rip().file().toString())).toList();
    }

    void removeSeed(URI tracker, UUID id) throws IOException {
        if (closing) throw new IOException("RIPP is closing.");
        session(tracker).removeSeed(id);
        refresh(tracker);
    }

    synchronized List<DownloadStatus> downloads() {
        return jobs.values().stream()
                .map(job -> new DownloadStatus(job.job.key(), job.job.destination(), job.status, job.paused, job.finished))
                .toList();
    }

    UUID publish(URI address, Path file, String title, int chunkSize) throws Exception {
        if (closing) throw new IOException("RIPP is closing.");
        URI tracker = SeedingRipStore.trackerUri(address);
        try (var client = new TrackerClient(tracker); var store = new SeedingRipStore(tracker)) {
            UUID id = new RipCreator(new FileSplitter(), client, store).create(file, chunkSize, title);
            refresh(tracker);
            return id;
        }
    }

    synchronized void enqueue(URI address, UUID id, Path destination) throws Exception {
        if (closing) throw new IOException("RIPP is closing.");
        var tracker = SeedingRipStore.trackerUri(address);
        var key = new DownloadQueue.Key(tracker, id);
        var existing = jobs.get(key);
        if (existing != null && !existing.finished) {
            throw new IOException("That rip is already in the download queue.");
        }
        if (!DownloadFileName.isValid(destination.getFileName().toString())) {
            throw new IOException("Enter a valid filename without a folder path.");
        }
        var target = destination.getParent().toRealPath().resolve(destination.getFileName());
        if (Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("A file already exists at " + target + ".");
        }
        if (!Files.isWritable(target.getParent())) throw new IOException("Choose a writable folder.");
        var job = new DownloadQueue.Job(key, tracker.toASCIIString(), target, false);
        queue.add(job);
        jobs.put(key, new Transfer(job));
        startNext();
    }

    synchronized void pause(DownloadQueue.Key key, boolean paused) throws SQLException {
        var job = jobs.get(key);
        if (job == null || job.finished || closing) return;
        queue.pause(key, paused);
        job.paused = paused;
        if (paused) job.stopRequested = true;
        job.status = paused ? (job == active ? "Pausing" : "Paused") : "Queued";
        job.retryAt = Instant.MIN;
        startNext();
    }

    synchronized void remove(DownloadQueue.Key key) throws SQLException, IOException {
        var job = jobs.get(key);
        if (job == null || closing) return;
        if (job == active) {
            throw new IOException("Pause the download and wait for it to stop before removing it.");
        }
        queue.remove(key);
        jobs.remove(key);
    }

    private synchronized void startNext() {
        if (closing || active != null) return;
        var now = Instant.now();
        for (var job : jobs.values()) {
            if (job.paused || job.finished || job.retryAt.isAfter(now)) continue;
            active = job;
            job.stopRequested = false;
            job.status = "Connecting";
            workers.submit(() -> transfer(job));
            return;
        }
    }

    private void transfer(Transfer job) {
        var key = job.job.key();
        try {
            var session = session(key.tracker());
            var metadata = session.client().metadata(key.id());
            var download = new DesktopDownload(key.id(), key.tracker(), job.job.storageKey(), metadata);
            var target = job.job.destination();
            download.transfer(target.getParent(), target.getFileName().toString(),
                    count -> progress(job, count, download.totalChunks()),
                    () -> closing || job.stopRequested, session);
            synchronized (this) {
                queue.remove(key);
                job.finished = true;
                job.status = "Complete";
            }
            refresh(key.tracker());
        } catch (CancellationException e) {
            synchronized (this) {
                job.status = job.paused ? "Paused" : "Queued";
            }
        } catch (Exception e) {
            synchronized (this) {
                if (job.paused) {
                    job.status = "Paused";
                } else {
                    job.status = "Will retry: " + DesktopWindow.message(e);
                    job.retryAt = Instant.now().plusSeconds(20);
                }
            }
        } finally {
            synchronized (this) {
                active = null;
                startNext();
            }
        }
    }

    private synchronized void progress(Transfer job, int count, int total) {
        if (job.stopRequested) return;
        var session = trackers.get(job.job.key().tracker());
        boolean sharing = session != null && session.sharing(job.job.key().id());
        job.status = count + " / " + total + " chunks" + (sharing ? " (sharing verified chunks)" : "");
    }

    @Override
    public void close() throws SQLException {
        synchronized (this) {
            closing = true;
        }
        scheduler.shutdown();
        scheduler.close();
        workers.close();
        for (var tracker : trackers.values()) tracker.close();
        rtc.close();
        queue.close();
    }

    record DownloadStatus(DownloadQueue.Key key, Path destination, String status, boolean paused, boolean finished) {}

    private static final class Transfer {
        private final DownloadQueue.Job job;
        private boolean paused;
        private volatile boolean stopRequested;
        private boolean finished;
        private Instant retryAt = Instant.MIN;
        private String status;

        private Transfer(DownloadQueue.Job job) {
            this.job = job;
            paused = job.paused();
            status = paused ? "Paused" : "Queued";
        }
    }
}
