package mk.ripp.rip;

import mk.ripp.config.TransferLimits;
import mk.ripp.file.FileSplitter;
import mk.ripp.file.model.FileChunkHash;
import mk.ripp.file.model.FileMetadata;
import mk.ripp.store.SeedingRipStore;
import mk.ripp.tracker.TrackerClient;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

public class RipCreator {
    private static final int MAX_FILE_NAME_LENGTH = 255;
    private static final int MAX_RIP_NAME_LENGTH = 120;

    private final FileSplitter files;
    private final TrackerClient tracker;
    private final SeedingRipStore rips;

    public RipCreator(FileSplitter files, TrackerClient tracker, SeedingRipStore rips) {
        this.files = files;
        this.tracker = tracker;
        this.rips = rips;
    }

    public UUID create(Path file) throws IOException, InterruptedException {
        return create(file, FileSplitter.DEFAULT_CHUNK_SIZE, null);
    }

    public UUID create(Path file, int chunkSize, String ripName) throws IOException, InterruptedException {
        if (chunkSize <= 0 || chunkSize > TransferLimits.MAX_CHUNK_BYTES) {
            throw new IllegalArgumentException("Chunk size must be between 1 and " + TransferLimits.MAX_CHUNK_BYTES + " bytes.");
        }
        return create(file, files.createMetadata(file, chunkSize), validateRipName(ripName));
    }

    private UUID create(Path file, FileMetadata metadata, String ripName) throws IOException, InterruptedException {
        check(metadata);
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        UUID id = tracker.create(metadata, ripName);
        try {
            rips.save(id, file, metadata);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Could not save the tracker rip " + id + " locally", e);
        }
        return id;
    }

    public static String validateRipName(String value) {
        if (value == null || value.isBlank()) return null;
        String trimmed = value.strip();
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_RIP_NAME_LENGTH
                || trimmed.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Rip name must be a single line of up to 120 characters.");
        }
        return trimmed;
    }

    private static void check(FileMetadata metadata) {
        String fileName = metadata.getFileName();
        if (fileName == null || fileName.isBlank() || fileName.length() > MAX_FILE_NAME_LENGTH) {
            throw new IllegalArgumentException("fileName must be 1 to " + MAX_FILE_NAME_LENGTH + " characters");
        }
        if (metadata.getChunkSize() <= 0) {
            throw new IllegalArgumentException("chunkSize must be positive");
        }
        long expected = metadata.getFileSize() == 0
                ? 0
                : Math.ceilDiv(metadata.getFileSize(), metadata.getChunkSize());
        List<FileChunkHash> hashes = metadata.getChunkHashes();
        if (expected > Integer.MAX_VALUE || hashes.size() != expected) {
            throw new IllegalArgumentException("chunkHashes must contain " + expected + " hashes");
        }
        for (int i = 0; i < hashes.size(); i++) {
            if (hashes.get(i).getBytes().length != SeedingRipStore.HASH_LENGTH) {
                throw new IllegalArgumentException(
                        "chunkHashes[" + i + "] must be " + SeedingRipStore.HASH_LENGTH + " bytes");
            }
        }
    }
}
