package mk.ripp.peer.seeder;

import mk.ripp.file.FileSplitter;
import mk.ripp.peer.model.RipDataStatus;
import mk.ripp.store.*;
import mk.ripp.peer.downloader.RipDataWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PartialSourceTest {
    @Test void onlyVerifiedAndIntactChunksCanBeServed(@TempDir Path dir) throws Exception {
        UUID id = UUID.randomUUID();
        var file = Files.write(dir.resolve("data"), new byte[]{1,2,3,4,5});
        var metadata = new FileSplitter().createMetadata(file, 2);
        var saved = new BitSet();
        saved.set(1);
        var download = new DownloadingRipStore.Download(id, file, metadata, saved);
        var partial = new PartialSource(download);
        var stored = new SeedingRipStore.StoredRip(new SeedingRipStore.SeededRip(id, file, 2), metadata);
        var data = new RipDataSource(ignore -> Optional.of(stored), partial::contains);
        assertEquals(RipDataStatus.NOT_FOUND, data.read(id,0).status());
        assertArrayEquals(new byte[]{3,4}, data.read(id,1).data());
        partial.verified(2);
        assertArrayEquals(new byte[]{5}, data.read(id,2).data());
        Files.write(file, new byte[]{1,2,0,0});
        assertEquals(RipDataStatus.ERROR, data.read(id,1).status());
        assertTrue(RipDataWriter.verifySaved(download).isEmpty());
        partial.seeder().close();
    }
}
