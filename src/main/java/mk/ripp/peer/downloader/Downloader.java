package mk.ripp.peer.downloader;

import dev.onvoid.webrtc.RTCDataChannel;
import dev.onvoid.webrtc.RTCDataChannelBuffer;
import dev.onvoid.webrtc.RTCDataChannelObserver;
import dev.onvoid.webrtc.RTCDataChannelState;
import mk.ripp.file.DownloadFileName;
import mk.ripp.file.model.FileMetadata;
import mk.ripp.peer.PeerChannel;
import mk.ripp.peer.RipDataCodec;
import mk.ripp.peer.Rtc;
import mk.ripp.peer.model.RipDataRequest;
import mk.ripp.peer.model.RipDataResponse;
import mk.ripp.peer.model.RipDataStatus;
import mk.ripp.store.DownloadingRipStore;
import mk.ripp.store.SeedingRipStore;
import mk.ripp.tracker.TrackerClient;
import mk.ripp.tracker.TrackerSocket;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

public final class Downloader {
    private static final long REQUEST_TIMEOUT_SECONDS = 30;

    private final TrackerClient tracker;
    private final PeerConnector peers;
    private final DownloadingRipStore downloads;
    private final SeedingRipStore seeding;
    private final RipDataWriter writer;

    public Downloader(
            TrackerClient tracker,
            TrackerSocket socket,
            Rtc rtc,
            DownloadingRipStore downloads,
            SeedingRipStore seeding
    ) {
        this.tracker = tracker;
        this.peers = new PeerConnector(socket, rtc);
        this.downloads = downloads;
        this.seeding = seeding;
        this.writer = new RipDataWriter(downloads);
    }

    public DownloadingRipStore.Download download(UUID ripId, Path directory) throws Exception {
        FileMetadata metadata = tracker.metadata(ripId);
        return download(ripId, directory, metadata.getFileName(), metadata);
    }

    public DownloadingRipStore.Download download(UUID ripId, Path directory, String fileName, FileMetadata metadata)
            throws Exception {
        var download = downloads.find(ripId).orElse(null);
        if (download == null) {
            if (!DownloadFileName.isValid(fileName)) {
                throw new IOException("Enter a valid filename without a folder path.");
            }
            Files.createDirectories(directory);
            Path file = Files.createFile(directory.resolve(fileName));
            try {
                download = downloads.restart(ripId, file, metadata);
            } catch (RuntimeException e) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException cleanupFailure) {
                    e.addSuppressed(cleanupFailure);
                }
                throw e;
            }
        }
        transfer(download, ignored -> {}, () -> false);
        var completed = fresh(ripId);
        seeding.save(ripId, completed.file(), completed.metadata());
        downloads.remove(ripId);
        return completed;
    }

    public void transfer(DownloadingRipStore.Download download, IntConsumer progress,
                         BooleanSupplier cancelled) throws Exception {
        UUID ripId = download.id();
        checkCancelled(cancelled);
        progress.accept(download.completed().cardinality());
        if (download.done()) {
            return;
        }

        List<UUID> seeders = tracker.seeders(ripId);
        checkCancelled(cancelled);
        if (seeders.isEmpty()) {
            throw new IllegalStateException("No seeders for rip " + ripId);
        }

        int index = 0;
        int failures = 0;
        while (!fresh(ripId).done()) {
            checkCancelled(cancelled);
            UUID seederId = seeders.get(index % seeders.size());
            boolean advanced;
            try {
                PeerChannel peer = peers.connect(seederId, ripId).join();
                try {
                    advanced = pull(peer, ripId, progress, cancelled);
                } finally {
                    peer.close();
                }
            } catch (CancellationException | InterruptedException e) {
                throw e;
            } catch (Exception e) {
                checkCancelled(cancelled);
                index++;
                failures++;
                if (failures >= seeders.size()) {
                    throw new IllegalStateException("All seeders failed for rip " + ripId, e);
                }
                continue;
            }
            failures = advanced ? 0 : failures + 1;
            if (failures >= seeders.size()) {
                throw new IllegalStateException("All seeders failed for rip " + ripId);
            }
            index++;
        }
    }

    private boolean pull(PeerChannel peer, UUID ripId, IntConsumer progress, BooleanSupplier cancelled) throws Exception {
        var download = fresh(ripId);
        int completed = download.completed().cardinality();
        boolean advanced = false;
        for (int sequence : download.missing()) {
            checkCancelled(cancelled);
            RipDataResponse response = request(peer, new RipDataRequest(ripId, sequence));
            if (response.status() != RipDataStatus.OK || !response.ripId().equals(ripId) || response.sequence() != sequence) {
                return advanced;
            }
            if (!writer.write(response)) {
                return advanced;
            }
            advanced = true;
            progress.accept(++completed);
        }
        return true;
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new CancellationException("Download interrupted.");
        }
    }

    private RipDataResponse request(PeerChannel peer, RipDataRequest request) throws Exception {
        CompletableFuture<RipDataResponse> reply = new CompletableFuture<>();
        RipDataCodec.Assembler frames = new RipDataCodec.Assembler();
        RTCDataChannel channel = peer.channel();
        channel.registerObserver(new RTCDataChannelObserver() {
            @Override
            public void onBufferedAmountChange(long previousAmount) {
            }

            @Override
            public void onStateChange() {
                if (!reply.isDone() && channel.getState() == RTCDataChannelState.CLOSED) {
                    reply.completeExceptionally(new IllegalStateException("Channel closed"));
                }
            }

            @Override
            public void onMessage(RTCDataChannelBuffer buffer) {
                try {
                    RipDataResponse response = frames.add(buffer.data);
                    if (response != null) {
                        reply.complete(response);
                    }
                } catch (RuntimeException e) {
                    reply.completeExceptionally(e);
                }
            }
        });
        try {
            channel.send(new RTCDataChannelBuffer(RipDataCodec.encodeRequest(request), true));
            return reply.orTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS).join();
        } finally {
            channel.unregisterObserver();
        }
    }

    private DownloadingRipStore.Download fresh(UUID ripId) {
        return downloads.find(ripId).orElseThrow(() -> new IllegalStateException("No download " + ripId));
    }
}
