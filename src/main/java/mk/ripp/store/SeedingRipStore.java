package mk.ripp.store;

import mk.ripp.config.ClientPaths;
import mk.ripp.file.model.FileChunkHash;
import mk.ripp.file.model.FileMetadata;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

public final class SeedingRipStore implements AutoCloseable {
    public static final int HASH_LENGTH = 32;

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS rips (
                tracker_host  TEXT    NOT NULL,
                id            TEXT    NOT NULL,
                file_path     TEXT    NOT NULL,
                file_name     TEXT    NOT NULL,
                file_size     INTEGER NOT NULL,
                chunk_size    INTEGER NOT NULL,
                chunk_hashes  BLOB    NOT NULL,
                PRIMARY KEY (tracker_host, id)
            )
            """;

    private final Connection connection;
    private final String trackerHost;

    public SeedingRipStore(URI tracker) {
        trackerHost = trackerUri(tracker).toASCIIString();
        connection = openDatabase();
    }

    private static Connection openDatabase() {
        Path dbFile = ClientPaths.stateRoot().resolve("seeding.db");
        try {
            Files.createDirectories(dbFile.getParent());
            Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA busy_timeout=5000");
                statement.execute("PRAGMA journal_mode=WAL");
                statement.execute(CREATE_TABLE);
                return connection;
            } catch (SQLException e) {
                connection.close();
                throw e;
            }
        } catch (Exception e) {
            throw new IllegalStateException("Could not open rip database " + dbFile, e);
        }
    }

    public static URI trackerUri(URI tracker) {
        String scheme = tracker.getScheme();
        String host = tracker.getHost();
        if (scheme == null || host == null
                || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))
                || tracker.getPort() == 0 || tracker.getPort() > 65535
                || tracker.getRawUserInfo() != null || tracker.getRawQuery() != null
                || tracker.getRawFragment() != null) {
            throw new IllegalArgumentException("Expected a tracker HTTP or HTTPS base URL");
        }
        scheme = scheme.toLowerCase(Locale.ROOT);
        int port = tracker.getPort();
        String authority = host.toLowerCase(Locale.ROOT);
        if (port != -1 && port != (scheme.equals("https") ? 443 : 80)) {
            authority += ":" + port;
        }
        String path = URI.create(tracker.toASCIIString()).getRawPath();
        return URI.create(scheme + "://" + authority + path + (path.endsWith("/") ? "" : "/"));
    }

    public static List<URI> trackers() {
        try (var connection = openDatabase();
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT DISTINCT tracker_host FROM rips ORDER BY tracker_host")) {
            List<URI> trackers = new ArrayList<>();
            while (rows.next()) {
                trackers.add(URI.create(rows.getString(1)));
            }
            return trackers;
        } catch (SQLException e) {
            throw new IllegalStateException("Could not list seeding trackers", e);
        }
    }

    public synchronized List<StoredRip> rips() {
        String sql = """
                SELECT id, file_path, file_name, file_size, chunk_size, chunk_hashes
                FROM rips WHERE tracker_host = ? ORDER BY rowid
                """;
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, trackerHost);
            try (var rows = statement.executeQuery()) {
                List<StoredRip> rips = new ArrayList<>();
                while (rows.next()) {
                    byte[] packed = rows.getBytes("chunk_hashes");
                    List<FileChunkHash> hashes = new ArrayList<>();
                    for (int i = 0; i < packed.length; i += HASH_LENGTH) {
                        hashes.add(new FileChunkHash(java.util.Arrays.copyOfRange(packed, i, i + HASH_LENGTH)));
                    }
                    var metadata = new FileMetadata(rows.getString("file_name"), rows.getLong("file_size"),
                            rows.getInt("chunk_size"), hashes);
                    var source = new SeededRip(UUID.fromString(rows.getString("id")),
                            Path.of(rows.getString("file_path")), metadata.getChunkSize());
                    rips.add(new StoredRip(source, metadata));
                }
                return rips;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not list stored rips for " + trackerHost, e);
        }
    }

    public synchronized void insert(UUID id, Path file, FileMetadata metadata) {
        write(id, file, metadata, "");
    }

    public synchronized void save(UUID id, Path file, FileMetadata metadata) {
        write(id, file, metadata, """
                ON CONFLICT (tracker_host, id) DO UPDATE SET file_path = excluded.file_path, file_name = excluded.file_name,
                    file_size = excluded.file_size, chunk_size = excluded.chunk_size, chunk_hashes = excluded.chunk_hashes
                """);
    }

    private void write(UUID id, Path file, FileMetadata metadata, String onConflict) {
        String sql = """
                INSERT INTO rips (tracker_host, id, file_path, file_name, file_size, chunk_size, chunk_hashes)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """ + onConflict;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, trackerHost);
            statement.setString(2, id.toString());
            statement.setString(3, file.toAbsolutePath().toString());
            statement.setString(4, metadata.getFileName());
            statement.setLong(5, metadata.getFileSize());
            statement.setInt(6, metadata.getChunkSize());
            statement.setBytes(7, pack(metadata.getChunkHashes()));
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not insert rip " + id, e);
        }
    }

    public synchronized Optional<SeededRip> find(UUID id) {
        String sql = "SELECT file_path, chunk_size FROM rips WHERE tracker_host = ? AND id = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, trackerHost);
            statement.setString(2, id.toString());
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    return Optional.empty();
                }
                return Optional.of(new SeededRip(
                        id,
                        Path.of(row.getString("file_path")),
                        row.getInt("chunk_size")
                ));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not read rip " + id, e);
        }
    }

    public synchronized List<UUID> ids() {
        String sql = "SELECT id FROM rips WHERE tracker_host = ? ORDER BY rowid";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, trackerHost);
            List<UUID> ids = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    ids.add(UUID.fromString(rows.getString("id")));
                }
            }
            return ids;
        } catch (SQLException e) {
            throw new IllegalStateException("Could not list rips", e);
        }
    }

    public synchronized boolean remove(UUID id) {
        try (var statement = connection.prepareStatement("DELETE FROM rips WHERE tracker_host = ? AND id = ?")) {
            statement.setString(1, trackerHost);
            statement.setString(2, id.toString());
            return statement.executeUpdate() != 0;
        } catch (SQLException e) {
            throw new IllegalStateException("Could not remove seed " + id, e);
        }
    }

    @Override
    public synchronized void close() {
        try {
            connection.close();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not close rip database", e);
        }
    }

    public record SeededRip(UUID id, Path file, int chunkSize) {}

    public record StoredRip(SeededRip source, FileMetadata metadata) {}

    private static byte[] pack(List<FileChunkHash> hashes) {
        byte[] packed = new byte[hashes.size() * HASH_LENGTH];
        for (int i = 0; i < hashes.size(); i++) {
            byte[] hash = hashes.get(i).getBytes();
            if (hash.length != HASH_LENGTH) {
                throw new IllegalArgumentException("Chunk hash " + i + " must be " + HASH_LENGTH + " bytes");
            }
            System.arraycopy(hash, 0, packed, i * HASH_LENGTH, HASH_LENGTH);
        }
        return packed;
    }
}
