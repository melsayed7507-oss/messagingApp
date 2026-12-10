package com.team.chat.storage;

import com.team.chat.protocol.ChatPacket;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Persistent SQLite storage for registered users and full message history (Phase 6).
 * Uses WAL mode and synchronized writes so concurrent WebSocket and HTTP requests are safe.
 */
@Service
public class DatabaseService {

    public record UserRecord(String username, String passwordHash, String salt, long createdAt) {
    }

    public record StoreResult(boolean inserted, ChatPacket canonical) {
    }

    private final String dbPath;
    private Connection connection;

    public DatabaseService(@Value("${chat.db.path:chat.db}") String dbPath) {
        this.dbPath = dbPath;
    }

    @PostConstruct
    public synchronized void init() throws SQLException {
        String url = "jdbc:sqlite:" + dbPath;
        this.connection = DriverManager.getConnection(url);
        try (Statement st = connection.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("PRAGMA busy_timeout=5000");

            st.execute("""
                    CREATE TABLE IF NOT EXISTS users (
                        username TEXT PRIMARY KEY,
                        password_hash TEXT NOT NULL,
                        salt TEXT NOT NULL,
                        created_at INTEGER NOT NULL
                    )
                    """);

            st.execute("""
                    CREATE TABLE IF NOT EXISTS messages (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        msg_id TEXT NOT NULL,
                        sender TEXT NOT NULL,
                        recipient TEXT NOT NULL,
                        timestamp INTEGER NOT NULL,
                        seq INTEGER NOT NULL,
                        body TEXT NOT NULL,
                        UNIQUE(sender, msg_id)
                    )
                    """);

            st.execute("CREATE INDEX IF NOT EXISTS idx_messages_recipient_seq ON messages(recipient, seq)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_messages_participants ON messages(sender, recipient, id)");
            
            // UI feature: avatar column. Added to existing databases without losing any data.
            try {
                st.execute("ALTER TABLE users ADD COLUMN avatar TEXT");
            } catch (SQLException e) {
                // "duplicate column" just means it was already added on an earlier start
                if (e.getMessage() == null || !e.getMessage().contains("duplicate column")) {
                    throw e;
                }
            }
        }
    }

