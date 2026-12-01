package com.team.chat;

import com.team.chat.protocol.ChatPacket;
import com.team.chat.protocol.JsonProtocolCodec;
import com.team.chat.storage.DatabaseService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.socket.TextMessage;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AuthAndPersistenceIntegrationTest {

    private static Path tempDbFile;

    @DynamicPropertySource
    static void registerDbPath(DynamicPropertyRegistry registry) throws Exception {
        tempDbFile = Files.createTempFile("chat-phase6-test-", ".db");
        tempDbFile.toFile().deleteOnExit();
        registry.add("chat.db.path", () -> tempDbFile.toAbsolutePath().toString());
    }

    @LocalServerPort
    private int port;

    @Autowired
    private DatabaseService databaseService;

    private final JsonProtocolCodec jsonCodec = new JsonProtocolCodec();
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void registerLoginPasswordHashMultiDeviceSyncAndFullHistory() throws Exception {
        HttpClient http = HttpClient.newHttpClient();

        // 1) Register two users
        HttpResponse<String> regAli = postJson(http, "/api/auth/register",
                Map.of("username", "ali", "password", "secret123"));
        assertEquals(201, regAli.statusCode());
        Map<String, Object> aliAuth1 = mapper.readValue(regAli.body(), Map.class);
        String aliTokenDev1 = (String) aliAuth1.get("token");

        // Duplicate registration rejected
        HttpResponse<String> dupAli = postJson(http, "/api/auth/register",
                Map.of("username", "ali", "password", "otherpass"));
        assertEquals(409, dupAli.statusCode());

        // Password is stored hashed, never plaintext
        Optional<DatabaseService.UserRecord> aliRec = databaseService.findUser("ali");
        assertTrue(aliRec.isPresent());
        assertNotEquals("secret123", aliRec.get().passwordHash());
        assertTrue(aliRec.get().salt().length() >= 16);

        // Wrong password rejected
        HttpResponse<String> badLogin = postJson(http, "/api/auth/login",
                Map.of("username", "ali", "password", "wrongpass"));
        assertEquals(401, badLogin.statusCode());

        // Unauthenticated history rejected
        HttpResponse<String> unauthHist = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/history")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(401, unauthHist.statusCode());

        // Register Sara
        HttpResponse<String> regSara = postJson(http, "/api/auth/register",
                Map.of("username", "sara", "password", "sara2026"));
        assertEquals(201, regSara.statusCode());
        String saraToken = (String) mapper.readValue(regSara.body(), Map.class).get("token");

        // Second device login for Ali
        HttpResponse<String> loginAliDev2 = postJson(http, "/api/auth/login",
                Map.of("username", "ali", "password", "secret123"));
        assertEquals(200, loginAliDev2.statusCode());
        String aliTokenDev2 = (String) mapper.readValue(loginAliDev2.body(), Map.class).get("token");

        // 2) Connect Ali on Device 1 & Device 2 simultaneously, plus Sara
        BlockingQueue<ChatPacket> aliDev1In = new LinkedBlockingQueue<>();
        BlockingQueue<ChatPacket> aliDev2In = new LinkedBlockingQueue<>();
        BlockingQueue<ChatPacket> saraIn = new LinkedBlockingQueue<>();

        WebSocket aliWs1 = openJsonSocket(http, aliTokenDev1, aliDev1In);
        WebSocket aliWs2 = openJsonSocket(http, aliTokenDev2, aliDev2In);
        WebSocket saraWs = openJsonSocket(http, saraToken, saraIn);

        sendJson(aliWs1, loginPacket("ali", 0));
        sendJson(aliWs2, loginPacket("ali", 0));
        sendJson(saraWs, loginPacket("sara", 0));

        waitForType(aliDev1In, "users");
        waitForType(aliDev2In, "users");
        waitForType(saraIn, "users");

        // 3) Ali sends from Device 1 -> Sara receives AND Ali's Device 2 receives live sync
        sendJson(aliWs1, chatMessage("p6-1", "ali", "sara", "hello from device 1"));
        assertEquals("p6-1", waitForType(aliDev1In, "ack").getId());

        ChatPacket saraGot = waitForType(saraIn, "message");
        assertEquals("hello from device 1", saraGot.getBody());

        ChatPacket aliDev2Synced = waitForType(aliDev2In, "message");
        assertEquals("p6-1", aliDev2Synced.getId());
        assertEquals("hello from device 1", aliDev2Synced.getBody());

        // Sara replies -> BOTH of Ali's devices receive live
        sendJson(saraWs, chatMessage("p6-2", "sara", "ali", "hi back to both devices"));
        assertEquals("p6-2", waitForType(saraIn, "ack").getId());
        assertEquals("hi back to both devices", waitForType(aliDev1In, "message").getBody());
        assertEquals("hi back to both devices", waitForType(aliDev2In, "message").getBody());

        // 4) Log in from a brand-new 3rd device for Ali and verify full persisted history
        HttpResponse<String> loginAliDev3 = postJson(http, "/api/auth/login",
                Map.of("username", "ali", "password", "secret123"));
        assertEquals(200, loginAliDev3.statusCode());
        String aliTokenDev3 = (String) mapper.readValue(loginAliDev3.body(), Map.class).get("token");

        HttpResponse<String> histResp = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/history"))
                        .header("Authorization", "Bearer " + aliTokenDev3)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, histResp.statusCode());
        Map<String, Object> hist = mapper.readValue(histResp.body(), Map.class);
        assertEquals("ali", hist.get("username"));
        assertEquals(1, ((Number) hist.get("lastSeq")).intValue());
        List<Map<String, Object>> messages = (List<Map<String, Object>>) hist.get("messages");
        assertEquals(2, messages.size());
        assertEquals("p6-1", messages.get(0).get("id"));
        assertEquals("p6-2", messages.get(1).get("id"));

        aliWs1.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        aliWs2.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        saraWs.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
    }

    private HttpResponse<String> postJson(HttpClient http, String path, Map<String, Object> payload) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
    }

    private WebSocket openJsonSocket(HttpClient http, String token, BlockingQueue<ChatPacket> inbox) throws Exception {
        URI uri = URI.create("ws://localhost:" + port + "/ws?token=" + URLEncoder.encode(token, StandardCharsets.UTF_8));
        return http.newWebSocketBuilder().buildAsync(uri, new WebSocket.Listener() {
            private final StringBuilder textBuf = new StringBuilder();

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                textBuf.append(data);
                if (last) {
                    String payload = textBuf.toString();
                    textBuf.setLength(0);
                    try {
                        inbox.offer(jsonCodec.decodeText(payload));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
                webSocket.request(1);
                return CompletableFuture.completedFuture(null);
            }
        }).get(5, TimeUnit.SECONDS);
    }

    private void sendJson(WebSocket ws, ChatPacket packet) throws Exception {
        TextMessage msg = (TextMessage) jsonCodec.encode(packet);
        ws.sendText(msg.getPayload(), true).get(5, TimeUnit.SECONDS);
    }

    private static ChatPacket loginPacket(String from, long lastSeen) {
        ChatPacket p = new ChatPacket();
        p.setType("login");
        p.setFrom(from);
        p.setLastSeen(lastSeen);
        return p;
    }

    private static ChatPacket chatMessage(String id, String from, String to, String body) {
        ChatPacket p = new ChatPacket();
        p.setType("message");
        p.setId(id);
        p.setFrom(from);
        p.setTo(to);
        p.setTimestamp(System.currentTimeMillis());
        p.setBody(body);
        return p;
    }

    private static ChatPacket waitForType(BlockingQueue<ChatPacket> queue, String type) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            ChatPacket p = queue.poll(500, TimeUnit.MILLISECONDS);
            if (p != null && type.equals(p.getType())) {
                return p;
            }
        }
        throw new AssertionError("Timed out waiting for packet type: " + type);
    }
}
