package mk.ripp.handoff;

import mk.ripp.file.DownloadFileName;
import mk.ripp.file.model.FileMetadata;
import mk.ripp.peer.Rtc;
import mk.ripp.peer.downloader.DownloadSession;
import mk.ripp.peer.downloader.RipDataWriter;
import mk.ripp.store.DownloadingRipStore;
import mk.ripp.store.SeedingRipStore;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

final class DesktopDownload {
    private final DownloadLink link;
    private final CatalogueHandoff.Resolved resolved;
    private final Path stateRoot;
    private final Path trackerState;

    DesktopDownload(DownloadLink link, CatalogueHandoff.Resolved resolved) throws IOException {
        this.link = link;
        this.resolved = resolved;
        validateMetadata(resolved.metadata());
        stateRoot = CatalogueHandoff.stateRoot();
        trackerState = trackerState(link.trackerId());
    }

    static Path trackerState(String id) {
        return CatalogueHandoff.stateRoot().resolve("trackers").resolve(hashKey(id));
    }

    String fileName() {
        return resolved.metadata().getFileName();
    }

    long fileSize() {
        return resolved.metadata().getFileSize();
    }

    int totalChunks() {
        return resolved.metadata().getTotalChunks();
    }

    Partial savedPartial() {
        Path database = trackerState.resolve("downloads.db");
        if (!Files.exists(database)) {
            return null;
        }
        try (var downloads = new DownloadingRipStore(database)) {
            return downloads.find(link.ripId()).map(Partial::from).orElse(null);
        }
    }

    Path transfer(Path folder, String fileName, Partial confirmedPartial, IntConsumer progress,
                  BooleanSupplier cancelled) throws Exception {
        checkCancelled(cancelled);
        if (!DownloadFileName.isValid(fileName)) {
            throw new IOException("Enter a valid filename without a folder path.");
        }
        Path destination = folder.toRealPath().resolve(fileName);
        String outputKey = destination.toString();
        if (System.getProperty("os.name").startsWith("Windows")) {
            outputKey = outputKey.toLowerCase(Locale.ROOT);
        }
        try (var ripLock = acquire(trackerState, link.ripId().toString(), "This rip already has an active download.");
             var outputLock = acquire(stateRoot.resolve("outputs"), hashKey(outputKey), "This destination already has an active download.");
             var downloads = new DownloadingRipStore(trackerState.resolve("downloads.db"));
             var seeding = new SeedingRipStore(trackerState.resolve("seeding.db"))) {
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                throw occupied(destination);
            }
            if (!Files.isDirectory(destination.getParent()) || !Files.isWritable(destination.getParent())) {
                throw new IOException("Choose a writable destination folder.");
            }
            var stored = downloads.find(link.ripId()).orElse(null);
            if (!Objects.equals(confirmedPartial, stored == null ? null : Partial.from(stored))) {
                throw new IOException("Saved progress changed. Review the destination and try again.");
            }
            var download = prepare(downloads, destination.getParent(), fileName, stored);
            progress.accept(download.completed().cardinality());
            checkCancelled(cancelled);
            if (!download.done()) {
                downloadRemaining(downloads, seeding, download, progress, cancelled);
            }
            checkCancelled(cancelled);
            try (var partial = FileChannel.open(download.file(), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                partial.truncate(fileSize());
                if (partial.size() != fileSize()) {
                    throw new IOException("The partial file size changed. Retry the download.");
                }
            }
            try {
                Files.move(download.file(), destination);
            } catch (FileAlreadyExistsException e) {
                throw occupied(destination);
            }
            seeding.save(link.ripId(), destination, resolved.metadata());
            downloads.remove(link.ripId());
            return destination;
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new CancellationException("Download interrupted.");
        }
    }

    DesktopSeed seed(Path path) {
        return new DesktopSeed(new CatalogueHandoff.Target(link.trackerId(), resolved.tracker()),
                link.ripId(), path, resolved.metadata());
    }

    private void downloadRemaining(DownloadingRipStore downloads, SeedingRipStore seeding,
                                   DownloadingRipStore.Download download, IntConsumer progress,
                                   BooleanSupplier cancelled) throws Exception {
        try (var rtc = new Rtc();
             var session = new DownloadSession(resolved.tracker(), rtc, downloads, seeding)) {
            session.connect().transfer(download, progress, cancelled);
        }
    }

    private DownloadingRipStore.Download prepare(DownloadingRipStore downloads, Path folder, String fileName,
                                                  DownloadingRipStore.Download stored) throws IOException {
        var metadata = resolved.metadata();
        if (stored != null && folder.equals(stored.file().getParent())
                && Files.isRegularFile(stored.file(), LinkOption.NOFOLLOW_LINKS)
                && stored.metadata().getFileSize() == metadata.getFileSize()
                && stored.metadata().getChunkSize() == metadata.getChunkSize()
                && stored.metadata().getChunkHashes().equals(metadata.getChunkHashes())) {
            var verified = RipDataWriter.verifySaved(stored);
            downloads.saveCompleted(link.ripId(), verified, metadata.getTotalChunks());
            if (!fileName.equals(stored.metadata().getFileName())) {
                downloads.saveFileName(link.ripId(), fileName);
            }
            return downloads.find(link.ripId()).orElseThrow();
        }
        Path partial = Files.createTempFile(folder, ".ripp-", ".part");
        try {
            var localMetadata = new FileMetadata(fileName, metadata.getFileSize(), metadata.getChunkSize(),
                    metadata.getChunkHashes());
            return downloads.restart(link.ripId(), partial, localMetadata);
        } catch (RuntimeException e) {
            Files.deleteIfExists(partial);
            throw e;
        }
    }

    private static FileChannel acquire(Path directory, String key, String message) throws IOException {
        Files.createDirectories(directory);
        var channel = FileChannel.open(directory.resolve(key + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() != null) {
                return channel;
            }
        } catch (OverlappingFileLockException ignored) {
            // Treat a second window in this process like a second launch.
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
        channel.close();
        throw new IOException(message);
    }

    private static String hashKey(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static IOException occupied(Path destination) {
        return new IOException("A file already exists at " + destination + ". Choose another filename or folder.");
    }

    private static void validateMetadata(FileMetadata metadata) throws IOException {
        if (!DownloadFileName.isValid(metadata.getFileName())) {
            throw new IOException("The tracker returned a filename that cannot be saved on Windows.");
        }
        long size = metadata.getFileSize();
        int chunkSize = metadata.getChunkSize();
        if (size < 0 || chunkSize <= 0 || (size == 0 ? 0 : 1 + (size - 1) / chunkSize) != metadata.getTotalChunks()
                || metadata.getChunkHashes().stream().anyMatch(hash -> hash.getBytes().length != SeedingRipStore.HASH_LENGTH)) {
            throw new IOException("The tracker returned invalid file metadata.");
        }
    }

    record Partial(Path file, String fileName) {
        static Partial from(DownloadingRipStore.Download download) {
            return new Partial(download.file(), download.metadata().getFileName());
        }
    }
}
