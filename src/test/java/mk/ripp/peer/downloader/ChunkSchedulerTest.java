package mk.ripp.peer.downloader;

import java.util.BitSet;
import java.util.Random;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChunkSchedulerTest {
    @Test void chooseRarestEligibleBeforeCommon() {
        var all = BitSet.valueOf(new long[]{15});
        var s = new ChunkScheduler(4, new BitSet(), new Random(42));
        var others = java.util.List.of(BitSet.valueOf(new long[]{11}), BitSet.valueOf(new long[]{3}));
        assertEquals(2, s.reserve(all, others).sequence());
        assertEquals(3, s.reserve(all, others).sequence());
        assertNull(s.reserve(BitSet.valueOf(new long[]{12}), others));
    }

    @Test void randomOrderAndReservationOwnership() {
        var all = new BitSet();
        all.set(0, 20);
        var saved = new BitSet();
        saved.set(0);
        var scheduler = new ChunkScheduler(20, saved, new Random(42));
        var first = scheduler.reserve(all);
        assertTrue(first.sequence() > 1);
        assertTrue(scheduler.finish(first, false));
        var only = new BitSet();
        only.set(first.sequence());
        var retry = scheduler.reserve(only);
        assertNotEquals(retry, first);
        assertFalse(scheduler.finish(first, false));
        assertNull(scheduler.reserve(only));
        assertTrue(scheduler.finish(retry, true));
        saved.set(retry.sequence());
        for (ChunkScheduler.Ticket ticket; (ticket = scheduler.reserve(all)) != null;) {
            assertFalse(saved.get(ticket.sequence()));
            saved.set(ticket.sequence());
            assertTrue(scheduler.finish(ticket, true));
        }
        assertEquals(all, saved);
        assertEquals(0, scheduler.outstanding());
    }
}
