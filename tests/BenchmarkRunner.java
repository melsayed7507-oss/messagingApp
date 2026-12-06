import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CSEN 503 Phase 8 Performance Evaluation Suite.
 *
 * Zero-dependency single-file Java 21 benchmark runner.
 * Usage:
 *   java tests/BenchmarkRunner.java [--host localhost] [--port 8080] [--count 50] [--mode all|wifi] [--label near]
 *
 * Measures:
 *   1. Latency (single-clock RTT over N messages: avg / min / max / p95)
 *   2. Protocol 1 (JSON /ws) vs Protocol 2 (CHATBIN v1 /ws-bin): RTT & wire-byte overhead
 *   3. Scalability (2, 10, 25, 50 concurrent active connections)
 *   4. Additional Feature Comparisons:
 *      - Phase 6: Authenticated SQLite persistence & history load scaling (10, 50, 200 messages)
 *      - Phase 7 preview: Plaintext vs AES-256-GCM end-to-end encrypted payload (RTT & wire bytes)
 */
public class BenchmarkRunner {

    private static final int MAGIC = 0x4348;
    private static final byte VERSION = 0x01;
    private static final int HEADER_SIZE = 10;
    private static final int TRAILER_SIZE = 2;

    private static final byte OP_LOGIN = 0x01;
    private static final byte OP_MESSAGE = 0x02;
    private static final byte OP_ACK = 0x03;

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final SecureRandom RNG = new SecureRandom();

