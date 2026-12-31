package com.p2pchat.storage;

import com.p2pchat.model.DeviceId;
import com.p2pchat.model.PeerId;
import com.p2pchat.storage.model.BlockedPeer;
import com.p2pchat.storage.model.Contact;
import com.p2pchat.storage.model.Conversation;
import com.p2pchat.storage.model.ConversationType;
import com.p2pchat.storage.model.DeliveryState;
import com.p2pchat.storage.model.FileTransfer;
import com.p2pchat.storage.model.Message;
import com.p2pchat.storage.model.MessageHistoryPage;
import com.p2pchat.storage.model.OutboxEntry;
import com.p2pchat.storage.model.Pagination;
import com.p2pchat.storage.model.PeerRoute;
import com.p2pchat.storage.model.TransferState;

import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** SQLite-backed {@link StorageService}. See that interface's Javadoc for what is and isn't in scope for M3d. */
public final class SqliteStorageService implements StorageService {

    private final SqliteDatabase database;

    public SqliteStorageService(SqliteDatabase database) {
        this.database = database;
    }

    @Override
    public void saveMessage(Message message) {
        String sql = "INSERT INTO messages " +
                "(message_id, conversation_id, sender_peer_id, sender_device_id, hlc_timestamp, " +
                " content_type, plaintext_cache, delivery_state, created_at, reply_to_message_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        runUpdate(sql, statement -> {
            statement.setString(1, message.messageId());
            statement.setString(2, message.conversationId());
            statement.setString(3, message.senderPeerId().value());
            statement.setString(4, message.senderDeviceId().value());
            statement.setString(5, message.hlcTimestamp());
            statement.setString(6, message.contentType());
            statement.setString(7, textOrNull(message.plaintext()));
            statement.setString(8, message.state().name());
            statement.setLong(9, message.createdAt());
            statement.setString(10, message.replyToMessageId());
        });
    }

    @Override
    public List<Message> queryMessages(String conversationId, Pagination page) {
        String cursor = (page != null) ? page.cursor() : null;
        boolean hasCursor = cursor != null && !cursor.isBlank();
        int limit = (page != null && page.limit() > 0) ? page.limit() : 50;

        String sql = hasCursor
                ? "SELECT message_id, conversation_id, sender_peer_id, sender_device_id, hlc_timestamp, " +
                  "       content_type, plaintext_cache, delivery_state, created_at, reply_to_message_id " +
                  "FROM messages WHERE conversation_id = ? AND hlc_timestamp > ? " +
                  "ORDER BY hlc_timestamp ASC LIMIT ?"
                : "SELECT message_id, conversation_id, sender_peer_id, sender_device_id, hlc_timestamp, " +
                  "       content_type, plaintext_cache, delivery_state, created_at, reply_to_message_id " +
                  "FROM messages WHERE conversation_id = ? " +
                  "ORDER BY hlc_timestamp ASC LIMIT ?";

        List<Message> results = new ArrayList<>();
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, conversationId);
            if (hasCursor) {
                statement.setString(2, cursor);
                statement.setInt(3, limit);
            } else {
                statement.setInt(2, limit);
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    results.add(mapMessage(resultSet));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query messages for conversation " + conversationId, e);
        }
        return results;
    }

    @Override
    public MessageHistoryPage queryMessagesBefore(String conversationId, String beforeHlcTimestamp, int limit) {
        int effectiveLimit = limit > 0 ? limit : 50;
        boolean hasBefore = beforeHlcTimestamp != null && !beforeHlcTimestamp.isBlank();
        String sql = hasBefore
                ? "SELECT message_id, conversation_id, sender_peer_id, sender_device_id, hlc_timestamp, " +
                  "       content_type, plaintext_cache, delivery_state, created_at, reply_to_message_id " +
                  "FROM messages WHERE conversation_id = ? AND hlc_timestamp < ? " +
                  "ORDER BY hlc_timestamp DESC LIMIT ?"
                : "SELECT message_id, conversation_id, sender_peer_id, sender_device_id, hlc_timestamp, " +
                  "       content_type, plaintext_cache, delivery_state, created_at, reply_to_message_id " +
                  "FROM messages WHERE conversation_id = ? " +
                  "ORDER BY hlc_timestamp DESC LIMIT ?";

        List<Message> rows = new ArrayList<>();
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, conversationId);
            if (hasBefore) {
                statement.setString(2, beforeHlcTimestamp);
                statement.setInt(3, effectiveLimit + 1);
            } else {
                statement.setInt(2, effectiveLimit + 1);
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    rows.add(mapMessage(resultSet));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query reverse history for conversation " + conversationId, e);
        }

        boolean hasMore = rows.size() > effectiveLimit;
        if (hasMore) {
            rows = new ArrayList<>(rows.subList(0, effectiveLimit));
        }
        Collections.reverse(rows);
        String nextBefore = hasMore && !rows.isEmpty() ? rows.get(0).hlcTimestamp() : null;
        return new MessageHistoryPage(rows, nextBefore);
    }

    @Override
    public void saveContact(Contact contact) {
        String sql = "INSERT INTO contacts (peer_id, display_name, verified, added_at, handle) VALUES (?, ?, ?, ?, ?)";
        runUpdate(sql, statement -> {
            statement.setString(1, contact.peerId().value());
            statement.setString(2, contact.displayName());
            statement.setInt(3, contact.verified() ? 1 : 0);
            statement.setLong(4, contact.addedAt());
            statement.setString(5, contact.handle());
        });
    }

    @Override
    public boolean setContactVerified(PeerId peerId, boolean verified) {
        String sql = "UPDATE contacts SET verified = ? WHERE peer_id = ?";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setInt(1, verified ? 1 : 0);
            statement.setString(2, peerId.value());
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to update contact verification for " + peerId, e);
        }
    }

    @Override
    public void setContactAccepted(PeerId peerId, boolean accepted) {
        runUpdate("UPDATE contacts SET accepted = ? WHERE peer_id = ?", statement -> {
            statement.setInt(1, accepted ? 1 : 0);
            statement.setString(2, peerId.value());
        });
    }

    @Override
    public boolean isContactAccepted(PeerId peerId) {
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(
                     "SELECT accepted FROM contacts WHERE peer_id = ?")) {
            statement.setString(1, peerId.value());
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read contact acceptance for " + peerId, e);
        }
    }

    @Override
    public void updateContactDisplayName(PeerId peerId, String displayName) {
        if (displayName == null || displayName.isBlank()) {
            return;
        }
        String sql = "UPDATE contacts SET display_name = ? WHERE peer_id = ?";
        runUpdate(sql, statement -> {
            statement.setString(1, displayName);
            statement.setString(2, peerId.value());
        });
    }

    @Override
    public void updateContactHandle(PeerId peerId, String handle) {
        String normalized = (handle == null || handle.isBlank()) ? null : handle.trim();
        String sql = "UPDATE contacts SET handle = ? WHERE peer_id = ?";
        runUpdate(sql, statement -> {
            statement.setString(1, normalized);
            statement.setString(2, peerId.value());
        });
    }

    @Override
    public void saveFileMetadata(FileTransfer transfer) {
        String sql = "INSERT OR IGNORE INTO file_transfers " +
                "(transfer_id, conversation_id, file_name, file_size, file_hash, chunk_size, total_chunks, " +
                " state, local_path, created_at, direction, peer_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        runUpdate(sql, statement -> {
            statement.setString(1, transfer.transferId());
            statement.setString(2, transfer.conversationId());
            statement.setString(3, transfer.fileName());
            statement.setLong(4, transfer.fileSize());
            statement.setString(5, transfer.fileHash());
            statement.setInt(6, transfer.chunkSize());
            statement.setInt(7, transfer.totalChunks());
            statement.setString(8, transfer.state().name());
            statement.setString(9, transfer.localPath());
            statement.setLong(10, transfer.createdAt());
            statement.setString(11, transfer.direction());
            statement.setString(12, transfer.peerId() != null ? transfer.peerId().value() : null);
        });
    }

    @Override
    public void updateTransferLocalPath(String transferId, String localPath) {
        String sql = "UPDATE file_transfers SET local_path = ? WHERE transfer_id = ?";
        runUpdate(sql, statement -> {
            statement.setString(1, localPath);
            statement.setString(2, transferId);
        });
    }

    @Override
    public FileTransfer getFileTransfer(String transferId) {
        String sql = "SELECT transfer_id, conversation_id, file_name, file_size, file_hash, chunk_size, " +
                "total_chunks, state, local_path, created_at, direction, peer_id " +
                "FROM file_transfers WHERE transfer_id = ?";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, transferId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? mapFileTransfer(rs) : null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to load file transfer " + transferId, e);
        }
    }

    @Override
    public List<FileTransfer> listFileTransfers(String conversationId) {
        boolean filterConv = conversationId != null && !conversationId.isBlank();
        String sql = filterConv
                ? "SELECT transfer_id, conversation_id, file_name, file_size, file_hash, chunk_size, " +
                  "total_chunks, state, local_path, created_at, direction, peer_id " +
                  "FROM file_transfers WHERE conversation_id = ? ORDER BY created_at ASC, transfer_id ASC"
                : "SELECT transfer_id, conversation_id, file_name, file_size, file_hash, chunk_size, " +
                  "total_chunks, state, local_path, created_at, direction, peer_id " +
                  "FROM file_transfers ORDER BY created_at ASC, transfer_id ASC";
        List<FileTransfer> results = new ArrayList<>();
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            if (filterConv) {
                statement.setString(1, conversationId);
            }
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    results.add(mapFileTransfer(rs));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list file transfers", e);
        }
        return results;
    }

    private static FileTransfer mapFileTransfer(ResultSet rs) throws SQLException {
        String peerStr = rs.getString("peer_id");
        return new FileTransfer(
                rs.getString("transfer_id"),
                rs.getString("conversation_id"),
                rs.getString("file_name"),
                rs.getLong("file_size"),
                rs.getString("file_hash"),
                rs.getInt("chunk_size"),
                rs.getInt("total_chunks"),
                TransferState.valueOf(rs.getString("state")),
                rs.getString("local_path"),
                rs.getLong("created_at"),
                rs.getString("direction"),
                peerStr != null && !peerStr.isBlank() ? PeerId.of(peerStr) : null);
    }

    @Override
    public void updateTransferState(String transferId, TransferState newState) {
        boolean finished = newState == TransferState.COMPLETED || newState == TransferState.CANCELLED;
        String sql = "UPDATE file_transfers SET state = ?, file_key = CASE WHEN ? = 1 THEN NULL ELSE file_key END " +
                "WHERE transfer_id = ?";
        runUpdate(sql, statement -> {
            statement.setString(1, newState.name());
            statement.setInt(2, finished ? 1 : 0);
            statement.setString(3, transferId);
        });
    }

    @Override
    public void saveTransferKey(String transferId, byte[] fileKey, String peerAddress) {
        String sql = "UPDATE file_transfers SET file_key = ?, peer_address = ? " +
                "WHERE transfer_id = ? AND state NOT IN ('COMPLETED', 'CANCELLED')";
        runUpdate(sql, statement -> {
            statement.setBytes(1, fileKey);
            statement.setString(2, peerAddress);
            statement.setString(3, transferId);
        });
    }

    @Override
    public List<com.p2pchat.storage.model.ResumableTransfer> resumableTransfers() {
        String sql = "SELECT transfer_id, conversation_id, file_name, file_size, file_hash, chunk_size, " +
                "total_chunks, state, local_path, created_at, direction, peer_id, file_key, peer_address " +
                "FROM file_transfers WHERE file_key IS NOT NULL AND state NOT IN ('COMPLETED', 'CANCELLED') " +
                "ORDER BY created_at ASC, transfer_id ASC";
        List<com.p2pchat.storage.model.ResumableTransfer> results = new ArrayList<>();
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                results.add(new com.p2pchat.storage.model.ResumableTransfer(
                        mapFileTransfer(rs), rs.getBytes("file_key"), rs.getString("peer_address")));
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list resumable transfers", e);
        }
        return results;
    }

    @Override
    public TransferState getTransferState(String transferId) {
        String sql = "SELECT state FROM file_transfers WHERE transfer_id = ?";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, transferId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? TransferState.valueOf(resultSet.getString("state")) : null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to get transfer state for " + transferId, e);
        }
    }

    @Override
    public void resetChunkState(String transferId) {
        runInTransaction(() -> {
            String sqlChunks = "DELETE FROM file_chunk_state WHERE transfer_id = ?";
            runUpdate(sqlChunks, statement -> statement.setString(1, transferId));
            String sqlTransfer = "UPDATE file_transfers SET state = ? WHERE transfer_id = ?";
            runUpdate(sqlTransfer, statement -> {
                statement.setString(1, TransferState.OFFERED.name());
                statement.setString(2, transferId);
            });
            return null;
        });
    }

    @Override
    public void saveConversation(Conversation conversation) {
        // INSERT OR IGNORE, same reasoning as saveFileMetadata: messages has a foreign key on
        // conversations(conversation_id) (see V001__init.sql), so saveMessage requires this row
        // to exist first. Callers (e.g. a 1:1 send path) must be free to call this before every
        // saveMessage without checking existence themselves — a plain insert would throw on the
        // second message to the same conversation.
        String sql = "INSERT OR IGNORE INTO conversations (conversation_id, type, name, created_at) VALUES (?, ?, ?, ?)";
        runUpdate(sql, statement -> {
            statement.setString(1, conversation.conversationId());
            statement.setString(2, conversation.type().name());
            statement.setString(3, conversation.name());
            statement.setLong(4, conversation.createdAt());
        });
    }

    @Override
    public void markChunkReceived(String transferId, int chunkIndex) {
        String sql = "INSERT OR IGNORE INTO file_chunk_state (transfer_id, chunk_index, received) VALUES (?, ?, 1)";
        runUpdate(sql, statement -> {
            statement.setString(1, transferId);
            statement.setInt(2, chunkIndex);
        });
    }

    @Override
    public List<Integer> missingChunks(String transferId, int totalChunks) {
        Set<Integer> received = new HashSet<>();
        String sql = "SELECT chunk_index FROM file_chunk_state WHERE transfer_id = ? AND received = 1";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, transferId);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    received.add(resultSet.getInt("chunk_index"));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query received chunks for transfer " + transferId, e);
        }

        List<Integer> missing = new ArrayList<>();
        for (int i = 0; i < totalChunks; i++) {
            if (!received.contains(i)) {
                missing.add(i);
            }
        }
        return missing;
    }

    @Override
    public int countReceivedChunks(String transferId) {
        String sql = "SELECT COUNT(*) FROM file_chunk_state WHERE transfer_id = ? AND received = 1";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, transferId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getInt(1) : 0;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to count received chunks for transfer " + transferId, e);
        }
    }

    @Override
    public boolean hasMessage(String messageId) {
        String sql = "SELECT 1 FROM messages WHERE message_id = ? LIMIT 1";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, messageId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to check for existing message " + messageId, e);
        }
    }

    /**
     * SQL expression mapping {@code delivery_state} to {@link DeliveryState#rank()}, built from
     * the enum itself so the Java ranks and the SQL ranks can never disagree. A NULL or unknown
     * stored value ranks {@code -1}, i.e. below everything, so it can always be advanced.
     */
    private static final String RANK_SQL = buildRankSql();

    private static String buildRankSql() {
        StringBuilder sql = new StringBuilder("CASE delivery_state");
        for (DeliveryState state : DeliveryState.values()) {
            sql.append(" WHEN '").append(state.name()).append("' THEN ").append(state.rank());
        }
        return sql.append(" ELSE -1 END").toString();
    }

    @Override
    public boolean updateDeliveryState(String messageId, DeliveryState newState) {
        String sql = "UPDATE messages SET delivery_state = ? WHERE message_id = ? AND " + RANK_SQL + " < ?";
        return database.inTransaction(() -> {
            try (SqliteDatabase.Lease lease = database.lease();
                 PreparedStatement statement = lease.connection().prepareStatement(sql)) {
                statement.setString(1, newState.name());
                statement.setString(2, messageId);
                statement.setInt(3, newState.rank());
                boolean updated = statement.executeUpdate() > 0;
                if (newState == DeliveryState.DELIVERED || newState == DeliveryState.READ) {
                    deleteOutboxEntry(messageId);
                }
                return updated;
            } catch (SQLException e) {
                throw new RuntimeException("Storage write failed: " + e.getMessage(), e);
            }
        });
    }

    @Override
    public boolean expireUnconfirmed(String messageId) {
        String sql = "UPDATE messages SET delivery_state = ? WHERE message_id = ? AND delivery_state = ?";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, DeliveryState.FAILED.name());
            statement.setString(2, messageId);
            statement.setString(3, DeliveryState.SENT.name());
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Storage write failed: " + e.getMessage(), e);
        }
    }

    @Override
    public int cancelStaleOfferedTransfers(long createdBeforeEpochMs) {
        String sql = "UPDATE file_transfers SET state = ?, file_key = NULL WHERE state = ? AND created_at < ?";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, TransferState.CANCELLED.name());
            statement.setString(2, TransferState.OFFERED.name());
            statement.setLong(3, createdBeforeEpochMs);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Storage write failed: " + e.getMessage(), e);
        }
    }

    @Override
    public Message getMessage(String messageId) {
        String sql = "SELECT message_id, conversation_id, sender_peer_id, sender_device_id, hlc_timestamp, " +
                "content_type, plaintext_cache, delivery_state, created_at, reply_to_message_id " +
                "FROM messages WHERE message_id = ?";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, messageId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? mapMessage(resultSet) : null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to load message " + messageId, e);
        }
    }

    @Override
    public List<String> markMessagesReadUpTo(String conversationId, PeerId senderPeerId, String readUpToHlcTimestamp) {
        // sender_peer_id = ? restricts this to THIS node's own outgoing messages in the
        // conversation — see this method's own Javadoc on StorageService for why that's not
        // optional. READ is the highest rank, so "not already READ" is exactly "rank < READ".
        // Select-then-update inside one transaction so the returned ids are exactly the rows
        // this call changed, even with another thread writing concurrently.
        String where = "WHERE conversation_id = ? AND sender_peer_id = ? AND hlc_timestamp <= ? AND delivery_state IS NOT ?";
        return database.inTransaction(() -> {
            List<String> changed = new ArrayList<>();
            try (SqliteDatabase.Lease lease = database.lease();
                 PreparedStatement select = lease.connection().prepareStatement(
                         "SELECT message_id FROM messages " + where + " ORDER BY hlc_timestamp ASC")) {
                bindReadWatermark(select, conversationId, senderPeerId, readUpToHlcTimestamp);
                try (ResultSet resultSet = select.executeQuery()) {
                    while (resultSet.next()) {
                        changed.add(resultSet.getString(1));
                    }
                }
                if (!changed.isEmpty()) {
                    try (PreparedStatement update = lease.connection().prepareStatement(
                            "UPDATE messages SET delivery_state = '" + DeliveryState.READ.name() + "' " + where)) {
                        bindReadWatermark(update, conversationId, senderPeerId, readUpToHlcTimestamp);
                        update.executeUpdate();
                    }
                    for (String id : changed) {
                        deleteOutboxEntry(id);
                    }
                }
            } catch (SQLException e) {
                throw new RuntimeException("Storage write failed: " + e.getMessage(), e);
            }
            return changed;
        });
    }

    private static void bindReadWatermark(PreparedStatement statement, String conversationId,
                                          PeerId senderPeerId, String readUpToHlcTimestamp) throws SQLException {
        statement.setString(1, conversationId);
        statement.setString(2, senderPeerId.value());
        statement.setString(3, readUpToHlcTimestamp);
        statement.setString(4, DeliveryState.READ.name());
    }

    @Override
    public List<Conversation> listConversations() {
        List<Conversation> conversations = new ArrayList<>();
        Map<String, String> latestHlcByConversation = new HashMap<>();
        try (SqliteDatabase.Lease lease = database.lease()) {
            try (PreparedStatement statement = lease.connection().prepareStatement(
                    "SELECT conversation_id, type, name, created_at FROM conversations");
                 ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    conversations.add(mapConversation(resultSet));
                }
            }
            try (PreparedStatement statement = lease.connection().prepareStatement(
                    "SELECT conversation_id, MAX(hlc_timestamp) AS latest FROM messages GROUP BY conversation_id");
                 ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    latestHlcByConversation.put(resultSet.getString("conversation_id"), resultSet.getString("latest"));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list conversations", e);
        }

        conversations.sort((a, b) -> {
            boolean hasMessagesA = latestHlcByConversation.containsKey(a.conversationId());
            boolean hasMessagesB = latestHlcByConversation.containsKey(b.conversationId());
            if (hasMessagesA != hasMessagesB) {
                return hasMessagesA ? -1 : 1; // conversations with messages always sort ahead of empty ones
            }
            long keyA = activityKeyMillis(a, latestHlcByConversation);
            long keyB = activityKeyMillis(b, latestHlcByConversation);
            int byActivity = Long.compare(keyB, keyA); // most-recent first
            return byActivity != 0 ? byActivity : a.conversationId().compareTo(b.conversationId());
        });
        return conversations;
    }

    private static long activityKeyMillis(Conversation conversation, Map<String, String> latestHlcByConversation) {
        String latest = latestHlcByConversation.get(conversation.conversationId());
        if (latest == null) {
            return conversation.createdAt();
        }
        int dash = latest.indexOf('-');
        String prefix = dash > 0 ? latest.substring(0, dash) : (latest.length() >= 19 ? latest.substring(0, 19) : latest);
        try {
            return Long.parseLong(prefix);
        } catch (NumberFormatException e) {
            return conversation.createdAt();
        }
    }

    @Override
    public List<Contact> listContacts() {
        List<Contact> results = new ArrayList<>();
        String sql = "SELECT peer_id, display_name, verified, added_at, handle FROM contacts " +
                "ORDER BY display_name COLLATE NOCASE ASC, peer_id ASC";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                results.add(mapContact(resultSet));
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list contacts", e);
        }
        return results;
    }

    @Override
    public Conversation getConversation(String conversationId) {
        String sql = "SELECT conversation_id, type, name, created_at FROM conversations WHERE conversation_id = ?";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, conversationId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? mapConversation(resultSet) : null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to get conversation " + conversationId, e);
        }
    }

    @Override
    public Contact getContact(PeerId peerId) {
        String sql = "SELECT peer_id, display_name, verified, added_at, handle FROM contacts WHERE peer_id = ?";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, peerId.value());
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? mapContact(resultSet) : null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to get contact " + peerId, e);
        }
    }

    private static Conversation mapConversation(ResultSet resultSet) throws SQLException {
        return new Conversation(
                resultSet.getString("conversation_id"),
                ConversationType.valueOf(resultSet.getString("type")),
                resultSet.getString("name"),
                resultSet.getLong("created_at")
        );
    }

    private static Contact mapContact(ResultSet resultSet) throws SQLException {
        return new Contact(
                new PeerId(resultSet.getString("peer_id")),
                resultSet.getString("display_name"),
                resultSet.getInt("verified") != 0,
                resultSet.getLong("added_at"),
                resultSet.getString("handle")
        );
    }

    @Override
    public PeerRoute upsertPeerRoute(PeerRoute observed) {
        // COALESCE-on-null merge, not a blind overwrite -- see this method's own interface
        // Javadoc for why: the real call sites (discovery lookup, an inbound message's
        // senderAddress, contacts.add, a relay registration) each learn a different subset of a
        // route at different times, so a null field on `observed` means "this call didn't learn
        // anything new here," not "clear it." last_seen is the one field taken from `excluded`
        // unconditionally -- every call is a real, fresh observation, so it should always win.
        // F-9 (DR-8): discovery_sequence only ratchets upward when a positive sequence is observed,
        // and bundle_fetched_at updates only when a bundle fetch timestamp (or new bundle) arrives.
        String sql = "INSERT INTO peer_routes " +
                "(peer_id, direct_multiaddr, relay_multiaddr, display_name, pre_key_bundle, last_seen, discovery_sequence, bundle_fetched_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(peer_id) DO UPDATE SET " +
                "direct_multiaddr = COALESCE(excluded.direct_multiaddr, peer_routes.direct_multiaddr), " +
                "relay_multiaddr = COALESCE(excluded.relay_multiaddr, peer_routes.relay_multiaddr), " +
                "display_name = COALESCE(excluded.display_name, peer_routes.display_name), " +
                "pre_key_bundle = COALESCE(excluded.pre_key_bundle, peer_routes.pre_key_bundle), " +
                "last_seen = excluded.last_seen, " +
                "discovery_sequence = CASE WHEN excluded.discovery_sequence > 0 " +
                "THEN MAX(peer_routes.discovery_sequence, excluded.discovery_sequence) " +
                "ELSE peer_routes.discovery_sequence END, " +
                "bundle_fetched_at = CASE WHEN excluded.bundle_fetched_at > 0 " +
                "THEN excluded.bundle_fetched_at " +
                "WHEN excluded.pre_key_bundle IS NOT NULL THEN excluded.bundle_fetched_at " +
                "ELSE peer_routes.bundle_fetched_at END";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, observed.peerId().value());
            statement.setString(2, observed.directMultiaddr());
            statement.setString(3, observed.relayMultiaddr());
            statement.setString(4, observed.displayName());
            statement.setBytes(5, observed.preKeyBundle());
            statement.setLong(6, observed.lastSeen());
            statement.setLong(7, observed.discoverySequence());
            statement.setLong(8, observed.bundleFetchedAt());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to upsert peer route for " + observed.peerId(), e);
        }
        // A caller passing a freshly-observed route almost always wants to know the merged
        // result, not just "it worked" -- one query here saves every caller a follow-up
        // getPeerRoute just to see what actually landed after the merge (see interface Javadoc).
        PeerRoute merged = getPeerRoute(observed.peerId());
        if (merged == null) {
            // Would mean the INSERT above silently didn't happen -- genuinely unexpected, not a
            // normal outcome any caller should have to handle, so this fails loudly rather than
            // returning null and letting a NullPointerException surface somewhere unrelated.
            throw new IllegalStateException("Upserted peer route for " + observed.peerId() + " but it cannot be read back");
        }
        return merged;
    }

    @Override
    public PeerRoute getPeerRoute(PeerId peerId) {
        String sql = "SELECT peer_id, direct_multiaddr, relay_multiaddr, display_name, pre_key_bundle, last_seen, " +
                "discovery_sequence, bundle_fetched_at FROM peer_routes WHERE peer_id = ?";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, peerId.value());
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? mapPeerRoute(resultSet) : null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to get peer route for " + peerId, e);
        }
    }

    @Override
    public List<PeerRoute> listPeerRoutes() {
        List<PeerRoute> results = new ArrayList<>();
        String sql = "SELECT peer_id, direct_multiaddr, relay_multiaddr, display_name, pre_key_bundle, last_seen, " +
                "discovery_sequence, bundle_fetched_at FROM peer_routes ORDER BY last_seen DESC";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                results.add(mapPeerRoute(resultSet));
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list peer routes", e);
        }
        return results;
    }

    private static PeerRoute mapPeerRoute(ResultSet resultSet) throws SQLException {
        return new PeerRoute(
                new PeerId(resultSet.getString("peer_id")),
                resultSet.getString("direct_multiaddr"),
                resultSet.getString("relay_multiaddr"),
                resultSet.getString("display_name"),
                resultSet.getBytes("pre_key_bundle"),
                resultSet.getLong("last_seen"),
                resultSet.getLong("discovery_sequence"),
                resultSet.getLong("bundle_fetched_at")
        );
    }

    @Override
    public String getDaemonState(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key must not be blank");
        }
        String sql = "SELECT value FROM daemon_state WHERE key = ?";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, key);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getString(1) : null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read daemon state key=" + key, e);
        }
    }

    @Override
    public void setDaemonState(String key, String value) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key must not be blank");
        }
        if (value == null) {
            throw new IllegalArgumentException("value must not be null");
        }
        runUpdate("INSERT OR REPLACE INTO daemon_state (key, value) VALUES (?, ?)", statement -> {
            statement.setString(1, key);
            statement.setString(2, value);
        });
    }

    @Override
    public long nextDaemonSequence(String key) {
        return runInTransaction(() -> {
            String existing = getDaemonState(key);
            long next = existing == null ? 1L : Long.parseLong(existing) + 1L;
            setDaemonState(key, Long.toString(next));
            return next;
        });
    }

    @Override
    public void saveOutboxEntry(OutboxEntry entry) {
        String sql = "INSERT OR REPLACE INTO outbox " +
                "(message_id, target_peer_id, attempts, next_attempt_at, last_error, relay_stored, sent_resends, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        runUpdate(sql, statement -> {
            statement.setString(1, entry.messageId());
            statement.setString(2, entry.targetPeerId().value());
            statement.setInt(3, entry.attempts());
            statement.setLong(4, entry.nextAttemptAt());
            statement.setString(5, entry.lastError());
            statement.setInt(6, entry.relayStored() ? 1 : 0);
            statement.setInt(7, entry.sentResends());
            statement.setLong(8, entry.createdAt());
        });
    }

    @Override
    public OutboxEntry getOutboxEntry(String messageId) {
        String sql = "SELECT message_id, target_peer_id, attempts, next_attempt_at, last_error, relay_stored, sent_resends, created_at " +
                "FROM outbox WHERE message_id = ?";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setString(1, messageId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? mapOutboxEntry(rs) : null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to load outbox entry " + messageId, e);
        }
    }

    @Override
    public List<OutboxEntry> listDueOutboxEntries(long nowMillis, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        String sql = "SELECT message_id, target_peer_id, attempts, next_attempt_at, last_error, relay_stored, sent_resends, created_at " +
                "FROM outbox WHERE next_attempt_at <= ? ORDER BY next_attempt_at ASC, created_at ASC LIMIT ?";
        List<OutboxEntry> results = new ArrayList<>();
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setLong(1, nowMillis);
            statement.setInt(2, limit);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    results.add(mapOutboxEntry(rs));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list due outbox entries", e);
        }
        return results;
    }

    @Override
    public void updateOutboxAttempt(String messageId, int attempts, long nextAttemptAt, String lastError, int sentResends) {
        runUpdate("UPDATE outbox SET attempts = ?, next_attempt_at = ?, last_error = ?, sent_resends = ? WHERE message_id = ?",
                statement -> {
                    statement.setInt(1, attempts);
                    statement.setLong(2, nextAttemptAt);
                    statement.setString(3, lastError);
                    statement.setInt(4, sentResends);
                    statement.setString(5, messageId);
                });
    }

    @Override
    public void markOutboxRelayStored(String messageId) {
        runUpdate("UPDATE outbox SET relay_stored = 1 WHERE message_id = ?",
                statement -> statement.setString(1, messageId));
    }

    @Override
    public void deleteOutboxEntry(String messageId) {
        runUpdate("DELETE FROM outbox WHERE message_id = ?",
                statement -> statement.setString(1, messageId));
    }

    @Override
    public int rescheduleStuckSendingOnStartup(long dueAtMillis) {
        String sql = "UPDATE outbox SET next_attempt_at = ? " +
                "WHERE next_attempt_at > ? AND message_id IN (SELECT message_id FROM messages WHERE delivery_state = 'SENDING')";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setLong(1, dueAtMillis);
            statement.setLong(2, dueAtMillis);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to reschedule SENDING outbox entries", e);
        }
    }

    @Override
    public int rescheduleRetryableFailures(long dueAtMillis) {
        String sql = "UPDATE outbox SET next_attempt_at = ? " +
                "WHERE next_attempt_at > ? AND next_attempt_at < ? " +
                "AND message_id IN (SELECT message_id FROM messages WHERE delivery_state IN ('SENDING', 'FAILED'))";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setLong(1, dueAtMillis);
            statement.setLong(2, dueAtMillis);
            statement.setLong(3, Long.MAX_VALUE);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to reschedule retryable outbox failures", e);
        }
    }

    private static OutboxEntry mapOutboxEntry(ResultSet rs) throws SQLException {
        return new OutboxEntry(
                rs.getString("message_id"),
                PeerId.of(rs.getString("target_peer_id")),
                rs.getInt("attempts"),
                rs.getLong("next_attempt_at"),
                rs.getString("last_error"),
                rs.getInt("relay_stored") != 0,
                rs.getInt("sent_resends"),
                rs.getLong("created_at"));
    }

    /**
     * Delegates to {@link SqliteDatabase#inTransaction}, which owns the transaction state (and
     * the database lock) because it belongs to the connection, not to any one service instance
     * (hardening plan F-1). Re-entrant: a nested call joins the enclosing transaction.
     */
    @Override
    public <T> T runInTransaction(Supplier<T> work) {
        return database.inTransaction(work);
    }

    @Override
    public void blockPeer(PeerId peerId, String reason, long blockedAt) {
        runUpdate("INSERT OR REPLACE INTO blocked_peers (peer_id, reason, blocked_at) VALUES (?, ?, ?)",
                statement -> {
                    statement.setString(1, peerId.value());
                    statement.setString(2, reason);
                    statement.setLong(3, blockedAt);
                });
    }

    @Override
    public boolean unblockPeer(PeerId peerId) {
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(
                     "DELETE FROM blocked_peers WHERE peer_id = ?")) {
            statement.setString(1, peerId.value());
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to unblock peer " + peerId, e);
        }
    }

    @Override
    public boolean isPeerBlocked(PeerId peerId) {
        if (peerId == null) {
            return false;
        }
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(
                     "SELECT 1 FROM blocked_peers WHERE peer_id = ? LIMIT 1")) {
            statement.setString(1, peerId.value());
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query blocklist for " + peerId, e);
        }
    }

    @Override
    public List<BlockedPeer> listBlockedPeers() {
        List<BlockedPeer> results = new ArrayList<>();
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(
                     "SELECT peer_id, reason, blocked_at FROM blocked_peers ORDER BY blocked_at DESC, peer_id ASC");
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                results.add(new BlockedPeer(
                        PeerId.of(rs.getString("peer_id")),
                        rs.getString("reason"),
                        rs.getLong("blocked_at")));
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list blocked peers", e);
        }
        return results;
    }

    @Override
    public void clearPeerPreKeyBundle(PeerId peerId) {
        runUpdate("UPDATE peer_routes SET pre_key_bundle = NULL, discovery_sequence = 0, bundle_fetched_at = 0 WHERE peer_id = ?",
                statement -> statement.setString(1, peerId.value()));
    }

    @Override
    public int recheckRelayHeldBefore(PeerId peerId, long createdBefore, long dueAtMillis) {
        String sql = "UPDATE outbox SET next_attempt_at = ?, relay_stored = 0 " +
                "WHERE target_peer_id = ? AND relay_stored = 1 AND created_at < ? AND sent_resends < 3";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setLong(1, dueAtMillis);
            statement.setString(2, peerId.value());
            statement.setLong(3, createdBefore);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to recheck outbox entries for " + peerId, e);
        }
    }

    @Override
    public int wakeOutboxForResend(PeerId peerId, long dueAtMillis) {
        String sql = "UPDATE outbox SET next_attempt_at = ?, relay_stored = 0, sent_resends = 0, last_error = NULL " +
                "WHERE target_peer_id = ? AND (last_error IS NULL OR last_error <> 'UNTRUSTED_IDENTITY')";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setLong(1, dueAtMillis);
            statement.setString(2, peerId.value());
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to wake outbox entries for " + peerId, e);
        }
    }

    @Override
    public int rescheduleAllOutboxForPeer(PeerId targetPeerId, long dueAtMillis) {
        String sql = "UPDATE outbox SET next_attempt_at = ?, last_error = NULL " +
                "WHERE target_peer_id = ? " +
                "AND message_id IN (SELECT message_id FROM messages WHERE delivery_state IN ('SENDING', 'FAILED'))";
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            statement.setLong(1, dueAtMillis);
            statement.setString(2, targetPeerId.value());
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to reschedule outbox entries for " + targetPeerId, e);
        }
    }

    private Message mapMessage(ResultSet resultSet) throws SQLException {
        String plaintextText = resultSet.getString("plaintext_cache");
        byte[] plaintext = plaintextText != null ? plaintextText.getBytes(StandardCharsets.UTF_8) : new byte[0];
        return new Message(
                resultSet.getString("message_id"),
                resultSet.getString("conversation_id"),
                new PeerId(resultSet.getString("sender_peer_id")),
                new DeviceId(resultSet.getString("sender_device_id")),
                resultSet.getString("hlc_timestamp"),
                resultSet.getString("content_type"),
                plaintext,
                DeliveryState.valueOf(resultSet.getString("delivery_state")),
                resultSet.getLong("created_at"),
                resultSet.getString("reply_to_message_id")
        );
    }

    private static String textOrNull(byte[] plaintext) {
        return (plaintext != null && plaintext.length > 0) ? new String(plaintext, StandardCharsets.UTF_8) : null;
    }

    @FunctionalInterface
    private interface StatementBinder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    private void runUpdate(String sql, StatementBinder binder) {
        try (SqliteDatabase.Lease lease = database.lease();
             PreparedStatement statement = lease.connection().prepareStatement(sql)) {
            binder.bind(statement);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Storage write failed: " + e.getMessage(), e);
        }
    }
}
