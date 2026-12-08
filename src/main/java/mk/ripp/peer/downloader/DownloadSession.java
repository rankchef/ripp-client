package mk.ripp.peer.downloader;

import mk.ripp.peer.Rtc;
import mk.ripp.store.DownloadingRipStore;
import mk.ripp.store.SeedingRipStore;
import mk.ripp.tracker.TrackerClient;
import mk.ripp.tracker.TrackerSocket;

import java.io.IOException;
import java.net.URI;
import java.util.concurrent.ExecutionException;

public final class DownloadSession implements AutoCloseable {
    private final TrackerClient tracker;
    private final TrackerSocket socket;
    private final Downloader downloader;

    public DownloadSession(URI address, Rtc rtc, DownloadingRipStore downloads, SeedingRipStore seeding) {
        tracker = new TrackerClient(address);
        socket = new TrackerSocket(address);
        downloader = new Downloader(tracker, socket, rtc, downloads, seeding);
    }

    public Downloader connect() throws IOException, InterruptedException {
        try {
            socket.connect();
            return downloader;
        } catch (ExecutionException e) {
            throw new IOException("Could not connect to the tracker. Try again.", e);
        }
    }

    @Override
    public void close() {
        try {
            socket.close();
        } finally {
            tracker.close();
        }
    }
}
