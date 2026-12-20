package mk.ripp;

import mk.ripp.config.DemoEnvironment;
import mk.ripp.file.DownloadFileName;
import mk.ripp.file.FileSplitter;
import mk.ripp.file.model.FileMetadata;
import mk.ripp.handoff.HandoffWindow;
import mk.ripp.peer.Rtc;
import mk.ripp.peer.downloader.DownloadSession;
import mk.ripp.peer.seeder.PeerAcceptor;
import mk.ripp.peer.seeder.RipDataSource;
import mk.ripp.peer.seeder.Seeder;
import mk.ripp.rip.RipCreator;
import mk.ripp.store.DownloadingRipStore;
import mk.ripp.store.SeedingRipStore;
import mk.ripp.tracker.TrackerClient;
import mk.ripp.tracker.TrackerSocket;

import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;
import java.util.UUID;

public class Main {
    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("--inspect-download")) {
            HandoffWindow.inspect(args[1]);
            return;
        }
        if (args.length > 0 && args[0].regionMatches(true, 0, "ripp:", 0, 5)) {
            HandoffWindow.open(args);
            return;
        }
        boolean cli = args.length > 0 && args[0].equals("--cli");
        if (!cli && !Boolean.getBoolean("ripp.cli") &&
                (args.length == 0 || args[0].equalsIgnoreCase("seed") || Boolean.getBoolean("ripp.desktop"))) {
            HandoffWindow.openSeeder();
            return;
        }
        Path desktop = Path.of(System.getProperty("user.home"), "Desktop");
        Scanner in = new Scanner(System.in);
        int command = cli ? 1 : 0;
        if (args.length > command) {
            run(args[command], desktop, in);
            return;
        }
        while (true) {
            System.out.println("1 seed");
            System.out.println("2 download");
            System.out.println("3 quit");
            System.out.print("> ");
            String choice = in.nextLine().trim();
            if (choice.equals("3") || choice.equalsIgnoreCase("quit")) {
                return;
            }
            run(choice, desktop, in);
        }
    }

    private static void run(String choice, Path desktop, Scanner in) throws Exception {
        var env = DemoEnvironment.load("RIPP_CLIENT_SEED_DIR");
        URI tracker = DemoEnvironment.tracker(env);
        if (choice.equals("1") || choice.equalsIgnoreCase("seed")) {
            String seedDirectory = env.get("RIPP_CLIENT_SEED_DIR");
            Path downloads = seedDirectory == null || seedDirectory.isBlank()
                    ? Path.of(System.getProperty("user.home"), "Downloads")
                    : Path.of(seedDirectory);
            seed(downloads, tracker, in);
        } else if (choice.equals("2") || choice.equalsIgnoreCase("download")) {
            download(desktop, tracker, in);
        } else {
            System.out.println("Choose 1 or 2");
        }
    }

    private static void seed(Path downloads, URI tracker, Scanner in) throws Exception {
        List<Path> files = files(downloads);
        if (files.isEmpty()) {
            System.out.println("No files in " + downloads);
            return;
        }
        for (int i = 0; i < files.size(); i++) {
            System.out.println(i + " " + files.get(i).getFileName());
        }
        System.out.print("file number> ");
        int index = Integer.parseInt(in.nextLine().trim());
        Path file = files.get(index);
        String ripName;
        while (true) {
            System.out.print("Rip name (optional)> ");
            if (!in.hasNextLine()) return;
            try {
                ripName = RipCreator.validateRipName(in.nextLine());
                break;
            } catch (IllegalArgumentException e) {
                System.out.println(e.getMessage());
            }
        }

        var splitter = new FileSplitter();
        var metadata = splitter.createMetadata(file);
        UUID ripId;
        try (var seeding = new SeedingRipStore(Path.of("data", "seeder.db"));
             var client = new TrackerClient(tracker)) {
            ripId = new RipCreator(splitter, client, seeding).create(file, metadata, ripName);
        }
        System.out.println("Rip ID " + ripId);
        serve(tracker, ripId, file, metadata, in);
    }

    private static void serve(URI tracker, UUID ripId, Path file, FileMetadata metadata, Scanner in) throws Exception {
        var source = new SeedingRipStore.SeededRip(ripId, file, metadata.getChunkSize());
        try (var rtc = new Rtc();
             var seeder = new Seeder(new RipDataSource(source, metadata));
             var socket = new TrackerSocket(tracker)) {
            new PeerAcceptor(socket, rtc, peer -> {
                System.out.println("Peer " + peer.peerId() + " connected for " + peer.ripId());
                seeder.serve(peer);
            });
            socket.connect();
            socket.announce(List.of(ripId));
            System.out.println("Seeding " + file.getFileName() + ". Press enter to stop.");
            in.nextLine();
        }
    }

    private static void download(Path desktop, URI tracker, Scanner in) throws Exception {
        System.out.print("rip id> ");
        UUID ripId = UUID.fromString(in.nextLine().trim());

        DownloadingRipStore.Download completed;
        try (var rtc = new Rtc();
             var seeding = new SeedingRipStore(Path.of("data", "downloader-seeding.db"));
             var downloads = new DownloadingRipStore(Path.of("data", "downloads.db"));
             var lockChannel = FileChannel.open(Path.of("data", ripId + ".lock"),
                     StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = lockChannel.tryLock();
             var client = new TrackerClient(tracker);
             var session = new DownloadSession(tracker, rtc, downloads, seeding)) {
            if (lock == null) {
                System.out.println("This rip already has an active download.");
                return;
            }
            var metadata = client.metadata(ripId);
            var downloader = session.connect();
            var partial = downloads.find(ripId).orElse(null);
            if (partial != null) {
                System.out.println("Resuming " + partial.file());
                completed = downloader.download(ripId, desktop, metadata.getFileName(), metadata);
            } else {
                while (true) {
                    System.out.print("Save as [" + metadata.getFileName() + "]> ");
                    if (!in.hasNextLine()) return;
                    String input = in.nextLine();
                    String fileName = input.isEmpty() ? metadata.getFileName() : input;
                    if (!DownloadFileName.isValid(fileName)) {
                        System.out.println("Enter a valid filename without a folder path.");
                        continue;
                    }
                    try {
                        completed = downloader.download(ripId, desktop, fileName, metadata);
                        break;
                    } catch (FileAlreadyExistsException e) {
                        System.out.println("A file already exists at " + e.getFile() + ". Choose another filename.");
                    }
                }
            }
        }
        System.out.println("Finished " + ripId);
        System.out.println("Saved to " + completed.file());
        serve(tracker, ripId, completed.file(), completed.metadata(), in);
    }

    private static List<Path> files(Path desktop) throws Exception {
        List<Path> files = new ArrayList<>();
        try (var listing = Files.list(desktop)) {
            listing.filter(Files::isRegularFile).sorted().forEach(files::add);
        }
        return files;
    }
}
