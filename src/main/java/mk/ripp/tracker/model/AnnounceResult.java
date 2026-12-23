package mk.ripp.tracker.model;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public record AnnounceResult(UUID peerId, List<UUID> accepted, List<UUID> missing) {
    public AnnounceResult {
        accepted = List.copyOf(accepted);
        missing = List.copyOf(missing);
    }

    public void checkAgainst(List<UUID> requested) {
        var reported = new HashSet<>(accepted);
        reported.addAll(missing);
        if (reported.size() != accepted.size() + missing.size() || !reported.equals(Set.copyOf(requested))) {
            throw new IllegalArgumentException("Tracker announce result did not match the requested rips.");
        }
    }
}
