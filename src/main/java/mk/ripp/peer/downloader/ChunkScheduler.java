package mk.ripp.peer.downloader;

import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.random.RandomGenerator;

/** Owned by the transfer loop. A stale reply cannot clear another request's reservation. */
final class ChunkScheduler {
    record Ticket(int sequence, long id) {}

    private final BitSet missing = new BitSet();
    private final Map<Integer, Ticket> pending = new HashMap<>();
    private final RandomGenerator random;
    private long nextId;

    ChunkScheduler(int total, BitSet completed, RandomGenerator random) {
        missing.set(0, total);
        missing.andNot(completed);
        this.random = random;
    }

    Ticket reserve(BitSet available) {
        BitSet eligible = (BitSet) missing.clone();
        eligible.and(available);
        if (eligible.isEmpty()) return null;
        int ordinal = random.nextInt(eligible.cardinality());
        int sequence = eligible.nextSetBit(0);
        while (ordinal-- > 0) sequence = eligible.nextSetBit(sequence + 1);
        missing.clear(sequence);
        Ticket ticket = new Ticket(sequence, ++nextId);
        pending.put(sequence, ticket);
        return ticket;
    }

    boolean finish(Ticket ticket, boolean verified) {
        if (!pending.remove(ticket.sequence(), ticket)) return false;
        if (!verified) missing.set(ticket.sequence());
        return true;
    }

    int outstanding() {
        return pending.size();
    }
}
