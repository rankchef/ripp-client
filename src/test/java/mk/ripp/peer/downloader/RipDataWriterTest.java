package mk.ripp.peer.downloader;

import mk.ripp.file.FileSplitter;
import mk.ripp.peer.model.*;
import mk.ripp.store.DownloadingRipStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class RipDataWriterTest {
    @Test void emptySingleAndOutOfOrder(@TempDir Path dir) throws Exception {
        try (var store = new DownloadingRipStore(dir.resolve("test.db"))) {
            var writer = new RipDataWriter(store);
            for (var bytes : new byte[][]{{}, {1}, {1,2,3,4,5}}) {
                var id = UUID.randomUUID();
                var original = Files.write(dir.resolve("input"), bytes);
                var metadata = new FileSplitter().createMetadata(original, 2);
                var output = Files.createTempFile(dir,"out",".part");
                var download = store.restart(id, output, metadata);
                for (int i = metadata.getTotalChunks() - 1; i >= 0; i--) {
                    var chunk = new FileSplitter().readChunk(original, i, 2).getData();
                    assertFalse(writer.write(download,
                            new RipDataResponse(id, i, RipDataStatus.OK, new byte[chunk.length])));
                    assertFalse(store.find(id).orElseThrow().completed().get(i));
                    var reply = new RipDataResponse(id, i, RipDataStatus.OK, chunk);
                    assertTrue(writer.write(download, reply));
                    assertTrue(writer.write(download, reply));
                    assertEquals(metadata.getTotalChunks() - i, store.find(id).orElseThrow().completed().cardinality());
                }
                assertTrue(store.find(id).orElseThrow().done());
                assertArrayEquals(bytes, Files.readAllBytes(output));
            }
        }
    }
}
