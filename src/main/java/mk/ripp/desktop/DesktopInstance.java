package mk.ripp.desktop;

import mk.ripp.config.ClientPaths;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;

final class DesktopInstance implements AutoCloseable {
    private final FileChannel lock;

    private DesktopInstance(FileChannel lock) {
        this.lock = lock;
    }

    static DesktopInstance open() throws IOException {
        var root = ClientPaths.stateRoot();
        Files.createDirectories(root);
        var channel = FileChannel.open(root.resolve("desktop.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        boolean ownsLock = false;
        try {
            if (channel.tryLock() != null) {
                ownsLock = true;
                return new DesktopInstance(channel);
            }
            return null;
        } finally {
            if (!ownsLock) channel.close();
        }
    }

    @Override
    public void close() throws IOException {
        lock.close();
    }
}
