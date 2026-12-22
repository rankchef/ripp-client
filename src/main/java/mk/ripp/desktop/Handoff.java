package mk.ripp.desktop;

import mk.ripp.config.ClientPaths;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

// Links only prefill a dialog. The user confirms before contacting a tracker.
record Handoff(String link, RipUrl rip) {
    private static final String DOWNLOAD = "ripp://download?url=";

    static Handoff parse(String link) {
        // Windows ShellExecute can add a slash after the authority.
        if (link.startsWith("ripp://download/?")) link = link.replace("ripp://download/?", "ripp://download?");
        if (link.equals("ripp://seed") || link.equals("ripp://seed/")) return new Handoff(link, null);
        if (!link.startsWith(DOWNLOAD) || link.length() > 4096 || link.contains("&") || link.contains("#")) {
            throw new IllegalArgumentException("Invalid RIPP link. Reload the catalogue and try again.");
        }
        String url = URLDecoder.decode(link.substring(DOWNLOAD.length()), StandardCharsets.UTF_8);
        if (url.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("Invalid rip URL");
        return new Handoff(link, RipUrl.parse(url));
    }

    void forward() throws IOException {
        var file = Files.createTempFile(ClientPaths.stateRoot(), "handoff-", ".tmp");
        try {
            Files.writeString(file, link);
            Files.move(file, file.resolveSibling(file.getFileName() + ".ready"), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    static Handoff poll() throws IOException {
        try (var files = Files.newDirectoryStream(ClientPaths.stateRoot(), "handoff-*.tmp.ready")) {
            for (var file : files) {
                String link = Files.readString(file);
                Files.delete(file);
                return parse(link);
            }
        }
        return null;
    }
}
