package mk.ripp.peer.downloader;

import mk.ripp.file.model.FileChunkHash;
import mk.ripp.file.model.FileMetadata;
import mk.ripp.peer.model.RipDataResponse;
import mk.ripp.peer.model.RipDataStatus;
import mk.ripp.store.DownloadingRipStore;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.BitSet;

public final class RipDataWriter {
    private final DownloadingRipStore downloads;

    public RipDataWriter(DownloadingRipStore downloads) {
        this.downloads = downloads;
    }

    /** Write an OK chunk into the destination file and mark that sequence done. */
    public boolean write(DownloadingRipStore.Download download, RipDataResponse response) {
        if (!download.id().equals(response.ripId()) || response.status() != RipDataStatus.OK) {
            return false;
        }
        FileMetadata metadata = download.metadata();
        int sequence = response.sequence();
        if (sequence >= metadata.getTotalChunks()) {
            return false;
        }
        if (download.completed().get(sequence)) {
            return true;
        }
        byte[] data = response.data();
        if (data.length != lengthOf(metadata, sequence)) {
            return false;
        }
        if (!metadata.getChunkHashes().get(sequence).equals(hash(data))) {
            return false;
        }
        writeAt(download, sequence, data);
        // Only the coordinator owns this bitmap. Avoid reloading every hash for every chunk.
        var completed = (BitSet) download.completed().clone();
        completed.set(sequence);
        downloads.saveCompleted(download.id(), completed, metadata.getTotalChunks());
        download.completed().set(sequence);
        return true;
    }

    private static int lengthOf(FileMetadata metadata, int sequence) {
        long start = (long) sequence * metadata.getChunkSize();
        long remaining = metadata.getFileSize() - start;
        return (int) Math.min(metadata.getChunkSize(), remaining);
    }

    public static BitSet verifySaved(DownloadingRipStore.Download download) throws IOException {
        FileMetadata metadata = download.metadata();
        BitSet verified = (BitSet) download.completed().clone();
        try (var file = new RandomAccessFile(download.file().toFile(), "r")) {
            for (int sequence = verified.nextSetBit(0); sequence >= 0; sequence = verified.nextSetBit(sequence + 1)) {
                long start = (long) sequence * metadata.getChunkSize();
                int length = lengthOf(metadata, sequence);
                if (file.length() - start < length) {
                    verified.clear(sequence);
                    continue;
                }
                file.seek(start);
                MessageDigest digest = sha256();
                byte[] buffer = new byte[Math.min(length, 8192)];
                for (int remaining = length; remaining > 0;) {
                    int count = Math.min(remaining, buffer.length);
                    file.readFully(buffer, 0, count);
                    digest.update(buffer, 0, count);
                    remaining -= count;
                }
                if (!metadata.getChunkHashes().get(sequence).equals(new FileChunkHash(digest.digest()))) {
                    verified.clear(sequence);
                }
            }
        }
        return verified;
    }

    private static void writeAt(DownloadingRipStore.Download download, int sequence, byte[] data) {
        try {
            if (download.file().getParent() != null) {
                Files.createDirectories(download.file().getParent());
            }
            try (RandomAccessFile file = new RandomAccessFile(download.file().toFile(), "rw")) {
                file.seek((long) sequence * download.metadata().getChunkSize());
                file.write(data);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not write chunk " + sequence + " of " + download.id(), e);
        }
    }

    private static FileChunkHash hash(byte[] data) {
        return new FileChunkHash(sha256().digest(data));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm missing", e);
        }
    }
}
