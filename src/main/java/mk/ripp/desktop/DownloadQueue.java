package mk.ripp.desktop;

import mk.ripp.config.ClientPaths;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class DownloadQueue implements AutoCloseable {
    private final Connection db;

    DownloadQueue() throws IOException, SQLException {
        Path root = ClientPaths.stateRoot();
        Files.createDirectories(root);
        db = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("download-queue.db").toAbsolutePath());
        try (var statement = db.createStatement()) {
            statement.execute("PRAGMA busy_timeout=5000");
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS queue (
                        tracker TEXT NOT NULL,
                        rip_id TEXT NOT NULL,
                        storage_key TEXT NOT NULL,
                        destination TEXT NOT NULL,
                        paused INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY (tracker, rip_id)
                    )
                    """);
        } catch (SQLException e) {
            db.close();
            throw e;
        }
    }

    synchronized List<Job> load() throws SQLException {
        try (var statement = db.createStatement();
             var rows = statement.executeQuery("SELECT * FROM queue ORDER BY rowid")) {
            List<Job> jobs = new ArrayList<>();
            while (rows.next()) {
                jobs.add(new Job(new Key(URI.create(rows.getString("tracker")), UUID.fromString(rows.getString("rip_id"))),
                        rows.getString("storage_key"), Path.of(rows.getString("destination")), rows.getBoolean("paused")));
            }
            return jobs;
        }
    }

    synchronized void add(Job job) throws SQLException {
        try (var statement = db.prepareStatement("""
                INSERT INTO queue (tracker, rip_id, storage_key, destination, paused) VALUES (?, ?, ?, ?, ?)
                """)) {
            statement.setString(1, job.key().tracker().toASCIIString());
            statement.setString(2, job.key().id().toString());
            statement.setString(3, job.storageKey());
            statement.setString(4, job.destination().toString());
            statement.setBoolean(5, job.paused());
            statement.executeUpdate();
        }
    }

    synchronized void pause(Key key, boolean paused) throws SQLException {
        try (var statement = db.prepareStatement("UPDATE queue SET paused = ? WHERE tracker = ? AND rip_id = ?")) {
            statement.setBoolean(1, paused);
            statement.setString(2, key.tracker().toASCIIString());
            statement.setString(3, key.id().toString());
            statement.executeUpdate();
        }
    }

    synchronized void remove(Key key) throws SQLException {
        try (var statement = db.prepareStatement("DELETE FROM queue WHERE tracker = ? AND rip_id = ?")) {
            statement.setString(1, key.tracker().toASCIIString());
            statement.setString(2, key.id().toString());
            statement.executeUpdate();
        }
    }

    @Override
    public synchronized void close() throws SQLException {
        db.close();
    }

    record Key(URI tracker, UUID id) {}
    record Job(Key key, String storageKey, Path destination, boolean paused) {}
}
