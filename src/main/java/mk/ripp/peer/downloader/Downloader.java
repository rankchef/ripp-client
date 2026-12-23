package mk.ripp.peer.downloader;

import dev.onvoid.webrtc.RTCDataChannel;
import dev.onvoid.webrtc.RTCDataChannelBuffer;
import dev.onvoid.webrtc.RTCDataChannelObserver;
import dev.onvoid.webrtc.RTCDataChannelState;
import mk.ripp.peer.PeerChannel;
import mk.ripp.peer.RipDataCodec;
import mk.ripp.peer.model.RipDataRequest;
import mk.ripp.peer.model.RipDataResponse;
import mk.ripp.peer.model.RipDataStatus;
import mk.ripp.store.DownloadingRipStore;
import mk.ripp.tracker.TrackerClient;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

public final class Downloader {
    private static final long REQUEST_TIMEOUT_SECONDS = 30;

    private final TrackerClient tracker;
    private final PeerConnector peers;
    private final DownloadingRipStore downloads;
    private final RipDataWriter writer;

    public Downloader(TrackerClient tracker, PeerConnector peers, DownloadingRipStore downloads) {
        this.tracker = tracker;
        this.peers = peers;
        this.downloads = downloads;
        this.writer = new RipDataWriter(downloads);
    }

    public void transfer(DownloadingRipStore.Download download, IntConsumer progress,
                         BooleanSupplier cancelled, IntConsumer verified) throws Exception {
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
                PeerChannel peer = connect(seederId, ripId, cancelled);
                try {
                    advanced = pull(peer, ripId, progress, cancelled, verified);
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

    private boolean pull(PeerChannel peer, UUID ripId, IntConsumer progress, BooleanSupplier cancelled, IntConsumer verified) throws Exception {
        var download = fresh(ripId);
        int completed = download.completed().cardinality();
        boolean advanced = false;
        var scheduler = new ChunkScheduler(download.metadata().getTotalChunks(), download.completed(),
                java.util.concurrent.ThreadLocalRandom.current());
        var all = new java.util.BitSet();
        all.set(0, download.metadata().getTotalChunks());
        for (ChunkScheduler.Ticket ticket; (ticket = scheduler.reserve(all)) != null;) {
            int sequence = ticket.sequence();
            checkCancelled(cancelled);
            RipDataResponse response = request(peer, new RipDataRequest(ripId, sequence), cancelled);
            if (response.status() != RipDataStatus.OK || !response.ripId().equals(ripId) || response.sequence() != sequence) {
                return advanced;
            }
            if (!writer.write(response)) {
                return advanced;
            }
            scheduler.finish(ticket, true);
            verified.accept(sequence);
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

    private PeerChannel connect(UUID seederId, UUID ripId, BooleanSupplier cancelled) throws Exception {
        var connection = peers.connect(seederId, ripId);
        try {
            return await(connection, cancelled);
        } catch (CancellationException | InterruptedException e) {
            if (!connection.cancel(false)) connection.thenAccept(PeerChannel::close);
            throw e;
        }
    }

    private static <T> T await(CompletableFuture<T> future, BooleanSupplier cancelled) throws Exception {
        while (true) {
            checkCancelled(cancelled);
            try {
                return future.get(250, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ignored) {
                // Check for pause or shutdown while the connection or response is pending.
            }
        }
    }

    private RipDataResponse request(PeerChannel peer, RipDataRequest request, BooleanSupplier cancelled) throws Exception {
        CompletableFuture<RipDataResponse> reply = new CompletableFuture<>();
        RipDataCodec.Assembler frames = new RipDataCodec.Assembler(fresh(request.ripId()).metadata().getChunkSize());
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
            return await(reply.orTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS), cancelled);
        } finally {
            reply.cancel(false);
            channel.unregisterObserver();
        }
    }

    private DownloadingRipStore.Download fresh(UUID ripId) {
        return downloads.find(ripId).orElseThrow(() -> new IllegalStateException("No download " + ripId));
    }
}
