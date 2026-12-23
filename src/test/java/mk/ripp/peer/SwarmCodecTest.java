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
