package mk.ripp.peer.downloader;

import dev.onvoid.webrtc.RTCDataChannel;
import dev.onvoid.webrtc.RTCDataChannelBuffer;
import dev.onvoid.webrtc.RTCDataChannelInit;
import dev.onvoid.webrtc.RTCDataChannelObserver;
import dev.onvoid.webrtc.RTCDataChannelState;
import dev.onvoid.webrtc.RTCSdpType;
import mk.ripp.peer.PeerChannel;
import mk.ripp.peer.Rtc;
import mk.ripp.tracker.TrackerSocket;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import mk.ripp.tracker.model.IncomingAnswer;

public final class PeerConnector implements AutoCloseable {
    private static final long CONNECT_TIMEOUT_SECONDS = 30;

    private final TrackerSocket tracker;
    private final Rtc rtc;
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    private boolean closed;

    public PeerConnector(TrackerSocket tracker, Rtc rtc) {
        this.tracker = tracker;
        this.rtc = rtc;
        tracker.onAnswer(this::onAnswer);
    }

    public synchronized CompletableFuture<PeerChannel> connect(UUID seederId, UUID ripId) {
        return connect(seederId, ripId, false);
    }

    public synchronized CompletableFuture<PeerChannel> connect(UUID seederId, UUID ripId, boolean swarm) {
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Tracker session closed"));
        Rtc.Connection connection = rtc.create(ignored -> {});
        var options = new RTCDataChannelInit();
        if (swarm) options.protocol = mk.ripp.peer.SwarmCodec.PROTOCOL;
        RTCDataChannel channel = connection.pc().createDataChannel(ripId.toString(), options);
        Pending request = new Pending(connection, new CompletableFuture<>());
        if (pending.putIfAbsent(seederId, request) != null) {
            channel.dispose();
            connection.close();
            return CompletableFuture.failedFuture(new IllegalStateException("Already connecting to " + seederId));
        }
        CompletableFuture<PeerChannel> result = request.result();

        channel.registerObserver(new RTCDataChannelObserver() {
            @Override
            public void onBufferedAmountChange(long sentDataSize) {
            }

            @Override
            public void onStateChange() {
                if (channel.getState() == RTCDataChannelState.OPEN) {
                    result.complete(new PeerChannel(seederId, ripId, channel, connection.pc()));
                }
            }

            @Override
            public void onMessage(RTCDataChannelBuffer buffer) {
            }
        });

        connection.localSdp()
                .thenAcceptAsync(sdp -> {
                    if (!result.isDone()) tracker.offer(seederId, ripId, sdp);
                })
                .exceptionally(error -> {
                    result.completeExceptionally(error);
                    return null;
                });

        result.orTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS).whenComplete((open, error) -> {
            pending.remove(seederId, request);
            if (error != null) {
                System.err.println("Could not connect to " + seederId + ": " + Rtc.failure(error));
                channel.close();
                channel.dispose();
                connection.close();
            }
        });
        return result;
    }

    public void onAnswer(IncomingAnswer answer) {
        Pending request = pending.get(answer.from());
        if (request == null) {
            System.err.println("No offer waiting for " + answer.from());
            return;
        }
        request.connection().applyRemote(RTCSdpType.ANSWER, answer.sdp())
                .exceptionally(error -> {
                    request.result().completeExceptionally(error);
                    return null;
                });
    }

    @Override
    public synchronized void close() {
        closed = true;
        pending.values().forEach(request ->
                request.result().completeExceptionally(new IllegalStateException("Tracker session closed")));
    }

    private record Pending(Rtc.Connection connection, CompletableFuture<PeerChannel> result) {}
}
