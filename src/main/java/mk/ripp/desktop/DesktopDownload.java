package mk.ripp.desktop;

import mk.ripp.config.ClientPaths;
import mk.ripp.file.DownloadFileName;
import mk.ripp.file.model.FileMetadata;
import mk.ripp.peer.downloader.Downloader;
import mk.ripp.peer.downloader.RipDataWriter;
import mk.ripp.peer.seeder.PartialSource;
import mk.ripp.store.DownloadingRipStore;
import mk.ripp.store.SeedingRipStore;

import java.io.IOException;
import java.net.URI;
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
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

final class DesktopDownload {
    private final UUID ripId;
    private final URI tracker;
    private final FileMetadata metadata;
    private final Path stateRoot;
    private final Path trackerState;

    DesktopDownload(UUID ripId, URI tracker, String storageKey, FileMetadata metadata) throws IOException {
        this.ripId = ripId;
        this.tracker = tracker;
        this.metadata = metadata;
        validateMetadata(metadata);
        stateRoot = ClientPaths.stateRoot();
        trackerState = stateRoot.resolve("trackers").resolve(hashKey(storageKey));
    }

    String fileName() {
        return metadata.getFileName();
    }

    long fileSize() {
        return metadata.getFileSize();
    }

    int totalChunks() {
        return metadata.getTotalChunks();
    }

    Partial savedPartial() {
        Path database = trackerState.resolve("downloads.db");
        if (!Files.exists(database)) {
            return null;
        }
        try (var downloads = new DownloadingRipStore(database)) {
            return downloads.find(ripId).map(Partial::from).orElse(null);
        }
    }

    Path transfer(Path folder, String fileName, IntConsumer progress, BooleanSupplier cancelled,
                  TrackerSession session) throws Exception {
        checkCancelled(cancelled);
        if (!DownloadFileName.isValid(fileName)) {
            throw new IOException("Enter a valid filename without a folder path.");
        }
        Path destination = folder.toRealPath().resolve(fileName);
        String outputKey = destination.toString();
        if (System.getProperty("os.name").startsWith("Windows")) {
            outputKey = outputKey.toLowerCase(Locale.ROOT);
        }
        try (var ripLock = acquire(trackerState, ripId.toString(), "This rip already has an active download.");
             var outputLock = acquire(stateRoot.resolve("outputs"), hashKey(outputKey), "This destination already has an active download.");
             var downloads = new DownloadingRipStore(trackerState.resolve("downloads.db"));
             var seeding = new SeedingRipStore(tracker)) {
            var stored = downloads.find(ripId).orElse(null);
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                if (recoverCompleted(destination, stored, seeding)) {
                    downloads.remove(ripId);
                    return destination;
                }
                throw occupied(destination);
            }
            if (!Files.isDirectory(destination.getParent()) || !Files.isWritable(destination.getParent())) {
                throw new IOException("Choose a writable destination folder.");
            }
            var download = prepare(downloads, destination.getParent(), fileName, stored);
            progress.accept(download.completed().cardinality());
            checkCancelled(cancelled);
            if (!download.done()) {
                var partial = session.client().supportsSwarm(ripId) ? new PartialSource(download) : null;
                try {
                    if (partial != null && !download.completed().isEmpty()) session.share(partial);
                    new Downloader(session.client(), session::connector, session::self, downloads)
                            .transfer(download, progress, cancelled, sequence -> {
                                if (partial != null) {
                                    partial.verified(sequence);
                                    if (!session.sharing(ripId)) session.share(partial);
                                }
                            });
                } finally {
                    if (partial != null) session.withdraw(partial);
                }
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
            seeding.save(ripId, destination, metadata);
            downloads.remove(ripId);
            return destination;
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new CancellationException("Download interrupted.");
        }
    }

    private boolean recoverCompleted(Path destination, DownloadingRipStore.Download stored,
                                     SeedingRipStore seeding) throws IOException {
        boolean registered = seeding.find(ripId).filter(rip -> rip.file().equals(destination)).isPresent();
        boolean moved = stored != null && stored.done() && !Files.exists(stored.file(), LinkOption.NOFOLLOW_LINKS);
        if ((!registered && !moved) || !Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
                || Files.size(destination) != fileSize()) {
            return false;
        }
        var all = new java.util.BitSet(totalChunks());
        all.set(0, totalChunks());
        var completed = new DownloadingRipStore.Download(ripId, destination, metadata, all);
        if (RipDataWriter.verifySaved(completed).cardinality() != totalChunks()) {
            return false;
        }
        seeding.save(ripId, destination, metadata);
        return true;
    }

    private DownloadingRipStore.Download prepare(DownloadingRipStore downloads, Path folder, String fileName,
                                                  DownloadingRipStore.Download stored) throws IOException {
        if (stored != null && folder.equals(stored.file().getParent())
                && Files.isRegularFile(stored.file(), LinkOption.NOFOLLOW_LINKS)
                && stored.metadata().getFileSize() == metadata.getFileSize()
                && stored.metadata().getChunkSize() == metadata.getChunkSize()
                && stored.metadata().getChunkHashes().equals(metadata.getChunkHashes())) {
            var verified = RipDataWriter.verifySaved(stored);
            downloads.saveCompleted(ripId, verified, metadata.getTotalChunks());
            if (!fileName.equals(stored.metadata().getFileName())) {
                downloads.saveFileName(ripId, fileName);
            }
            return downloads.find(ripId).orElseThrow();
        }
        Path partial = Files.createTempFile(folder, ".ripp-", ".part");
        try {
            var localMetadata = new FileMetadata(fileName, metadata.getFileSize(), metadata.getChunkSize(),
                    metadata.getChunkHashes());
            return downloads.restart(ripId, partial, localMetadata);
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
