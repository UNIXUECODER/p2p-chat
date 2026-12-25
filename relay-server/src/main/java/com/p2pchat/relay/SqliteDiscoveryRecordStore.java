package com.p2pchat.relay;

import com.p2pchat.storage.MigrationRunner;
import com.p2pchat.storage.SqliteDatabase;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * SQLite-backed {@link DiscoveryRecordStore} using its own dedicated {@code relay-discovery.sqlite}
 * database so it never contends with {@link SqliteRelaySpool}'s raw JDBC connection.
 */
public final class SqliteDiscoveryRecordStore implements DiscoveryRecordStore {

    public static final String DB_FILE_NAME = "relay-discovery.sqlite";
    public static final List<String> DISCOVERY_MIGRATION_SCRIPTS = List.of(
            "V001__discovery_records.sql"
    );

    private final SqliteDatabase database;

    public SqliteDiscoveryRecordStore(SqliteDatabase database) {
        this.database = Objects.requireNonNull(database, "database must not be null");
    }

    public static SqliteDatabase openDatabase(Path baseDir) {
        MigrationRunner migrations = new MigrationRunner("/db/discovery-migration/", DISCOVERY_MIGRATION_SCRIPTS);
        return SqliteDatabase.openOrCreate(baseDir, DB_FILE_NAME, migrations);
    }

    @Override
    public List<PersistedRecord> loadActive(long nowMillis) {
        String sql = "SELECT peer_id, payload, expires_at, sequence, handle "
                + "FROM discovery_records WHERE expires_at > ? ORDER BY expires_at DESC";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement ps = lease.connection().prepareStatement(sql)) {
            ps.setLong(1, nowMillis);
            try (ResultSet rs = ps.executeQuery()) {
                List<PersistedRecord> results = new ArrayList<>();
                while (rs.next()) {
                    results.add(new PersistedRecord(
                            rs.getString("peer_id"),
                            rs.getBytes("payload"),
                            rs.getLong("expires_at"),
                            rs.getLong("sequence"),
                            rs.getString("handle")));
                }
                return results;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Discovery SQLite operation failed", e);
        }
    }

    @Override
    public void upsert(PersistedRecord record, String evictedPeerId) {
        Objects.requireNonNull(record, "record must not be null");
        String deleteSql = "DELETE FROM discovery_records WHERE peer_id = ?";
        String upsertSql = "INSERT INTO discovery_records (peer_id, payload, expires_at, sequence, handle) "
                + "VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT(peer_id) DO UPDATE SET "
                + "payload = excluded.payload, "
                + "expires_at = excluded.expires_at, "
                + "sequence = excluded.sequence, "
                + "handle = excluded.handle";
        database.inTransaction(() -> {
            try (SqliteDatabase.Lease lease = database.lease()) {
                if (evictedPeerId != null && !evictedPeerId.equals(record.peerId())) {
                    try (PreparedStatement deletePs = lease.connection().prepareStatement(deleteSql)) {
                        deletePs.setString(1, evictedPeerId);
                        deletePs.executeUpdate();
                    }
                }
                try (PreparedStatement upsertPs = lease.connection().prepareStatement(upsertSql)) {
                    upsertPs.setString(1, record.peerId());
                    upsertPs.setBytes(2, record.payload());
                    upsertPs.setLong(3, record.expiresAtMillis());
                    upsertPs.setLong(4, record.sequence());
                    if (record.handle() != null) {
                        upsertPs.setString(5, record.handle());
                    } else {
                        upsertPs.setNull(5, Types.VARCHAR);
                    }
                    upsertPs.executeUpdate();
                }
                return null;
            } catch (SQLException e) {
                throw new IllegalStateException("Discovery SQLite operation failed", e);
            }
        });
    }

    @Override
    public void delete(String peerId) {
        String sql = "DELETE FROM discovery_records WHERE peer_id = ?";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement ps = lease.connection().prepareStatement(sql)) {
            ps.setString(1, peerId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Discovery SQLite operation failed", e);
        }
    }

    @Override
    public int deleteExpired(long nowMillis) {
        String sql = "DELETE FROM discovery_records WHERE expires_at <= ?";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement ps = lease.connection().prepareStatement(sql)) {
            ps.setLong(1, nowMillis);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Discovery SQLite operation failed", e);
        }
    }
}