    @PreDestroy
    public synchronized void close() {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
            }
        }
    }

    public synchronized boolean createUser(String username, String passwordHash, String salt, long createdAt) {
        String sql = "INSERT INTO users(username, password_hash, salt, created_at) VALUES(?, ?, ?, ?)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, username);
            ps.setString(2, passwordHash);
            ps.setString(3, salt);
            ps.setLong(4, createdAt);
            ps.executeUpdate();
            return true;
        } catch (SQLException e) {
            if (e.getMessage() != null && e.getMessage().contains("UNIQUE")) {
                return false;
            }
            throw new RuntimeException("Failed to create user", e);
        }
    }

    public synchronized Optional<UserRecord> findUser(String username) {
        String sql = "SELECT username, password_hash, salt, created_at FROM users WHERE username = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(new UserRecord(
                            rs.getString("username"),
                            rs.getString("password_hash"),
                            rs.getString("salt"),
                            rs.getLong("created_at")
                    ));
                }
                return Optional.empty();
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query user", e);
        }
    }

        /** Saves a user's chosen avatar id (for example "fox"). Returns false if the user does not exist. */
    public synchronized boolean setAvatar(String username, String avatar) {
        String sql = "UPDATE users SET avatar = ? WHERE username = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, avatar);
            ps.setString(2, username);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to save avatar", e);
        }
    }

    /** Everyone's avatar choice as username -> avatar id. People who never picked one are left out. */
    public synchronized Map<String, String> getAllAvatars() {
        Map<String, String> result = new LinkedHashMap<>();
        String sql = "SELECT username, avatar FROM users WHERE avatar IS NOT NULL";
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                result.put(rs.getString("username"), rs.getString("avatar"));
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to load avatars", e);
        }
        return result;
    }
    public synchronized boolean userExists(String username) {
        String sql = "SELECT 1 FROM users WHERE username = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to check user existence", e);
        }
    }

    public synchronized List<String> listAllKnownUsernames() {
        String sql = """
                SELECT username FROM users
                UNION
                SELECT sender AS username FROM messages
                UNION
                SELECT recipient AS username FROM messages
                ORDER BY username ASC
                """;
        List<String> names = new ArrayList<>();
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                String u = rs.getString(1);
                if (u != null && !u.isEmpty()) {
                    names.add(u);
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list known usernames", e);
        }
        return names;
    }

    /**
     * Atomically deduplicates by (sender, msg_id), assigns the next per-recipient seq,
     * and persists the message to SQLite.
     */
    public synchronized StoreResult saveMessageIfNew(String sender, ChatPacket incoming) {
        String recipient = incoming.getTo();
        String msgId = incoming.getId();

        // Check duplicate first
        String checkSql = "SELECT seq FROM messages WHERE sender = ? AND msg_id = ?";
        try (PreparedStatement check = connection.prepareStatement(checkSql)) {
            check.setString(1, sender);
            check.setString(2, msgId);
            try (ResultSet rs = check.executeQuery()) {
                if (rs.next()) {
                    return new StoreResult(false, null);
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to check duplicate message", e);
        }

        long nextSeq = getMaxSeqForRecipient(recipient) + 1;
        long ts = incoming.getTimestamp() > 0 ? incoming.getTimestamp() : System.currentTimeMillis();
        String body = incoming.getBody() == null ? "" : incoming.getBody();

        String insertSql = """
                INSERT INTO messages(msg_id, sender, recipient, timestamp, seq, body)
                VALUES(?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ins = connection.prepareStatement(insertSql)) {
            ins.setString(1, msgId);
            ins.setString(2, sender);
            ins.setString(3, recipient);
            ins.setLong(4, ts);
            ins.setLong(5, nextSeq);
            ins.setString(6, body);
            ins.executeUpdate();
        } catch (SQLException e) {
            if (e.getMessage() != null && e.getMessage().contains("UNIQUE")) {
                return new StoreResult(false, null);
            }
            throw new RuntimeException("Failed to insert message", e);
        }

        ChatPacket canonical = new ChatPacket();
        canonical.setType("message");
        canonical.setId(msgId);
        canonical.setFrom(sender);
        canonical.setTo(recipient);
        canonical.setTimestamp(ts);
        canonical.setSeq(nextSeq);
        canonical.setBody(body);
        return new StoreResult(true, canonical);
    }

    public synchronized long getMaxSeqForRecipient(String recipient) {
        String sql = "SELECT COALESCE(MAX(seq), 0) FROM messages WHERE recipient = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, recipient);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query max seq", e);
        }
    }

    /**
     * Returns all missed incoming messages for a recipient with seq > lastSeen.
     */
    public synchronized List<ChatPacket> getMissedMessages(String recipient, long lastSeen) {
        String sql = """
                SELECT msg_id, sender, recipient, timestamp, seq, body
                FROM messages
                WHERE recipient = ? AND seq > ?
                ORDER BY seq ASC
                """;
        List<ChatPacket> result = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, recipient);
            ps.setLong(2, lastSeen);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapRow(rs));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to load missed messages", e);
        }
        return result;
    }

    /**
     * Returns full conversation history (both sent and received) for a user across all devices.
     */
    public synchronized List<ChatPacket> getUserHistory(String username) {
        String sql = """
                SELECT msg_id, sender, recipient, timestamp, seq, body
                FROM messages
                WHERE sender = ? OR recipient = ?
                ORDER BY id ASC
                """;
        List<ChatPacket> result = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, username);
            ps.setString(2, username);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapRow(rs));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to load user history", e);
        }
        return result;
    }

    private static ChatPacket mapRow(ResultSet rs) throws SQLException {
        ChatPacket p = new ChatPacket();
        p.setType("message");
        p.setId(rs.getString("msg_id"));
        p.setFrom(rs.getString("sender"));
        p.setTo(rs.getString("recipient"));
        p.setTimestamp(rs.getLong("timestamp"));
        p.setSeq(rs.getLong("seq"));
        p.setBody(rs.getString("body"));
        return p;
    }
}
