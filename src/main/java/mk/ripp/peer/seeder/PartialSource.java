package mk.ripp.peer.seeder;

import mk.ripp.store.DownloadingRipStore;
import mk.ripp.store.SeedingRipStore;

import java.util.BitSet;
import java.util.Optional;
import java.util.UUID;

/** Publishes only the ranges already verified and committed by the download loop. */
public final class PartialSource {
    private final BitSet verified;
    private final SeedingRipStore.StoredRip source;
    private final Seeder seeder;

    public PartialSource(DownloadingRipStore.Download download) {
        verified = (BitSet) download.completed().clone();
        source = new SeedingRipStore.StoredRip(new SeedingRipStore.SeededRip(download.id(), download.file(),
                download.metadata().getChunkSize()), download.metadata());
        seeder = new Seeder(new RipDataSource(id -> id().equals(id) ? Optional.of(source) : Optional.empty(),
                this::contains), ignored -> {}, this);
    }

    public UUID id() { return source.source().id(); }
    public int size() { return source.metadata().getTotalChunks(); }
    public Seeder seeder() { return seeder; }
    synchronized BitSet snapshot() { return (BitSet) verified.clone(); }
    synchronized boolean contains(int sequence) { return verified.get(sequence); }

    public void verified(int sequence) {
        synchronized (this) {
            if (sequence < 0 || sequence >= size()) throw new IllegalArgumentException("Invalid chunk");
            verified.set(sequence);
        }
        seeder.have(sequence);
    }
}
