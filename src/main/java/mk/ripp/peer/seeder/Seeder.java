package mk.ripp.peer.seeder;

import dev.onvoid.webrtc.RTCDataChannel;
import dev.onvoid.webrtc.RTCDataChannelBuffer;
import dev.onvoid.webrtc.RTCDataChannelObserver;
import dev.onvoid.webrtc.RTCDataChannelState;
import mk.ripp.peer.PeerChannel;
import mk.ripp.peer.RipDataCodec;
import mk.ripp.peer.model.RipDataRequest;
import mk.ripp.peer.model.RipDataResponse;
import mk.ripp.peer.model.RipDataStatus;

import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntConsumer;

public final class Seeder implements AutoCloseable {
    private final RipDataSource data;
    private final Set<PeerChannel> peers = new HashSet<>();
    private final IntConsumer count;
    private boolean closed;

    public Seeder(RipDataSource data) {
        this(data, ignored -> {});
    }

    public Seeder(RipDataSource data, IntConsumer count) {
        this.data = data;
        this.count = count;
    }

    public synchronized void serve(PeerChannel peer) {
        if (closed) {
            peer.close();
            return;
        }
        peers.add(peer);
        count.accept(peers.size());
        RTCDataChannel channel = peer.channel();
        var remote = peer.connection().getRemoteDescription();
        int messageLimit = RipDataCodec.maxSendMessageBytes(remote == null ? null : remote.sdp);
        channel.registerObserver(new RTCDataChannelObserver() {
            @Override
            public void onBufferedAmountChange(long previousAmount) {
            }

            @Override
            public void onStateChange() {
                if (channel.getState() == RTCDataChannelState.CLOSED) {
                    disconnect(peer);
                }
            }

            @Override
            public void onMessage(RTCDataChannelBuffer buffer) {
                try {
                    RipDataRequest request = RipDataCodec.decodeRequest(buffer.data);
                    RipDataResponse response = request.ripId().equals(peer.ripId())
                            ? data.read(request.ripId(), request.sequence())
                            : new RipDataResponse(request.ripId(), request.sequence(), RipDataStatus.NOT_FOUND, null);
                    for (ByteBuffer frame : RipDataCodec.encodeResponse(response, messageLimit)) {
                        channel.send(new RTCDataChannelBuffer(frame, true));
                        if (Boolean.getBoolean("ripp.transferTrace")) {
                            System.out.println("SENT " + peer.peerId() + " " + request.sequence() + " "
                                    + (frame.limit() - mk.ripp.config.TransferLimits.RESPONSE_HEADER_BYTES));
                        }
                    }
                } catch (Exception e) {
                    System.err.println("Seeder: could not serve " + peer.peerId() + ": " + e.getMessage());
                }
            }
        });
    }

    private void disconnect(PeerChannel peer) {
        synchronized (this) {
            if (!peers.remove(peer)) return;
            count.accept(peers.size());
        }
        peer.close();
    }

    public void stopRip(UUID ripId) {
        Set<PeerChannel> stopped = new HashSet<>();
        synchronized (this) {
            peers.removeIf(peer -> {
                if (!ripId.equals(peer.ripId())) return false;
                stopped.add(peer);
                return true;
            });
            if (!stopped.isEmpty()) count.accept(peers.size());
        }
        for (var peer : stopped) {
            try {
                peer.close();
            } catch (RuntimeException e) {
                System.err.println("Could not close upload for " + ripId + ": " + e.getMessage());
            }
        }
    }

    @Override
    public void close() {
        Set<PeerChannel> active;
        synchronized (this) {
            closed = true;
            active = Set.copyOf(peers);
            peers.clear();
        }
        active.forEach(PeerChannel::close);
    }
}
