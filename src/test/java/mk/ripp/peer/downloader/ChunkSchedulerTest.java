package mk.ripp.peer.downloader;

import java.util.BitSet;
import java.util.Random;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChunkSchedulerTest {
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
