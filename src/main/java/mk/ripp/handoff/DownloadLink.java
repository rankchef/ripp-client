package mk.ripp.handoff;

import java.net.URI;
import java.util.UUID;
import java.util.regex.Pattern;

public record DownloadLink(String trackerId, UUID ripId) {
    private static final Pattern TRACKER = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern RIP = Pattern.compile(
            "[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");

    static boolean validTracker(String id) {
        return TRACKER.matcher(id).matches();
    }

    public static DownloadLink parse(String argument) {
        try {
            URI uri = URI.create(argument);
            // Windows ShellExecute can normalize the empty path to a single slash.
            String path = uri.getRawPath();
            if ("ripp".equalsIgnoreCase(uri.getScheme()) && "download".equals(uri.getRawAuthority())
                    && ("".equals(path) || "/".equals(path))
                    && uri.getRawFragment() == null && uri.getRawQuery() != null) {
                String tracker = null;
                String rip = null;
                for (String parameter : uri.getRawQuery().split("&", -1)) {
                    if (tracker == null && parameter.startsWith("trackerId=")) {
                        tracker = parameter.substring("trackerId=".length());
                    } else if (rip == null && parameter.startsWith("ripId=")) {
                        rip = parameter.substring("ripId=".length());
                    } else {
                        throw invalidLink();
                    }
                }
                if (tracker != null && rip != null && validTracker(tracker) && RIP.matcher(rip).matches()) {
                    return new DownloadLink(tracker, UUID.fromString(rip));
                }
            }
        } catch (IllegalArgumentException ignored) {
            // Keep the launch error independent of the untrusted argument.
        }
        throw invalidLink();
    }

    private static IllegalArgumentException invalidLink() {
        return new IllegalArgumentException("Invalid RIPP download link. Open the rip again from the catalogue.");
    }
}
