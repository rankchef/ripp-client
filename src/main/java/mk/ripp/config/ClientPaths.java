package mk.ripp.config;

import java.nio.file.Path;

public final class ClientPaths {
    private ClientPaths() {}

    public static Path stateRoot() {
        String appData = System.getenv("LOCALAPPDATA");
        return appData == null || appData.isBlank()
                ? Path.of(System.getProperty("user.home"), ".ripp")
                : Path.of(appData, "RIPP");
    }
}
