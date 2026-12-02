package com.team.chat;

import com.team.chat.protocol.BinaryProtocolCodec;
import com.team.chat.protocol.ChatPacket;
import com.team.chat.protocol.JsonProtocolCodec;
import com.team.chat.storage.DatabaseService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class P2PSignalingIntegrationTest {

    @DynamicPropertySource
    static void registerDbPath(DynamicPropertyRegistry registry) throws Exception {
        Path tempDb = Files.createTempFile("chat-p2p-test-", ".db");
        tempDb.toFile().deleteOnExit();
        registry.add("chat.db.path", () -> tempDb.toAbsolutePath().toString());
    }

    @LocalServerPort
    private int port;

    @Autowired
    private DatabaseService databaseService;

    private final JsonProtocolCodec jsonCodec = new JsonProtocolCodec();
    private final BinaryProtocolCodec binaryCodec = new BinaryProtocolCodec();

    @Test
    void relaysWebRtcSignalsAcrossJsonAndBinaryWithoutPersistingToSqlite() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        BlockingQueue<ChatPacket> aliceIn = new LinkedBlockingQueue<>();
        BlockingQueue<ChatPacket> bobIn = new LinkedBlockingQueue<>();

        WebSocket aliceWs = openChatSocket(http, "/ws", false, aliceIn);
        WebSocket bobWs = openChatSocket(http, "/ws-bin", true, bobIn);

        sendJson(aliceWs, loginPacket("p2p_alice", 0));
        sendBinary(bobWs, loginPacket("p2p_bob", 0));

        waitForType(aliceIn, "users");
        waitForType(bobIn, "users");

        // Alice (JSON) sends WebRTC SDP offer -> Bob (CHATBIN v1) receives it
        String offerBody = "{\"kind\":\"offer\",\"sdp\":{\"type\":\"offer\",\"sdp\":\"v=0...\"}}";
        sendJson(aliceWs, ChatPacket.signal("p2p_alice", "p2p_bob", offerBody));

        ChatPacket bobGotOffer = waitForType(bobIn, "signal");
        assertEquals("p2p_alice", bobGotOffer.getFrom());
        assertEquals("p2p_bob", bobGotOffer.getTo());
        assertEquals(offerBody, bobGotOffer.getBody());

        // Bob (CHATBIN v1) sends WebRTC SDP answer -> Alice (JSON) receives it
        String answerBody = "{\"kind\":\"answer\",\"sdp\":{\"type\":\"answer\",\"sdp\":\"v=0...\"}}";
        sendBinary(bobWs, ChatPacket.signal("p2p_bob", "p2p_alice", answerBody));

        ChatPacket aliceGotAnswer = waitForType(aliceIn, "signal");
        assertEquals("p2p_bob", aliceGotAnswer.getFrom());
        assertEquals("p2p_alice", aliceGotAnswer.getTo());
        assertEquals(answerBody, aliceGotAnswer.getBody());

        // Signaling packets are ephemeral and must NOT be stored in SQLite chat history
        assertTrue(databaseService.getUserHistory("p2p_alice").isEmpty());
        assertTrue(databaseService.getUserHistory("p2p_bob").isEmpty());

        aliceWs.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        bobWs.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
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
                        try { inbox.offer(jsonCodec.decodeText(payload)); } catch (Exception e) { throw new RuntimeException(e); }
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
                        try { inbox.offer(binaryCodec.decodeBinary(full)); } catch (Exception e) { throw new RuntimeException(e); }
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