    public static void main(String[] args) throws Exception {
        String host = arg(args, "--host", "localhost");
        int port = Integer.parseInt(arg(args, "--port", "8080"));
        int count = Integer.parseInt(arg(args, "--count", "50"));
        String mode = arg(args, "--mode", "all");
        String label = arg(args, "--label", "local");

        String httpBase = "http://" + host + ":" + port;
        String wsBase = "ws://" + host + ":" + port;
        String runTag = String.valueOf(System.currentTimeMillis() % 100000);

        System.out.println("=== CSEN 503 Phase 8 Performance Evaluation ===");
        System.out.println("Target: " + httpBase + " | Messages/trial: " + count + " | Mode: " + mode);

        // Verify server is reachable
        HttpResponse<String> pingResp = HTTP.send(
                HttpRequest.newBuilder(URI.create(httpBase + "/api/metrics")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (pingResp.statusCode() != 200) {
            throw new IllegalStateException("Server not reachable at " + httpBase + " (status " + pingResp.statusCode() + ")");
        }

        if ("wifi".equalsIgnoreCase(mode)) {
            Stats jsonWifi = runProtocolLatencyTrial(wsBase, false, count, "Hello from Wi-Fi test!", runTag + "_wifi_j");
            Stats binWifi = runProtocolLatencyTrial(wsBase, true, count, "Hello from Wi-Fi test!", runTag + "_wifi_b");
            System.out.printf(Locale.US,
                    "%nWi-Fi Label [%s] (n=%d):%n  JSON   : avg=%.2f ms, min=%.2f ms, max=%.2f ms, p95=%.2f ms%n  CHATBIN: avg=%.2f ms, min=%.2f ms, max=%.2f ms, p95=%.2f ms%n",
                    label, count,
                    jsonWifi.avg, jsonWifi.min, jsonWifi.max, jsonWifi.p95,
                    binWifi.avg, binWifi.min, binWifi.max, binWifi.p95);
            return;
        }

        // Warmup (5 messages each so JIT + SQLite WAL are warm)
        runProtocolLatencyTrial(wsBase, false, 5, "warmup", runTag + "_warm_j");
        runProtocolLatencyTrial(wsBase, true, 5, "warmup", runTag + "_warm_b");

        // Metric 1 & 2: Protocol 1 (JSON) vs Protocol 2 (CHATBIN) — Short & Medium payloads
        String shortBody = "Hello CSEN 503!";
        String mediumBody = "Performance evaluation payload for CSEN 503 real-time messaging benchmark comparing JSON and CHATBIN v1 framing overhead.";

        Stats jsonShort = runProtocolLatencyTrial(wsBase, false, count, shortBody, runTag + "_p1_s");
        Stats binShort = runProtocolLatencyTrial(wsBase, true, count, shortBody, runTag + "_p2_s");
        Stats jsonMed = runProtocolLatencyTrial(wsBase, false, count, mediumBody, runTag + "_p1_m");
        Stats binMed = runProtocolLatencyTrial(wsBase, true, count, mediumBody, runTag + "_p2_m");

        // Metric 3: Scalability under 2, 10, 25, 50 concurrent connections
        int[] scales = {2, 10, 25, 50};
        List<ScaleResult> scaleResults = new ArrayList<>();
        for (int nClients : scales) {
            scaleResults.add(runScalabilityTrial(wsBase, nClients, Math.min(count, 30), runTag + "_sc_" + nClients));
        }

        // Feature Comparison A (Phase 6): SQLite History Load & Auth Scaling
        List<HistoryScaleResult> historyResults = runHistoryScalingTrial(httpBase, wsBase, runTag + "_hist");

        // Feature Comparison B (Phase 7 preview): Plaintext vs AES-256-GCM Encrypted Payload
        CryptoComparison cryptoCompJson = runEncryptedComparisonTrial(wsBase, false, count, shortBody, runTag + "_enc_j");
        CryptoComparison cryptoCompBin = runEncryptedComparisonTrial(wsBase, true, count, shortBody, runTag + "_enc_b");

        // Build Markdown report + CSV
        String markdown = formatMarkdown(httpBase, count, jsonShort, binShort, jsonMed, binMed,
                scaleResults, historyResults, cryptoCompJson, cryptoCompBin);
        String csv = formatCsv(jsonShort, binShort, jsonMed, binMed, scaleResults, cryptoCompJson, cryptoCompBin);

        Path resultsDir = Path.of("tests", "results");
        Files.createDirectories(resultsDir);
        Files.writeString(resultsDir.resolve("benchmark-results.md"), markdown, StandardCharsets.UTF_8);
        Files.writeString(resultsDir.resolve("benchmark-results.csv"), csv, StandardCharsets.UTF_8);

        System.out.println("\n" + markdown);
        System.out.println("Saved results to tests/results/benchmark-results.md and tests/results/benchmark-results.csv");
    }

    // ---------- Trial 1 & 2: Single-Clock Latency & Protocol Comparison ----------

    private static Stats runProtocolLatencyTrial(String wsBase, boolean binary, int count, String body, String tag) throws Exception {
        String sender = "bench_a_" + tag;
        String receiver = "bench_b_" + tag;
        BlockingQueue<Frame> senderIn = new LinkedBlockingQueue<>();
        BlockingQueue<Frame> receiverIn = new LinkedBlockingQueue<>();

        WebSocket wsA = openSocket(wsBase + (binary ? "/ws-bin" : "/ws"), binary, senderIn);
        WebSocket wsB = openSocket(wsBase + (binary ? "/ws-bin" : "/ws"), binary, receiverIn);
        try {
            sendLogin(wsA, binary, sender, 0);
            sendLogin(wsB, binary, receiver, 0);
            waitForAny(senderIn);
            waitForAny(receiverIn);

            List<Double> ackRtts = new ArrayList<>(count);
            List<Double> e2eRtts = new ArrayList<>(count);
            long totalWireBytes = 0;

            long trialStart = System.nanoTime();
            for (int i = 0; i < count; i++) {
                String msgId = tag + "-" + i;
                long t0 = System.nanoTime();
                int wireBytes = sendMessage(wsA, binary, msgId, sender, receiver, body);
                totalWireBytes += wireBytes;

                waitForType(senderIn, "ack", msgId);
                double ackMs = (System.nanoTime() - t0) / 1_000_000.0;

                waitForType(receiverIn, "message", msgId);
                double e2eMs = (System.nanoTime() - t0) / 1_000_000.0;

                ackRtts.add(ackMs);
                e2eRtts.add(e2eMs);
            }
            double totalSec = (System.nanoTime() - trialStart) / 1_000_000_000.0;
            return Stats.from(e2eRtts, ackRtts, (double) totalWireBytes / count, count / totalSec);
        } finally {
            closeQuietly(wsA);
            closeQuietly(wsB);
        }
    }

    // ---------- Trial 3: Scalability ----------

    private static ScaleResult runScalabilityTrial(String wsBase, int totalClients, int probeMsgs, String tag) throws Exception {
        List<WebSocket> idleSockets = new ArrayList<>();
        try {
            // Open (totalClients - 2) concurrent background clients (half JSON, half CHATBIN)
            for (int i = 0; i < totalClients - 2; i++) {
                boolean bin = (i % 2 == 1);
                BlockingQueue<Frame> q = new LinkedBlockingQueue<>();
                WebSocket s = openSocket(wsBase + (bin ? "/ws-bin" : "/ws"), bin, q);
                sendLogin(s, bin, "idle_" + tag + "_" + i, 0);
                idleSockets.add(s);
            }
            Thread.sleep(150);

            Stats jsonProbe = runProtocolLatencyTrial(wsBase, false, probeMsgs, "scale probe msg", tag + "_j");
            Stats binProbe = runProtocolLatencyTrial(wsBase, true, probeMsgs, "scale probe msg", tag + "_b");
            return new ScaleResult(totalClients, jsonProbe, binProbe);
        } finally {
            for (WebSocket s : idleSockets) {
                closeQuietly(s);
            }
            Thread.sleep(100);
        }
    }

    // ---------- Feature Comparison A: Phase 6 Auth + SQLite History Scaling ----------

    private static List<HistoryScaleResult> runHistoryScalingTrial(String httpBase, String wsBase, String tag) throws Exception {
        String userA = "hist_a_" + tag;
        String userB = "hist_b_" + tag;

        long regStart = System.nanoTime();
        String tokenA = registerUser(httpBase, userA, "pass1234");
        double registerMs = (System.nanoTime() - regStart) / 1_000_000.0;
        registerUser(httpBase, userB, "pass1234");

        long loginStart = System.nanoTime();
        String freshToken = loginUser(httpBase, userA, "pass1234");
        double loginMs = (System.nanoTime() - loginStart) / 1_000_000.0;

        BlockingQueue<Frame> inA = new LinkedBlockingQueue<>();
        WebSocket wsA = openSocket(wsBase + "/ws?token=" + URLEncoder.encode(tokenA, StandardCharsets.UTF_8), false, inA);

        List<HistoryScaleResult> out = new ArrayList<>();
        int[] milestones = {10, 50, 200};
        int sent = 0;
        try {
            sendLogin(wsA, false, userA, 0);
            waitForAny(inA);

            for (int target : milestones) {
                while (sent < target) {
                    String id = tag + "-h-" + sent;
                    sendMessage(wsA, false, id, userA, userB, "Persisted history message #" + sent);
                    waitForType(inA, "ack", id);
                    sent++;
                }

                // Measure 5 fetches of GET /api/history and take average
                double sumMs = 0;
                int payloadBytes = 0;
                for (int r = 0; r < 5; r++) {
                    long t0 = System.nanoTime();
                    HttpResponse<String> resp = HTTP.send(
                            HttpRequest.newBuilder(URI.create(httpBase + "/api/history"))
                                    .header("Authorization", "Bearer " + freshToken)
                                    .GET().build(),
                            HttpResponse.BodyHandlers.ofString());
                    sumMs += (System.nanoTime() - t0) / 1_000_000.0;
                    payloadBytes = resp.body().getBytes(StandardCharsets.UTF_8).length;
                }
                out.add(new HistoryScaleResult(target, sumMs / 5.0, payloadBytes, registerMs, loginMs));
            }
        } finally {
            closeQuietly(wsA);
        }
        return out;
    }

    // ---------- Feature Comparison B: Plaintext vs AES-256-GCM Encrypted ----------

    private static CryptoComparison runEncryptedComparisonTrial(String wsBase, boolean binary, int count, String plainBody, String tag) throws Exception {
        Stats plain = runProtocolLatencyTrial(wsBase, binary, count, plainBody, tag + "_plain");

        KeyGenerator kg = KeyGenerator.getInstance("AES");
        kg.init(256);
        SecretKey key = kg.generateKey();

        String sender = "enc_a_" + tag;
        String receiver = "enc_b_" + tag;
        BlockingQueue<Frame> senderIn = new LinkedBlockingQueue<>();
        BlockingQueue<Frame> receiverIn = new LinkedBlockingQueue<>();

        WebSocket wsA = openSocket(wsBase + (binary ? "/ws-bin" : "/ws"), binary, senderIn);
        WebSocket wsB = openSocket(wsBase + (binary ? "/ws-bin" : "/ws"), binary, receiverIn);
        try {
            sendLogin(wsA, binary, sender, 0);
            sendLogin(wsB, binary, receiver, 0);
            waitForAny(senderIn);
            waitForAny(receiverIn);

            List<Double> e2eRtts = new ArrayList<>(count);
            List<Double> ackRtts = new ArrayList<>(count);
            long totalWireBytes = 0;
            long trialStart = System.nanoTime();

            for (int i = 0; i < count; i++) {
                String msgId = tag + "-e-" + i;
                long t0 = System.nanoTime();

                // Client-side AES-256-GCM encrypt
                byte[] iv = new byte[12];
                RNG.nextBytes(iv);
                Cipher enc = Cipher.getInstance("AES/GCM/NoPadding");
                enc.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
                byte[] cipherBytes = enc.doFinal(plainBody.getBytes(StandardCharsets.UTF_8));
                String wireBody = "ENC1:" + Base64.getEncoder().encodeToString(iv) + ":"
                        + Base64.getEncoder().encodeToString(cipherBytes);

                int wireBytes = sendMessage(wsA, binary, msgId, sender, receiver, wireBody);
                totalWireBytes += wireBytes;

                waitForType(senderIn, "ack", msgId);
                double ackMs = (System.nanoTime() - t0) / 1_000_000.0;

                Frame delivered = waitForType(receiverIn, "message", msgId);
                // Client-side AES-256-GCM decrypt
                String[] parts = delivered.body.split(":", 3);
                Cipher dec = Cipher.getInstance("AES/GCM/NoPadding");
                dec.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, Base64.getDecoder().decode(parts[1])));
                String decrypted = new String(dec.doFinal(Base64.getDecoder().decode(parts[2])), StandardCharsets.UTF_8);
                if (!plainBody.equals(decrypted)) {
                    throw new AssertionError("Decrypted payload mismatch");
                }
                double e2eMs = (System.nanoTime() - t0) / 1_000_000.0;

                ackRtts.add(ackMs);
                e2eRtts.add(e2eMs);
            }
            double totalSec = (System.nanoTime() - trialStart) / 1_000_000_000.0;
            Stats encStats = Stats.from(e2eRtts, ackRtts, (double) totalWireBytes / count, count / totalSec);
            return new CryptoComparison(binary ? "CHATBIN v1" : "JSON", plain, encStats);
        } finally {
            closeQuietly(wsA);
            closeQuietly(wsB);
        }
    }

