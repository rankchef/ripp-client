package mk.ripp.peer.seeder;

import dev.onvoid.webrtc.RTCDataChannel;
import dev.onvoid.webrtc.RTCSdpType;
import mk.ripp.peer.PeerChannel;
import mk.ripp.peer.Rtc;
import mk.ripp.tracker.TrackerSocket;
import mk.ripp.tracker.model.IncomingOffer;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class PeerAcceptor implements AutoCloseable {
    private static final long CONNECT_TIMEOUT_SECONDS = 30;

    private final TrackerSocket tracker;
    private final Rtc rtc;
    private final Consumer<PeerChannel> uploads;
    private final Set<CompletableFuture<RTCDataChannel>> pending = ConcurrentHashMap.newKeySet();
    private boolean closed;

    public PeerAcceptor(TrackerSocket tracker, Rtc rtc, Consumer<PeerChannel> uploads) {
        this.tracker = tracker;
        this.rtc = rtc;
        this.uploads = uploads;
        tracker.onOffer(this::onOffer);
    }

    public synchronized void onOffer(IncomingOffer offer) {
        if (closed) return;
        CompletableFuture<RTCDataChannel> arrived = new CompletableFuture<>();
        Rtc.Connection connection = rtc.create(arrived::complete);
        pending.add(arrived);

        connection.applyRemote(RTCSdpType.OFFER, offer.sdp())
                .thenCompose(ignored -> connection.localSdp())
                .thenAcceptAsync(sdp -> {
                    if (!arrived.isCompletedExceptionally()) tracker.answer(offer.from(), sdp);
                })
                .exceptionally(error -> {
                    arrived.completeExceptionally(error);
                    return null;
                });

        arrived.orTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS).whenComplete((channel, error) -> {
            try {
                if (error != null) {
                    connection.close();
                    System.err.println("Could not connect to " + offer.from() + ": " + Rtc.failure(error));
                    return;
                }
                uploads.accept(new PeerChannel(offer.from(), offer.ripId(), channel, connection.pc()));
            } finally {
                pending.remove(arrived);
            }
        });
    }

    @Override
    public synchronized void close() {
        closed = true;
        pending.forEach(future -> future.cancel(false));
    }
}
