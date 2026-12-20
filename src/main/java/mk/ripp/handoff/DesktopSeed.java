package mk.ripp.handoff;

import mk.ripp.file.FileSplitter;
import mk.ripp.file.model.FileMetadata;
import mk.ripp.peer.Rtc;
import mk.ripp.peer.seeder.PeerAcceptor;
import mk.ripp.peer.seeder.RipDataSource;
import mk.ripp.peer.seeder.Seeder;
import mk.ripp.rip.RipCreator;
import mk.ripp.store.SeedingRipStore;
import mk.ripp.tracker.TrackerClient;
import mk.ripp.tracker.TrackerSocket;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.IntConsumer;

record DesktopSeed(CatalogueHandoff.Target target, UUID ripId, Path file, FileMetadata metadata) {
    String shareValue() throws IOException {
        return target.listed()
                ? CatalogueHandoff.shareLink(new DownloadLink(target.trackerId(), ripId)).toASCIIString()
                : ripId.toString();
    }

    static DesktopSeed publish(CatalogueHandoff.Target target, Path file, long size, String ripName) throws Exception {
        var files = new FileSplitter();
        var metadata = files.createMetadata(file);
        if (metadata.getFileSize() != size || Files.size(file) != size) {
            throw new IOException("The file changed. Select it again.");
        }
        Path database = DesktopDownload.trackerState(target.stateKey()).resolve("seeding.db");
        try (var store = new SeedingRipStore(database);
             var client = new TrackerClient(target.tracker())) {
            var id = new RipCreator(files, client, store).create(file, metadata, ripName);
            return new DesktopSeed(target, id, file, metadata);
        }
    }

    void serve(CompletableFuture<Void> stop, Runnable ready, IntConsumer peers) throws Exception {
        var source = new SeedingRipStore.SeededRip(ripId, file, metadata.getChunkSize());
        try (var rtc = new Rtc();
             var seeder = new Seeder(new RipDataSource(source, metadata), peers);
             var socket = new TrackerSocket(target.tracker())) {
            new PeerAcceptor(socket, rtc, seeder::serve);
            socket.connect();
            if (stop.isDone()) return;
            socket.announce(List.of(ripId));
            ready.run();
            CompletableFuture.anyOf(stop, socket.disconnected()).get();
            if (!stop.isDone()) throw new IOException("Connection to the tracker was lost. Try again.");
        } catch (ExecutionException e) {
            throw new IOException("Could not connect to the tracker. Try again.", e);
        }
    }
}
