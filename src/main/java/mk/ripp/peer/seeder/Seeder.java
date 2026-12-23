package mk.ripp.peer.seeder;

import dev.onvoid.webrtc.*;
import mk.ripp.config.TransferLimits;
import mk.ripp.peer.PeerChannel;
import mk.ripp.peer.RipDataCodec;
import mk.ripp.peer.SwarmCodec;
import mk.ripp.peer.model.*;

import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntConsumer;

public final class Seeder implements AutoCloseable {
    private static final boolean TRACE = Boolean.getBoolean("ripp.transferTrace");
    private static final int MAX_PEERS = 64;
    private static final Semaphore READS = new Semaphore(4, true);
    private final RipDataSource data;
    private final Set<Upload> peers = new HashSet<>();
    private final IntConsumer count;
    private final PartialSource partial;
    private boolean closed;

    public Seeder(RipDataSource data) {
        this(data, ignored -> {});
    }

    public Seeder(RipDataSource data, IntConsumer count) {
        this(data, count, null);
    }

    Seeder(RipDataSource data, IntConsumer count, PartialSource partial) {
        this.data = data;
        this.count = count;
        this.partial = partial;
    }

    public synchronized void serve(PeerChannel peer) {
        boolean swarm = SwarmCodec.PROTOCOL.equals(peer.channel().getProtocol());
        if (closed || peers.size() >= MAX_PEERS || (partial != null && !swarm)) {
            Thread.startVirtualThread(peer::close);
            return;
        }
        var upload = new Upload(peer, swarm);
        peers.add(upload);
        count.accept(peers.size());
        peer.channel().registerObserver(upload);
        upload.worker.start();
    }

    synchronized void have(int sequence) {
        for (var peer : peers) peer.notifyHave(sequence);
    }

    public void stopRip(UUID ripId) {
        stop(ripId);
    }

    private void stop(UUID ripId) {
        List<Upload> stopping;
        synchronized (this) {
            if (ripId == null) closed = true;
            stopping = peers.stream().filter(p -> ripId == null || p.peer.ripId().equals(ripId)).toList();
        }
        stopping.forEach(Upload::stop);
        // No open partial-file handles may survive the move to the final path.
        for (var upload : stopping) upload.done.join();
    }

    @Override
    public void close() {
        stop(null);
    }

    private record Request(long id, RipDataRequest value) {}

    /** One ordered writer per channel. Native callbacks only decode and enqueue small requests. */
    private final class Upload implements RTCDataChannelObserver, Runnable {
        final PeerChannel peer;
        final boolean swarm;
        final int limit;
        final Thread worker = Thread.ofVirtual().unstarted(this);
        final CompletableFuture<Void> done = new CompletableFuture<>();
        final ArrayBlockingQueue<Request> requests = new ArrayBlockingQueue<>(4);
        final BitSet updates = new BitSet();
        final Semaphore ready = new Semaphore(0);
        volatile boolean stopping;
        volatile boolean hello;
        boolean sentMap;

        Upload(PeerChannel peer, boolean swarm) {
            this.peer = peer;
            this.swarm = swarm;
            var remote = peer.connection().getRemoteDescription();
            limit = RipDataCodec.maxSendMessageBytes(remote == null ? null : remote.sdp);
        }

        void stop() {
            stopping = true;
            ready.release();
        }

        void notifyHave(int sequence) {
            if (!hello || stopping) return;
            synchronized (updates) {
                if (updates.isEmpty()) ready.release();
                updates.set(sequence);
            }
        }

        @Override public void onBufferedAmountChange(long previous) {}
        @Override public void onStateChange() {
            if (peer.channel().getState() == RTCDataChannelState.CLOSED) stop();
        }

        @Override public void onMessage(RTCDataChannelBuffer buffer) {
            try {
                ByteBuffer frame = buffer.data.duplicate();
                long id = 0;
                if (swarm) {
                    byte type = frame.get();
                    if (type == SwarmCodec.HELLO && !hello && !frame.hasRemaining()) {
                        hello = true;
                        ready.release();
                        return;
                    }
                    if (!hello || type != SwarmCodec.REQUEST || (id = frame.getLong()) <= 0) {
                        stop();
                        return;
                    }
                }
                var request = RipDataCodec.decodeRequest(frame);
                if (!request.ripId().equals(peer.ripId()) || !requests.offer(new Request(id, request))) stop();
                else ready.release();
            } catch (RuntimeException e) {
                stop();
            }
        }

        @Override public void run() {
            try {
                while (!stopping) {
                    ready.acquire();
                    if (stopping) break;
                    if (hello && !sentMap) {
                        if (partial == null) send(SwarmCodec.command(SwarmCodec.ALL));
                        else SwarmCodec.bitfield(partial.snapshot(), partial.size(), limit, this::send);
                        sentMap = true;
                    }
                    if (sentMap && partial != null) {
                        BitSet changed;
                        synchronized (updates) {
                            changed = (BitSet) updates.clone();
                            updates.clear();
                        }
                        changed.stream().forEach(sequence -> send(SwarmCodec.have(sequence)));
                    }
                    var request = requests.poll();
                    if (request != null) respond(request);
                }
            } catch (Exception e) {
                if (!stopping) System.err.println("Upload stopped: " + e.getMessage());
            } finally {
                stopping = true;
                try {
                    peer.channel().unregisterObserver();
                    peer.close();
                } finally {
                    synchronized (Seeder.this) {
                        peers.remove(this);
                        count.accept(peers.size());
                    }
                    done.complete(null);
                }
            }
        }

        private void respond(Request request) throws InterruptedException {
            RipDataResponse response;
            READS.acquire();
            try {
                if (stopping) return;
                response = data.read(peer.ripId(), request.value.sequence());
            } finally {
                READS.release();
            }
            int frameLimit = swarm ? limit - SwarmCodec.ENVELOPE : limit;
            for (var frame : RipDataCodec.encodeResponse(response, frameLimit)) {
                int payload = frame.remaining() - TransferLimits.RESPONSE_HEADER_BYTES;
                send(swarm ? SwarmCodec.wrap(SwarmCodec.DATA, request.id, frame) : frame);
                if (TRACE) System.out.println("SENT " + peer.peerId() + " " + response.sequence() + " " + payload);
            }
        }

        private void send(ByteBuffer frame) {
            try {
                long start = System.nanoTime();
                while (!stopping && peer.channel().getBufferedAmount() > 2L * TransferLimits.MAX_MESSAGE_BYTES) {
                    if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(30)) {
                        throw new TimeoutException("Upload buffer stalled");
                    }
                    Thread.sleep(5);
                }
                if (stopping) throw new CancellationException();
                peer.channel().send(new RTCDataChannelBuffer(frame, true));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
