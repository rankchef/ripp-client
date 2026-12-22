package mk.ripp.desktop;

import mk.ripp.store.SeedingRipStore;

import java.net.URI;
import java.util.UUID;

record RipUrl(URI tracker, UUID ripId) {
    private static final String RIP_PATH = "/rip/";
    static final String EXAMPLE = "https://exampletracker.com/rip/123e4567-e89b-12d3-a456-426614174000";

    static RipUrl parse(String text) {
        try {
            var url = URI.create(text.strip());
            var path = url.getRawPath();
            if (url.getHost() != null && url.getRawUserInfo() == null && url.getRawQuery() == null
                    && url.getRawFragment() == null && path != null) {
                int separator = path.lastIndexOf(RIP_PATH);
                if (separator >= 0) {
                    String id = path.substring(separator + RIP_PATH.length());
                    var uuid = UUID.fromString(id);
                    if (uuid.toString().equalsIgnoreCase(id)) {
                        var base = URI.create(url.getScheme() + "://" + url.getRawAuthority()
                                + path.substring(0, separator));
                        return new RipUrl(SeedingRipStore.trackerUri(base), uuid);
                    }
                }
            }
        } catch (IllegalArgumentException ignored) {
            // Show the expected URL format for all malformed inputs.
        }
        throw new IllegalArgumentException("Enter a rip URL like " + EXAMPLE);
    }

    String value() {
        return SeedingRipStore.trackerUri(tracker).toASCIIString() + "rip/" + ripId;
    }
}
