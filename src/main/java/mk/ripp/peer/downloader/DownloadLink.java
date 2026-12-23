package mk.ripp.peer.downloader;

import dev.onvoid.webrtc.*;
import mk.ripp.config.TransferLimits;
import mk.ripp.peer.*;
import mk.ripp.peer.model.*;
import mk.ripp.tracker.TrackerClient.Peer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/** One incoming frame queue per source. Only the coordinator mutates reservations and assemblers. */
final class DownloadLink implements RTCDataChannelObserver, AutoCloseable {
    private static final long TIMEOUT = TimeUnit.SECONDS.toNanos(30);
    private static final int MAX_QUEUED = 2 * 1024 * 1024;
    private record Pending(ChunkScheduler.Ticket ticket, RipDataCodec.Assembler frames, long started) {}
    record Reply(ChunkScheduler.Ticket ticket, RipDataResponse response) {}

    final Peer source;
    private final CompletableFuture<PeerChannel> opening;
    private final boolean swarm;
    private final Thread owner = Thread.currentThread();
    private final SwarmCodec.Availability availability;
    private final Map<Long, Pending> pending = new HashMap<>();
    private final ArrayBlockingQueue<ByteBuffer> inbox = new ArrayBlockingQueue<>(256);
    private final AtomicInteger queued = new AtomicInteger();
    private volatile boolean failed;
    private volatile PeerChannel peer;
    private long opened;

    DownloadLink(Peer source, CompletableFuture<PeerChannel> opening, int total) {
        this.source = source;
        this.opening = opening;
        swarm = source.version() == 2;
        availability = new SwarmCodec.Availability(total);
        opening.whenComplete((ignored, error) -> LockSupport.unpark(owner));
    }

    BitSet bits() { return availability.bits(); }
    boolean hasCapacity() { return bits() != null && pending.size() < (swarm ? 2 : 1); }
    boolean idle() { return pending.isEmpty(); }

    void check() throws Exception {
        if (failed) throw new IOException("Peer disconnected or exceeded buffer limits");
        if (peer == null) {
            if (!opening.isDone()) return;
            peer = opening.join();
            opened = System.nanoTime();
            peer.channel().unregisterObserver();
            peer.channel().registerObserver(this);
            if (swarm) send(SwarmCodec.command(SwarmCodec.HELLO));
            else availability.accept(SwarmCodec.command(SwarmCodec.ALL));
        }
        long now = System.nanoTime();
        if (bits() == null && now - opened > TIMEOUT) throw new TimeoutException("No availability");
        for (var request : pending.values()) {
            if (now - request.started > TIMEOUT) throw new TimeoutException("Chunk timed out");
        }
    }

    void request(ChunkScheduler.Ticket ticket, int size) throws Exception {
        var frame = RipDataCodec.encodeRequest(new RipDataRequest(peer.ripId(), ticket.sequence()));
        pending.put(swarm ? ticket.id() : 0L, new Pending(ticket, new RipDataCodec.Assembler(size), System.nanoTime()));
        send(swarm ? SwarmCodec.wrap(SwarmCodec.REQUEST, ticket.id(), frame) : frame);
    }

    private void send(ByteBuffer buffer) throws Exception {
        peer.channel().send(new RTCDataChannelBuffer(buffer, true));
    }

    Reply poll() throws IOException {
        for (int i = 0; i < 64; i++) {
            var frame = inbox.poll();
            if (frame == null) return null;
            queued.addAndGet(-frame.remaining());
            long id = 0;
            if (swarm) {
                if (frame.get(0) != SwarmCodec.DATA) {
                    availability.accept(frame);
                    continue;
                }
                frame.get();
                id = frame.getLong();
            }
            var p = pending.get(id);
            if (p == null) throw new IOException("Unsolicited response");
            var response = p.frames.add(frame);
            if (response == null) continue;
            if (!response.ripId().equals(peer.ripId()) || response.sequence() != p.ticket.sequence()
                    || response.status() != RipDataStatus.OK) throw new IOException("Invalid or unavailable chunk");
            pending.remove(id);
            if (!inbox.isEmpty()) LockSupport.unpark(owner);
            return new Reply(p.ticket, response);
        }
        if (!inbox.isEmpty()) LockSupport.unpark(owner);
        return null;
    }

    void release(ChunkScheduler scheduler) {
        for (var p : pending.values()) {
            scheduler.finish(p.ticket, false);
            if (Boolean.getBoolean("ripp.transferTrace")) System.out.println("RETRY " + p.ticket.sequence());
        }
        pending.clear();
    }

    @Override public void onBufferedAmountChange(long previous) {}
    @Override public void onStateChange() {
        if (peer.channel().getState() == RTCDataChannelState.CLOSED) {
            failed = true;
            LockSupport.unpark(owner);
        }
    }

    @Override public void onMessage(RTCDataChannelBuffer buffer) {
        if (failed) return;
        var frame = buffer.data.duplicate();
        int n = frame.remaining();
        if (n == 0 || n > TransferLimits.MAX_MESSAGE_BYTES || queued.addAndGet(n) > MAX_QUEUED
                || !inbox.offer(ByteBuffer.allocate(n).put(frame).flip())) failed = true;
        LockSupport.unpark(owner);
    }

    @Override public void close() {
        if (peer == null) {
            if (!opening.cancel(false)) opening.thenAccept(PeerChannel::close);
        } else {
            peer.channel().unregisterObserver();
            peer.close();
        }
    }
}
