package mk.ripp.peer.seeder;

import mk.ripp.file.FileSplitter;
import mk.ripp.file.model.FileChunk;
import mk.ripp.file.model.FileMetadata;
import mk.ripp.peer.model.RipDataResponse;
import mk.ripp.peer.model.RipDataStatus;
import mk.ripp.store.SeedingRipStore;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

public final class RipDataSource {
    private final Function<UUID, Optional<SeedingRipStore.SeededRip>> find;
    private final FileSplitter files;
    private final FileMetadata expected;

    public RipDataSource(SeedingRipStore rips, FileSplitter files) {
        this.find = rips::find;
        this.files = files;
        this.expected = null;
    }

    // A desktop window shares only the selected file, even if other rips are saved locally.
    public RipDataSource(SeedingRipStore.SeededRip rip, FileMetadata expected) {
        this.find = id -> rip.id().equals(id) ? Optional.of(rip) : Optional.empty();
        this.files = new FileSplitter();
        this.expected = expected;
    }

    public RipDataResponse read(UUID ripId, int sequence) {
        if (sequence < 0) {
            throw new IllegalArgumentException("sequence must be >= 0");
        }
        Optional<SeedingRipStore.SeededRip> rip = find.apply(ripId);
        if (rip.isEmpty() || (expected != null && sequence >= expected.getTotalChunks())) {
            return new RipDataResponse(ripId, sequence, RipDataStatus.NOT_FOUND, null);
        }
        try {
            FileChunk chunk = files.readChunk(rip.get().file(), sequence, rip.get().chunkSize());
            if (expected != null && !expected.getChunkHashes().get(sequence).equals(FileSplitter.digest(chunk.getData()))) {
                return new RipDataResponse(ripId, sequence, RipDataStatus.ERROR, null);
            }
            return new RipDataResponse(ripId, sequence, RipDataStatus.OK, chunk.getData());
        } catch (IndexOutOfBoundsException e) {
            return new RipDataResponse(ripId, sequence, RipDataStatus.NOT_FOUND, null);
        } catch (Exception e) {
            return new RipDataResponse(ripId, sequence, RipDataStatus.ERROR, null);
        }
    }
}
