package mk.ripp.peer;

import java.nio.ByteBuffer;
import java.util.BitSet;
import java.util.UUID;
import mk.ripp.peer.model.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SwarmCodecTest {
    @Test void segmentedSnapshotThenIncrementalUpdates() {
        var bits = new BitSet();
        bits.set(1);
        bits.set(97);
        var receiver = new SwarmCodec.Availability(130);
        SwarmCodec.bitfield(bits, 130, 8, receiver::accept);
        assertEquals(bits, receiver.bits());
        receiver.accept(SwarmCodec.have(129));
        assertTrue(receiver.bits().get(129));
        assertThrows(IllegalArgumentException.class, () -> receiver.accept(SwarmCodec.have(130)));
        assertThrows(IllegalArgumentException.class, () -> receiver.accept(SwarmCodec.command(SwarmCodec.ALL)));
    }

    @Test void interleavedResponsesStayWithTheirOwnRequests() {
        var rip = UUID.randomUUID();
        var a = new RipDataResponse(rip, 0, RipDataStatus.OK, new byte[]{1,2,3});
        var b = new RipDataResponse(rip, 1, RipDataStatus.OK, new byte[]{4,5,6});
        var framesA = RipDataCodec.encodeResponse(a, 35);
        var framesB = RipDataCodec.encodeResponse(b, 35);
        var pending = java.util.Map.of(7L, new RipDataCodec.Assembler(3), 8L, new RipDataCodec.Assembler(3));
        var interleaved = java.util.List.of(
                SwarmCodec.wrap(SwarmCodec.DATA, 7, framesA.getFirst()),
                SwarmCodec.wrap(SwarmCodec.DATA, 8, framesB.getFirst()),
                SwarmCodec.wrap(SwarmCodec.DATA, 8, framesB.getLast()),
                SwarmCodec.wrap(SwarmCodec.DATA, 7, framesA.getLast()));
        var completed = new java.util.ArrayList<Integer>();
        for (var frame : interleaved) {
            assertEquals(SwarmCodec.DATA, frame.get());
            var response = pending.get(frame.getLong()).add(frame);
            if (response != null) {
                assertArrayEquals(response.sequence() == 0 ? a.data() : b.data(), response.data());
                completed.add(response.sequence());
            }
        }
        assertEquals(java.util.List.of(1,0), completed);
        var duplicate = new RipDataCodec.Assembler(3);
        duplicate.add(framesA.getFirst());
        assertThrows(IllegalArgumentException.class, () -> duplicate.add(framesA.getFirst()));
        assertThrows(IllegalArgumentException.class, () -> duplicate.add(framesB.getLast()));
    }

    @Test void invalidLengthsAndOffsets() {
        var receiver = new SwarmCodec.Availability(2);
        assertThrows(IllegalArgumentException.class, () -> receiver.accept(SwarmCodec.have(1)));
        assertThrows(IllegalArgumentException.class, () ->
                receiver.accept(ByteBuffer.allocate(6).put(SwarmCodec.BITFIELD).putInt(1).put((byte)0).flip()));
        assertThrows(IllegalArgumentException.class, () ->
                receiver.accept(ByteBuffer.allocate(6).put(SwarmCodec.BITFIELD).putInt(0).put((byte)4).flip()));
        var response = new RipDataResponse(UUID.randomUUID(), 4, RipDataStatus.OK, new byte[43]);
        var frames = RipDataCodec.encodeResponse(response, 48);
        var assembler = new RipDataCodec.Assembler(42);
        assertThrows(IllegalArgumentException.class, () -> frames.forEach(assembler::add));
        var first = frames.getFirst().duplicate().putInt(25, Integer.MAX_VALUE);
        assertThrows(IllegalArgumentException.class, () -> new RipDataCodec.Assembler(43).add(first));
    }
}
