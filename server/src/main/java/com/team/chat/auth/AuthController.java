package com.team.chat.auth;

import com.team.chat.protocol.ChatPacket;
import com.team.chat.service.ChatService;
import com.team.chat.storage.DatabaseService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * REST endpoints for user registration, login, logout, and persistent message history (Phase 6).
 */
@RestController
@RequestMapping("/api")
public class AuthController {

    private final AuthService authService;
    private final DatabaseService databaseService;
    private final ChatService chatService;

    public AuthController(AuthService authService,
                          DatabaseService databaseService,
                          ChatService chatService) {
        this.authService = authService;
        this.databaseService = databaseService;
        this.chatService = chatService;
    }

    @PostMapping("/auth/register")
    public ResponseEntity<Map<String, Object>> register(@RequestBody Map<String, String> body) {
        AuthService.AuthResult res = authService.register(body.get("username"), body.get("password"));
        if (!res.ok()) {
            return ResponseEntity.status(res.status()).body(Map.of("error", res.error()));
        }
        chatService.registerKnownUser(res.username());
        return ResponseEntity.status(201).body(Map.of(
                "username", res.username(),
                "token", res.token()
        ));
    }

    @PostMapping("/auth/login")
    public ResponseEntity<Map<String, Object>> login(@RequestBody Map<String, String> body) {
        AuthService.AuthResult res = authService.login(body.get("username"), body.get("password"));
        if (!res.ok()) {
            return ResponseEntity.status(res.status()).body(Map.of("error", res.error()));
        }
        chatService.registerKnownUser(res.username());
        return ResponseEntity.ok(Map.of(
                "username", res.username(),
                "token", res.token()
        ));
    }

    @PostMapping("/auth/logout")
    public ResponseEntity<Map<String, Object>> logout(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        String token = extractBearerToken(authHeader);
        authService.logout(token);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @GetMapping("/history")
    public ResponseEntity<Map<String, Object>> history(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        String token = extractBearerToken(authHeader);
        Optional<String> userOpt = authService.resolveToken(token);
        if (userOpt.isEmpty()) {
            return ResponseEntity.status(401).body(Map.of("error", "Unauthorized"));
        }

        String username = userOpt.get();
        List<ChatPacket> packets = databaseService.getUserHistory(username);
        long lastSeq = databaseService.getMaxSeqForRecipient(username);

        List<Map<String, Object>> serialized = new ArrayList<>(packets.size());
        for (ChatPacket p : packets) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.getId());
            m.put("from", p.getFrom());
            m.put("to", p.getTo());
            m.put("type", "message");
            m.put("timestamp", p.getTimestamp());
            m.put("seq", p.getSeq());
            m.put("body", p.getBody());
            serialized.add(m);
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("username", username);
        resp.put("lastSeq", lastSeq);
        resp.put("messages", serialized);
        resp.put("users", databaseService.listAllKnownUsernames());
        return ResponseEntity.ok(resp);
    }

    
        // The avatars people can choose from (must match avatars.js)
    private static final Set<String> AVATAR_IDS = Set.of(
            "fox", "panda", "frog", "unicorn", "octopus", "alien",
            "robot", "cat", "lion", "penguin", "owl", "dragon");

    /** Everyone's avatar choice as { "username": "fox", ... }. Needs a valid login token. */
    @GetMapping("/avatars")
    public ResponseEntity<Map<String, Object>> avatars(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (authService.resolveToken(extractBearerToken(authHeader)).isEmpty()) {
            return ResponseEntity.status(401).body(Map.of("error", "Unauthorized"));
        }
        return ResponseEntity.ok(new LinkedHashMap<String, Object>(databaseService.getAllAvatars()));
    }

    /** Saves the caller's own avatar. A user can only ever change their own. */
    @PostMapping("/avatar")
    public ResponseEntity<Map<String, Object>> setAvatar(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, String> body) {
        Optional<String> userOpt = authService.resolveToken(extractBearerToken(authHeader));
        if (userOpt.isEmpty()) {
            return ResponseEntity.status(401).body(Map.of("error", "Unauthorized"));
        }
        String avatar = body.get("avatar");
        if (avatar == null || !AVATAR_IDS.contains(avatar)) {
            return ResponseEntity.status(400).body(Map.of("error", "Unknown avatar"));
        }
        databaseService.setAvatar(userOpt.get(), avatar);
        return ResponseEntity.ok(Map.of("ok", true, "avatar", avatar));
    }public static String extractBearerToken(String authHeader) {
        if (authHeader == null) {
            return null;
        }
        if (authHeader.startsWith("Bearer ")) {
            return authHeader.substring(7).trim();
        }
        return authHeader.trim();
    }
}
