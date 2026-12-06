package com.team.chat.auth;

import com.team.chat.storage.DatabaseService;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Handles user registration, PBKDF2-HMAC-SHA256 password hashing, login verification,
 * and session token management (Phase 6).
 */
@Service
public class AuthService {

    private static final int SALT_BYTES = 16;
    private static final int TOKEN_BYTES = 32;
    private static final int PBKDF2_ITERATIONS = 65_536;
    private static final int KEY_LENGTH_BITS = 256;
    private static final Pattern VALID_USERNAME = Pattern.compile("^[A-Za-z0-9_.-]{2,32}$");

    private final DatabaseService databaseService;
    private final SecureRandom secureRandom = new SecureRandom();
    // token -> username (supports multiple simultaneous devices per user)
    private final Map<String, String> activeTokens = new ConcurrentHashMap<>();

    public AuthService(DatabaseService databaseService) {
        this.databaseService = databaseService;
    }

    public record AuthResult(boolean ok, int status, String error, String username, String token) {
        public static AuthResult success(int status, String username, String token) {
            return new AuthResult(true, status, null, username, token);
        }

        public static AuthResult failure(int status, String error) {
            return new AuthResult(false, status, error, null, null);
        }
    }

    public AuthResult register(String rawUsername, String password) {
        String username = rawUsername == null ? "" : rawUsername.trim();
        if (!VALID_USERNAME.matcher(username).matches()) {
            return AuthResult.failure(400, "Username must be 2-32 characters (letters, numbers, _, ., -)");
        }
        if (password == null || password.length() < 4) {
            return AuthResult.failure(400, "Password must be at least 4 characters");
        }

        byte[] saltBytes = new byte[SALT_BYTES];
        secureRandom.nextBytes(saltBytes);
        String saltB64 = Base64.getEncoder().encodeToString(saltBytes);
        String hashB64 = hashPassword(password, saltBytes);

        boolean created = databaseService.createUser(username, hashB64, saltB64, System.currentTimeMillis());
        if (!created) {
            return AuthResult.failure(409, "Username already exists");
        }

        String token = issueToken(username);
        return AuthResult.success(201, username, token);
    }

    public AuthResult login(String rawUsername, String password) {
        String username = rawUsername == null ? "" : rawUsername.trim();
        if (username.isEmpty() || password == null || password.isEmpty()) {
            return AuthResult.failure(400, "Username and password are required");
        }

        Optional<DatabaseService.UserRecord> recordOpt = databaseService.findUser(username);
        if (recordOpt.isEmpty()) {
            return AuthResult.failure(401, "Invalid username or password");
        }

        DatabaseService.UserRecord record = recordOpt.get();
        byte[] saltBytes = Base64.getDecoder().decode(record.salt());
        byte[] expectedHash = Base64.getDecoder().decode(record.passwordHash());
        byte[] actualHash = hashPasswordBytes(password, saltBytes);

        if (!MessageDigest.isEqual(expectedHash, actualHash)) {
            return AuthResult.failure(401, "Invalid username or password");
        }

        String token = issueToken(username);
        return AuthResult.success(200, username, token);
    }

    public void logout(String token) {
        if (token != null && !token.isEmpty()) {
            activeTokens.remove(token);
        }
    }

    public Optional<String> resolveToken(String token) {
        if (token == null || token.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(activeTokens.get(token));
    }

    public boolean isRegisteredUser(String username) {
        return databaseService.userExists(username);
    }

    private String issueToken(String username) {
        byte[] bytes = new byte[TOKEN_BYTES];
        secureRandom.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        activeTokens.put(token, username);
        return token;
    }

    private static String hashPassword(String password, byte[] salt) {
        return Base64.getEncoder().encodeToString(hashPasswordBytes(password, salt));
    }

    private static byte[] hashPasswordBytes(String password, byte[] salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_LENGTH_BITS);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return skf.generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new RuntimeException("PBKDF2 hashing failed", e);
        }
    }
}