    // ---------- REST Auth Helpers ----------

    private static String registerUser(String httpBase, String username, String password) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}";
        HttpResponse<String> resp = HTTP.send(
                HttpRequest.newBuilder(URI.create(httpBase + "/api/auth/register"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 201) {
            throw new IllegalStateException("Register failed: " + resp.statusCode() + " " + resp.body());
        }
        return extractJsonString(resp.body(), "token");
    }

    private static String loginUser(String httpBase, String username, String password) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}";
        HttpResponse<String> resp = HTTP.send(
                HttpRequest.newBuilder(URI.create(httpBase + "/api/auth/login"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("Login failed: " + resp.statusCode() + " " + resp.body());
        }
        return extractJsonString(resp.body(), "token");
    }

    // ---------- Minimal JSON + CHATBIN v1 Wire Helpers ----------

    private static WebSocket openSocket(String url, boolean binary, BlockingQueue<Frame> inbox) throws Exception {
        return HTTP.newWebSocketBuilder().buildAsync(URI.create(url), new WebSocket.Listener() {
            private final StringBuilder textBuf = new StringBuilder();
            private final ByteArrayOutputStream binBuf = new ByteArrayOutputStream();

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                textBuf.append(data);
                if (last) {
                    String s = textBuf.toString();
                    textBuf.setLength(0);
                    if (!binary) inbox.offer(decodeJson(s));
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
                    if (binary) inbox.offer(decodeChatBin(full));
                }
                webSocket.request(1);
                return CompletableFuture.completedFuture(null);
            }
        }).get(5, TimeUnit.SECONDS);
    }

    private static void sendLogin(WebSocket ws, boolean binary, String from, long lastSeen) throws Exception {
        if (!binary) {
            String json = "{\"type\":\"login\",\"from\":\"" + from + "\",\"lastSeen\":" + lastSeen + "}";
            ws.sendText(json, true).get(5, TimeUnit.SECONDS);
        } else {
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            writeStr16(payload, from);
            writeLong(payload, lastSeen);
            ws.sendBinary(ByteBuffer.wrap(wrapChatBin(OP_LOGIN, payload.toByteArray())), true).get(5, TimeUnit.SECONDS);
        }
    }

    private static int sendMessage(WebSocket ws, boolean binary, String id, String from, String to, String body) throws Exception {
        long ts = System.currentTimeMillis();
        if (!binary) {
            String json = "{\"id\":\"" + id + "\",\"from\":\"" + from + "\",\"to\":\"" + to
                    + "\",\"type\":\"message\",\"timestamp\":" + ts + ",\"body\":\"" + escapeJson(body) + "\"}";
            int len = json.getBytes(StandardCharsets.UTF_8).length;
            ws.sendText(json, true).get(5, TimeUnit.SECONDS);
            return len;
        } else {
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            writeStr16(payload, id);
            writeStr16(payload, from);
            writeStr16(payload, to);
            writeLong(payload, ts);
            writeLong(payload, 0L);
            writeStr16(payload, body);
            byte[] frame = wrapChatBin(OP_MESSAGE, payload.toByteArray());
            ws.sendBinary(ByteBuffer.wrap(frame), true).get(5, TimeUnit.SECONDS);
            return frame.length;
        }
    }

    private static byte[] wrapChatBin(byte opcode, byte[] payload) {
        byte[] frame = new byte[HEADER_SIZE + payload.length + TRAILER_SIZE];
        ByteBuffer out = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN);
        out.putShort((short) MAGIC);
        out.put(VERSION);
        out.put(opcode);
        out.put((byte) 0);
        out.put((byte) 0);
        out.putInt(payload.length);
        out.put(payload);
        out.putShort((short) crc16Ccitt(frame, 0, HEADER_SIZE + payload.length));
        return frame;
    }

    private static Frame decodeChatBin(byte[] frame) {
        ByteBuffer buf = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN);
        buf.position(3);
        byte op = buf.get();
        buf.position(6);
        int payloadLen = buf.getInt();
        ByteBuffer payload = ByteBuffer.wrap(frame, HEADER_SIZE, payloadLen).order(ByteOrder.BIG_ENDIAN);
        if (op == OP_ACK) {
            return new Frame("ack", readStr16(payload), "");
        }
        if (op == OP_MESSAGE) {
            String id = readStr16(payload);
            readStr16(payload); // from
            readStr16(payload); // to
            payload.getLong();  // ts
            payload.getLong();  // seq
            String body = readStr16(payload);
            return new Frame("message", id, body);
        }
        return new Frame("other", "", "");
    }

    private static Frame decodeJson(String s) {
        String type = extractJsonString(s, "type");
        String id = extractJsonString(s, "id");
        String body = extractJsonString(s, "body");
        return new Frame(type, id, body);
    }

    private static String extractJsonString(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        return m.find() ? m.group(1).replace("\\\"", "\"").replace("\\\\", "\\") : "";
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void writeStr16(ByteArrayOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.write((b.length >>> 8) & 0xFF);
        out.write(b.length & 0xFF);
        out.write(b);
    }

    private static String readStr16(ByteBuffer buf) {
        int len = Short.toUnsignedInt(buf.getShort());
        byte[] b = new byte[len];
        buf.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static void writeLong(ByteArrayOutputStream out, long v) throws IOException {
        out.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array());
    }

    private static int crc16Ccitt(byte[] data, int offset, int length) {
        int crc = 0xFFFF;
        for (int i = offset; i < offset + length; i++) {
            crc ^= (data[i] & 0xFF) << 8;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 0x8000) != 0 ? (((crc << 1) ^ 0x1021) & 0xFFFF) : ((crc << 1) & 0xFFFF);
            }
        }
        return crc;
    }

    private static Frame waitForAny(BlockingQueue<Frame> q) throws InterruptedException {
        return q.poll(3, TimeUnit.SECONDS);
    }

    private static Frame waitForType(BlockingQueue<Frame> q, String type, String expectedId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            Frame f = q.poll(200, TimeUnit.MILLISECONDS);
            if (f != null && type.equals(f.type) && expectedId.equals(f.id)) {
                return f;
            }
        }
        throw new AssertionError("Timed out waiting for " + type + " id=" + expectedId);
    }

    private static void closeQuietly(WebSocket ws) {
        try {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    private static String arg(String[] args, String flag, String def) {
        for (int i = 0; i < args.length - 1; i++) {
            if (flag.equals(args[i])) return args[i + 1];
        }
        return def;
    }

    // ---------- Reporting ----------

    private static String formatMarkdown(String target, int count,
                                         Stats jsonShort, Stats binShort,
                                         Stats jsonMed, Stats binMed,
                                         List<ScaleResult> scaleResults,
                                         List<HistoryScaleResult> historyResults,
                                         CryptoComparison cryptoJson,
                                         CryptoComparison cryptoBin) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Phase 8 Performance Evaluation Results\n\n");
        sb.append("- **Generated**: ").append(Instant.now()).append("\n");
        sb.append("- **Target**: `").append(target).append("`\n");
        sb.append("- **Clock**: Single-device monotonic `System.nanoTime()` (zero clock skew)\n");
        sb.append("- **Samples per trial**: ").append(count).append(" messages\n\n");

        sb.append("## Metric 1 & 2: Latency & Protocol Comparison (JSON vs. CHATBIN v1)\n\n");
        sb.append("| Protocol & Payload | Avg E2E RTT (ms) | Min (ms) | Max (ms) | P95 (ms) | Avg ACK RTT (ms) | Avg Wire Size (B) | Throughput (msg/s) |\n");
        sb.append("|---|---:|---:|---:|---:|---:|---:|---:|\n");
        appendStatsRow(sb, "P1: JSON (short, 15 B body)", jsonShort);
        appendStatsRow(sb, "P2: CHATBIN v1 (short, 15 B body)", binShort);
        appendStatsRow(sb, "P1: JSON (medium, 121 B body)", jsonMed);
        appendStatsRow(sb, "P2: CHATBIN v1 (medium, 121 B body)", binMed);

        double shortSavings = 100.0 * (1.0 - (binShort.avgWireBytes / jsonShort.avgWireBytes));
        double medSavings = 100.0 * (1.0 - (binMed.avgWireBytes / jsonMed.avgWireBytes));
        sb.append(String.format(Locale.US,
                "\n- **Wire-size savings (CHATBIN vs. JSON)**: **%.1f%% smaller** for short messages (%.0f B vs %.0f B) and **%.1f%% smaller** for medium messages (%.0f B vs %.0f B).\n\n",
                shortSavings, binShort.avgWireBytes, jsonShort.avgWireBytes,
                medSavings, binMed.avgWireBytes, jsonMed.avgWireBytes));

        sb.append("## Metric 3: Scalability Under Concurrent Connections\n\n");
        sb.append("| Active Connections | JSON Avg RTT (ms) | JSON P95 (ms) | CHATBIN Avg RTT (ms) | CHATBIN P95 (ms) |\n");
        sb.append("|---:|---:|---:|---:|---:|\n");
        for (ScaleResult r : scaleResults) {
            sb.append(String.format(Locale.US, "| %d | %.2f | %.2f | %.2f | %.2f |\n",
                    r.clients, r.json.avg, r.json.p95, r.binary.avg, r.binary.p95));
        }

        sb.append("\n## Additional Feature Comparison A (Phase 6): SQLite Auth & History Scaling\n\n");
        if (!historyResults.isEmpty()) {
            HistoryScaleResult first = historyResults.get(0);
            sb.append(String.format(Locale.US,
                    "- **PBKDF2-HMAC-SHA256 Auth Cost** (65,536 iterations): Register `%.2f ms`, Login `%.2f ms`\n\n",
                    first.registerMs, first.loginMs));
        }
        sb.append("| Stored Messages in SQLite | Avg `GET /api/history` Latency (ms) | Response Size (B) |\n");
        sb.append("|---:|---:|---:|\n");
        for (HistoryScaleResult h : historyResults) {
            sb.append(String.format(Locale.US, "| %d | %.2f | %d |\n",
                    h.messageCount, h.fetchAvgMs, h.responseBytes));
        }

        sb.append("\n## Additional Feature Comparison B (Phase 7 Preview): Plaintext vs. AES-256-GCM Encrypted\n\n");
        sb.append("| Protocol | Mode | Avg E2E RTT (ms) | P95 (ms) | Avg Wire Size (B) | Overhead |\n");
        sb.append("|---|---|---:|---:|---:|---:|\n");
        appendCryptoRows(sb, cryptoJson);
        appendCryptoRows(sb, cryptoBin);

        return sb.toString();
    }

    private static void appendStatsRow(StringBuilder sb, String label, Stats s) {
        sb.append(String.format(Locale.US, "| %s | %.2f | %.2f | %.2f | %.2f | %.2f | %.1f | %.1f |\n",
                label, s.avg, s.min, s.max, s.p95, s.ackAvg, s.avgWireBytes, s.throughput));
    }

    private static void appendCryptoRows(StringBuilder sb, CryptoComparison c) {
        double byteOverhead = c.encrypted.avgWireBytes - c.plain.avgWireBytes;
        double rttOverhead = c.encrypted.avg - c.plain.avg;
        sb.append(String.format(Locale.US, "| %s | Plaintext | %.2f | %.2f | %.1f | baseline |\n",
                c.protocol, c.plain.avg, c.plain.p95, c.plain.avgWireBytes));
        sb.append(String.format(Locale.US, "| %s | AES-256-GCM | %.2f | %.2f | %.1f | %+.2f ms / %+.0f B |\n",
                c.protocol, c.encrypted.avg, c.encrypted.p95, c.encrypted.avgWireBytes, rttOverhead, byteOverhead));
    }

    private static String formatCsv(Stats jsonShort, Stats binShort, Stats jsonMed, Stats binMed,
                                    List<ScaleResult> scaleResults, CryptoComparison cj, CryptoComparison cb) {
        StringBuilder sb = new StringBuilder();
        sb.append("category,label,avg_e2e_ms,min_ms,max_ms,p95_ms,avg_ack_ms,avg_wire_bytes,throughput_mps\n");
        csvRow(sb, "protocol", "json_short", jsonShort);
        csvRow(sb, "protocol", "chatbin_short", binShort);
        csvRow(sb, "protocol", "json_medium", jsonMed);
        csvRow(sb, "protocol", "chatbin_medium", binMed);
        for (ScaleResult r : scaleResults) {
            csvRow(sb, "scalability_json", r.clients + "_clients", r.json);
            csvRow(sb, "scalability_chatbin", r.clients + "_clients", r.binary);
        }
        csvRow(sb, "crypto_json", "plaintext", cj.plain);
        csvRow(sb, "crypto_json", "aes_256_gcm", cj.encrypted);
        csvRow(sb, "crypto_chatbin", "plaintext", cb.plain);
        csvRow(sb, "crypto_chatbin", "aes_256_gcm", cb.encrypted);
        return sb.toString();
    }

    private static void csvRow(StringBuilder sb, String cat, String label, Stats s) {
        sb.append(String.format(Locale.US, "%s,%s,%.3f,%.3f,%.3f,%.3f,%.3f,%.1f,%.2f\n",
                cat, label, s.avg, s.min, s.max, s.p95, s.ackAvg, s.avgWireBytes, s.throughput));
    }

    private record Frame(String type, String id, String body) {}
    private record ScaleResult(int clients, Stats json, Stats binary) {}
    private record HistoryScaleResult(int messageCount, double fetchAvgMs, int responseBytes, double registerMs, double loginMs) {}
    private record CryptoComparison(String protocol, Stats plain, Stats encrypted) {}

    private static class Stats {
        final double avg, min, max, p95, ackAvg, avgWireBytes, throughput;

        Stats(double avg, double min, double max, double p95, double ackAvg, double avgWireBytes, double throughput) {
            this.avg = avg;
            this.min = min;
            this.max = max;
            this.p95 = p95;
            this.ackAvg = ackAvg;
            this.avgWireBytes = avgWireBytes;
            this.throughput = throughput;
        }

        static Stats from(List<Double> e2e, List<Double> ack, double avgBytes, double throughput) {
            List<Double> sorted = new ArrayList<>(e2e);
            Collections.sort(sorted);
            double sum = 0;
            for (double v : sorted) sum += v;
            double ackSum = 0;
            for (double v : ack) ackSum += v;
            int p95Idx = Math.min(sorted.size() - 1, (int) Math.ceil(sorted.size() * 0.95) - 1);
            return new Stats(
                    sum / sorted.size(),
                    sorted.get(0),
                    sorted.get(sorted.size() - 1),
                    sorted.get(Math.max(0, p95Idx)),
                    ackSum / ack.size(),
                    avgBytes,
                    throughput
            );
        }
    }
}
