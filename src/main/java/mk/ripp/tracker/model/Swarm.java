package mk.ripp.tracker.model;

import java.util.List;
import java.util.UUID;

public record Swarm(List<UUID> complete, List<UUID> partial) implements ClientMessage {}
