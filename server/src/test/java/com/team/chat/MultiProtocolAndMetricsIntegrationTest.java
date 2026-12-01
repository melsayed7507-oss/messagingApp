package com.team.chat;

import com.team.chat.protocol.BinaryProtocolCodec;
import com.team.chat.protocol.ChatPacket;
import com.team.chat.protocol.JsonProtocolCodec;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MultiProtocolAndMetricsIntegrationTest {

    @DynamicPropertySource
    static void registerDbPath(DynamicPropertyRegistry registry) throws Exception {
        Path tempDb = Files.createTempFile("chat-multiprotocol-test-", ".db");
        tempDb.toFile().deleteOnExit();
        registry.add("chat.db.path", () -> tempDb.toAbsolutePath().toString());
    }

    @LocalServerPort
    private int port;

    private final JsonProtocolCodec jsonCodec = new JsonProtocolCodec();
    private final BinaryProtocolCodec binaryCodec = new BinaryProtocolCodec();
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void crossProtocolMessagingOfflineReplayDedupeAndMetrics() throws Exception {
        HttpClient http = HttpClient.newHttpClient();

        // Connect metrics dashboard observer first (should NOT count as chat connection)
        BlockingQueue<String> metricsQueue = new LinkedBlockingQueue<>();
        WebSocket metricsWs = openTextSocket(http, "/ws-metrics", metricsQueue);
        String initialMetricsJson = metricsQueue.poll(5, TimeUnit.SECONDS);
        assertNotNull(initialMetricsJson);

        // Connect Alice on Protocol 1 (JSON /ws) and Bob on Protocol 2 (Binary /ws-bin)
        BlockingQueue<ChatPacket> aliceIn = new LinkedBlockingQueue<>();
        BlockingQueue<ChatPacket> bobIn = new LinkedBlockingQueue<>();

        WebSocket aliceWs = openChatSocket(http, "/ws", false, aliceIn);
        WebSocket bobWs = openChatSocket(http, "/ws-bin", true, bobIn);

        sendJson(aliceWs, loginPacket("alice", 0));
        sendBinary(bobWs, loginPacket("bob", 0));

        // Wait until users lists settle
        drainUntilType(aliceIn, "users");
        drainUntilType(bobIn, "users");

        // 1) Cross-protocol exchange: Alice (JSON) -> Bob (Binary)
        ChatPacket m1 = chatMessage("m-1", "alice", "bob", "hi bob from json");
        sendJson(aliceWs, m1);

        ChatPacket aliceAck = waitForType(aliceIn, "ack");
        assertEquals("m-1", aliceAck.getId());

        ChatPacket bobMsg = waitForType(bobIn, "message");
        assertEquals("m-1", bobMsg.getId());
        assertEquals("alice", bobMsg.getFrom());
        assertEquals("hi bob from json", bobMsg.getBody());
        long bobLastSeq = bobMsg.getSeq();
        assertTrue(bobLastSeq >= 1);

        // 2) Bob (Binary) -> Alice (JSON)
        ChatPacket m2 = chatMessage("m-2", "bob", "alice", "hi alice from chatbin");
        sendBinary(bobWs, m2);

        ChatPacket bobAck = waitForType(bobIn, "ack");
        assertEquals("m-2", bobAck.getId());

        ChatPacket aliceMsg = waitForType(aliceIn, "message");
        assertEquals("m-2", aliceMsg.getId());
        assertEquals("bob", aliceMsg.getFrom());
        assertEquals("hi alice from chatbin", aliceMsg.getBody());

        // 3) Duplicate resend from Alice (JSON) should ack without duplicating delivery to Bob
        sendJson(aliceWs, m1);
        ChatPacket dupAck = waitForType(aliceIn, "ack");
        assertEquals("m-1", dupAck.getId());
        assertNoPacketOfType(bobIn, "message", 200);

        // 4) Bob goes offline; Alice sends 3 messages; Bob reconnects on JSON (/ws) with lastSeen!
        bobWs.sendClose(WebSocket.NORMAL_CLOSURE, "offline").get(5, TimeUnit.SECONDS);
        Thread.sleep(100);

        for (int i = 1; i <= 3; i++) {
            sendJson(aliceWs, chatMessage("offline-" + i, "alice", "bob", "missed #" + i));
            assertEquals("offline-" + i, waitForType(aliceIn, "ack").getId());
        }

        // Bob switches protocol on reconnect to JSON (/ws) with lastSeen = bobLastSeq
        BlockingQueue<ChatPacket> bobReconnectedIn = new LinkedBlockingQueue<>();
        WebSocket bobReconnectedWs = openChatSocket(http, "/ws", false, bobReconnectedIn);
        sendJson(bobReconnectedWs, loginPacket("bob", bobLastSeq));

        for (int i = 1; i <= 3; i++) {
            ChatPacket replayed = waitForType(bobReconnectedIn, "message");
            assertEquals("offline-" + i, replayed.getId());
            assertEquals("missed #" + i, replayed.getBody());
        }
        // No extra duplicate messages (ignore users presence broadcasts)
        assertNoPacketOfType(bobReconnectedIn, "message", 200);

        // 5) Report client RTT via ping and check /api/metrics + /metrics page
        ChatPacket ping = new ChatPacket();
        ping.setType("ping");
        ping.setClientTs(System.currentTimeMillis());
        ping.setLastMsgRttMs(5.5);
        ping.setLastPingRttMs(2.0);
        sendJson(aliceWs, ping);
        assertEquals("pong", waitForType(aliceIn, "pong").getType());

        HttpResponse<String> metricsApiResp = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/metrics")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, metricsApiResp.statusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> snap = mapper.readValue(metricsApiResp.body(), Map.class);
        assertEquals(2, ((Number) snap.get("activeConnections")).intValue());
        assertTrue(((Number) snap.get("totalMessages")).longValue() >= 5);
        assertTrue(((Number) snap.get("totalDuplicatesIgnored")).longValue() >= 1);
        assertTrue(((Number) snap.get("totalReplayed")).longValue() >= 3);

        HttpResponse<String> metricsPageResp = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/metrics")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, metricsPageResp.statusCode());
        assertTrue(metricsPageResp.body().contains("Real-Time Messaging Metrics"));

        // Verify live /ws-metrics stream received updates
        assertNotNull(metricsQueue.poll(3, TimeUnit.SECONDS));

        aliceWs.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        bobReconnectedWs.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        metricsWs.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
    }

    private WebSocket openChatSocket(HttpClient http, String path, boolean isBinary, BlockingQueue<ChatPacket> inbox)
            throws Exception {
        URI uri = URI.create("ws://localhost:" + port + path);
        return http.newWebSocketBuilder().buildAsync(uri, new WebSocket.Listener() {
            private final StringBuilder textBuf = new StringBuilder();
            private final ByteArrayOutputStream binBuf = new ByteArrayOutputStream();

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                textBuf.append(data);
                if (last) {
                    String payload = textBuf.toString();
                    textBuf.setLength(0);
                    if (!isBinary) {
                        try {
                            inbox.offer(jsonCodec.decodeText(payload));
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }
                }
                webSocket.request(1);
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                byte[] chunk = new byte[data.remaining()];
                data.get(chunk);
                binBuf.writeBytes(chunk);
                if (last) {
                    byte[] full = binBuf.toByteArray();
                    binBuf.reset();
                    if (isBinary) {
                        try {
                            inbox.offer(binaryCodec.decodeBinary(full));
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }
                }
                webSocket.request(1);
                return CompletableFuture.completedFuture(null);
            }
        }).get(5, TimeUnit.SECONDS);
    }

    private WebSocket openTextSocket(HttpClient http, String path, BlockingQueue<String> queue) throws Exception {
        URI uri = URI.create("ws://localhost:" + port + path);
        return http.newWebSocketBuilder().buildAsync(uri, new WebSocket.Listener() {
            private final StringBuilder textBuf = new StringBuilder();

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                textBuf.append(data);
                if (last) {
                    queue.offer(textBuf.toString());
                    textBuf.setLength(0);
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

    private void sendBinary(WebSocket ws, ChatPacket packet) throws Exception {
        BinaryMessage msg = (BinaryMessage) binaryCodec.encode(packet);
        ws.sendBinary(msg.getPayload(), true).get(5, TimeUnit.SECONDS);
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

    private static void drainUntilType(BlockingQueue<ChatPacket> queue, String type) throws InterruptedException {
        waitForType(queue, type);
    }

    private static void assertNoPacketOfType(BlockingQueue<ChatPacket> queue, String type, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            long remaining = Math.max(1, deadline - System.currentTimeMillis());
            ChatPacket p = queue.poll(remaining, TimeUnit.MILLISECONDS);
            if (p == null) {
                return;
            }
            if (type.equals(p.getType())) {
                throw new AssertionError("Unexpected packet of type '" + type + "' (id=" + p.getId() + ")");
            }
        }
    }
}
