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
    private final Function<UUID, Optional<SeedingRipStore.StoredRip>> find;
    private final java.util.function.IntPredicate available;
    private final FileSplitter files = new FileSplitter();

    public RipDataSource(Function<UUID, Optional<SeedingRipStore.StoredRip>> find) {
        this(find, ignored -> true);
    }

    RipDataSource(Function<UUID, Optional<SeedingRipStore.StoredRip>> find, java.util.function.IntPredicate available) {
        this.find = find;
        this.available = available;
    }

    // A desktop window shares only the selected file, even if other rips are saved locally.
    public RipDataSource(SeedingRipStore.SeededRip rip, FileMetadata expected) {
        this(id -> rip.id().equals(id) ? Optional.of(new SeedingRipStore.StoredRip(rip, expected)) : Optional.empty());
    }

    public RipDataResponse read(UUID ripId, int sequence) {
        if (sequence < 0) {
            throw new IllegalArgumentException("sequence must be >= 0");
        }
        var rip = find.apply(ripId);
        if (rip.isEmpty() || sequence >= rip.get().metadata().getTotalChunks() || !available.test(sequence)) {
            return new RipDataResponse(ripId, sequence, RipDataStatus.NOT_FOUND, null);
        }
        try {
            var source = rip.get().source();
            FileChunk chunk = files.readChunk(source.file(), sequence, source.chunkSize());
            if (!rip.get().metadata().getChunkHashes().get(sequence).equals(FileSplitter.digest(chunk.getData()))) {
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
