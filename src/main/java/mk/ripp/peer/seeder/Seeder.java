package mk.ripp.peer.seeder;

import dev.onvoid.webrtc.RTCDataChannel;
import dev.onvoid.webrtc.RTCDataChannelBuffer;
import dev.onvoid.webrtc.RTCDataChannelObserver;
import dev.onvoid.webrtc.RTCDataChannelState;
import mk.ripp.peer.PeerChannel;
import mk.ripp.peer.RipDataCodec;
import mk.ripp.peer.model.RipDataRequest;
import mk.ripp.peer.model.RipDataResponse;

import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Set;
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
                    RipDataResponse response = data.read(request.ripId(), request.sequence());
                    for (ByteBuffer frame : RipDataCodec.encodeResponse(response)) {
                        channel.send(new RTCDataChannelBuffer(frame, true));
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
