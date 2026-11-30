package com.team.chat.metrics;

import com.team.chat.protocol.ProtocolType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Collects real-time server and protocol metrics and pushes live updates to /ws-metrics subscribers.
 */
@Service
public class MetricsService {

    private static final int HISTORY_SECONDS = 60;
    private static final long MIN_PUSH_INTERVAL_MS = 150;

    private final ObjectMapper mapper = new ObjectMapper();
    private final long startedAtMs = System.currentTimeMillis();

    // Active chat connections (excluding /ws-metrics dashboard observers)
    private final Map<String, ProtocolType> activeSessions = new ConcurrentHashMap<>();
    private final Map<String, String> activeUserProtocols = new ConcurrentHashMap<>();

    // Dashboard WebSocket subscribers
    private final Set<WebSocketSession> subscribers = new CopyOnWriteArraySet<>();
    private final AtomicLong lastPushMs = new AtomicLong(0);

    // Counters
    private final LongAdder totalMessages = new LongAdder();
    private final LongAdder totalAcks = new LongAdder();
    private final LongAdder totalReplayed = new LongAdder();
    private final LongAdder totalDuplicatesIgnored = new LongAdder();
    private final LongAdder protocolErrors = new LongAdder();

    private final LongAdder jsonMessagesIn = new LongAdder();
    private final LongAdder jsonMessagesOut = new LongAdder();
    private final LongAdder jsonBytesIn = new LongAdder();
    private final LongAdder jsonBytesOut = new LongAdder();

    private final LongAdder binaryMessagesIn = new LongAdder();
    private final LongAdder binaryMessagesOut = new LongAdder();
    private final LongAdder binaryBytesIn = new LongAdder();
    private final LongAdder binaryBytesOut = new LongAdder();

    // Sliding 1-second rate window + 60-second history buckets
    private final Deque<Long> recentMessageTimestamps = new ArrayDeque<>();
    private final Map<Long, SecondBucket> historyBuckets = new LinkedHashMap<>();
    private long peakMessagesPerSecond = 0;

    // Latency accumulators (milliseconds)
    private final LatencyStats serverProcessing = new LatencyStats();
    private final LatencyStats clientMsgRttAll = new LatencyStats();
    private final LatencyStats clientMsgRttJson = new LatencyStats();
    private final LatencyStats clientMsgRttBinary = new LatencyStats();
    private final LatencyStats clientPingRtt = new LatencyStats();

    private static class SecondBucket {
        long total;
        long json;
        long binary;
    }

    private static class LatencyStats {
        long count = 0;
        double sum = 0;
        double min = Double.POSITIVE_INFINITY;
        double max = 0;

        synchronized void record(double ms) {
            if (ms < 0 || Double.isNaN(ms) || Double.isInfinite(ms)) {
                return;
            }
            count++;
            sum += ms;
            if (ms < min) min = ms;
            if (ms > max) max = ms;
        }

        synchronized Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("count", count);
            m.put("avgMs", count == 0 ? 0.0 : round2(sum / count));
            m.put("minMs", count == 0 ? 0.0 : round2(min));
            m.put("maxMs", count == 0 ? 0.0 : round2(max));
            return m;
        }
    }

    public void addSubscriber(WebSocketSession session) {
        subscribers.add(session);
        sendSnapshotTo(session, snapshot());
    }

    public void removeSubscriber(WebSocketSession session) {
        subscribers.remove(session);
    }

    public void onConnectionOpened(String sessionId, ProtocolType protocol) {
        activeSessions.put(sessionId, protocol);
        pushIfDue();
    }

    public void onConnectionClosed(String sessionId) {
        if (activeSessions.remove(sessionId) != null) {
            pushIfDue();
        }
    }

    public void setUserOnline(String username, ProtocolType protocol) {
        activeUserProtocols.put(username, protocol.name());
        pushIfDue();
    }

    public void setUserOffline(String username) {
        if (activeUserProtocols.remove(username) != null) {
            pushIfDue();
        }
    }

    public void recordInboundChatMessage(ProtocolType protocol, int wireBytes) {
        totalMessages.increment();
        if (protocol == ProtocolType.JSON) {
            jsonMessagesIn.increment();
            jsonBytesIn.add(wireBytes);
        } else {
            binaryMessagesIn.increment();
            binaryBytesIn.add(wireBytes);
        }
        recordRateSample(protocol);
        pushIfDue();
    }

    public void recordOutboundChatMessage(ProtocolType protocol, int wireBytes, boolean isReplay) {
        if (isReplay) {
            totalReplayed.increment();
        }
        if (protocol == ProtocolType.JSON) {
            jsonMessagesOut.increment();
            jsonBytesOut.add(wireBytes);
        } else {
            binaryMessagesOut.increment();
            binaryBytesOut.add(wireBytes);
        }
        pushIfDue();
    }

    public void recordAckSent() {
        totalAcks.increment();
    }

    public void recordDuplicateIgnored() {
        totalDuplicatesIgnored.increment();
        pushIfDue();
    }

    public void recordProtocolError() {
        protocolErrors.increment();
        pushIfDue();
    }

    public void recordServerProcessingNanos(long elapsedNanos) {
        serverProcessing.record(elapsedNanos / 1_000_000.0);
    }

    public void recordClientRtt(ProtocolType protocol, double msgRttMs, double pingRttMs) {
        boolean updated = false;
        if (msgRttMs >= 0 && msgRttMs <= 60_000) {
            clientMsgRttAll.record(msgRttMs);
            if (protocol == ProtocolType.JSON) {
                clientMsgRttJson.record(msgRttMs);
            } else {
                clientMsgRttBinary.record(msgRttMs);
            }
            updated = true;
        }
        if (pingRttMs >= 0 && pingRttMs <= 60_000) {
            clientPingRtt.record(pingRttMs);
            updated = true;
        }
        if (updated) {
            pushIfDue();
        }
    }

    private synchronized void recordRateSample(ProtocolType protocol) {
        long nowMs = System.currentTimeMillis();
        recentMessageTimestamps.addLast(nowMs);
        pruneOldTimestamps(nowMs);
        if (recentMessageTimestamps.size() > peakMessagesPerSecond) {
            peakMessagesPerSecond = recentMessageTimestamps.size();
        }

        long sec = nowMs / 1000;
        SecondBucket bucket = historyBuckets.computeIfAbsent(sec, k -> new SecondBucket());
        bucket.total++;
        if (protocol == ProtocolType.JSON) {
            bucket.json++;
        } else {
            bucket.binary++;
        }
        pruneHistory(sec);
    }

    private void pruneOldTimestamps(long nowMs) {
        long cutoff = nowMs - 1000;
        while (!recentMessageTimestamps.isEmpty() && recentMessageTimestamps.peekFirst() < cutoff) {
            recentMessageTimestamps.removeFirst();
        }
    }

    private void pruneHistory(long currentSec) {
        long minSec = currentSec - HISTORY_SECONDS + 1;
        while (!historyBuckets.isEmpty()) {
            Long oldest = historyBuckets.keySet().iterator().next();
            if (oldest < minSec) {
                historyBuckets.remove(oldest);
            } else {
                break;
            }
        }
    }

    /**
     * 1Hz background tick so throughput decays to 0 when idle and the live chart advances every second.
     */
    @Scheduled(fixedRate = 1000)
    public void tickSecond() {
        if (subscribers.isEmpty()) {
            return;
        }
        broadcastSnapshot(snapshot());
    }

    public Map<String, Object> snapshot() {
        long nowMs = System.currentTimeMillis();
        long currentSec = nowMs / 1000;

        int activeJson = 0;
        int activeBinary = 0;
        for (ProtocolType p : activeSessions.values()) {
            if (p == ProtocolType.JSON) activeJson++;
            else if (p == ProtocolType.BINARY) activeBinary++;
        }

        long msgPerSec;
        long peak;
        List<Map<String, Object>> history = new ArrayList<>(HISTORY_SECONDS);
        synchronized (this) {
            pruneOldTimestamps(nowMs);
            pruneHistory(currentSec);
            msgPerSec = recentMessageTimestamps.size();
            peak = peakMessagesPerSecond;
            for (long s = currentSec - HISTORY_SECONDS + 1; s <= currentSec; s++) {
                SecondBucket b = historyBuckets.get(s);
                Map<String, Object> point = new LinkedHashMap<>();
                point.put("sec", s);
                point.put("total", b == null ? 0 : b.total);
                point.put("json", b == null ? 0 : b.json);
                point.put("binary", b == null ? 0 : b.binary);
                history.add(point);
            }
        }

        long jIn = jsonMessagesIn.sum();
        long jOut = jsonMessagesOut.sum();
        long jBIn = jsonBytesIn.sum();
        long jBOut = jsonBytesOut.sum();
        long bIn = binaryMessagesIn.sum();
        long bOut = binaryMessagesOut.sum();
        long bBIn = binaryBytesIn.sum();
        long bBOut = binaryBytesOut.sum();

        Map<String, Object> jsonStats = new LinkedHashMap<>();
        jsonStats.put("activeConnections", activeJson);
        jsonStats.put("messagesIn", jIn);
        jsonStats.put("messagesOut", jOut);
        jsonStats.put("totalMessages", jIn + jOut);
        jsonStats.put("bytesIn", jBIn);
        jsonStats.put("bytesOut", jBOut);
        jsonStats.put("totalBytes", jBIn + jBOut);
        jsonStats.put("avgBytesPerMessage", (jIn + jOut) == 0 ? 0.0 : round2((double) (jBIn + jBOut) / (jIn + jOut)));
        jsonStats.put("msgRtt", clientMsgRttJson.toMap());

        Map<String, Object> binaryStats = new LinkedHashMap<>();
        binaryStats.put("activeConnections", activeBinary);
        binaryStats.put("messagesIn", bIn);
        binaryStats.put("messagesOut", bOut);
        binaryStats.put("totalMessages", bIn + bOut);
        binaryStats.put("bytesIn", bBIn);
        binaryStats.put("bytesOut", bBOut);
        binaryStats.put("totalBytes", bBIn + bBOut);
        binaryStats.put("avgBytesPerMessage", (bIn + bOut) == 0 ? 0.0 : round2((double) (bBIn + bBOut) / (bIn + bOut)));
        binaryStats.put("msgRtt", clientMsgRttBinary.toMap());

        Map<String, Object> protocols = new LinkedHashMap<>();
        protocols.put("json", jsonStats);
        protocols.put("binary", binaryStats);

        Map<String, Object> latency = new LinkedHashMap<>();
        latency.put("serverProcessing", serverProcessing.toMap());
        latency.put("clientMsgRtt", clientMsgRttAll.toMap());
        latency.put("clientPingRtt", clientPingRtt.toMap());

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("timestamp", Instant.ofEpochMilli(nowMs).toString());
        root.put("uptimeSeconds", (nowMs - startedAtMs) / 1000);
        root.put("activeConnections", activeSessions.size());
        root.put("dashboardSubscribers", subscribers.size());
        root.put("messagesPerSecond", msgPerSec);
        root.put("peakMessagesPerSecond", peak);
        root.put("totalMessages", totalMessages.sum());
        root.put("totalAcks", totalAcks.sum());
        root.put("totalReplayed", totalReplayed.sum());
        root.put("totalDuplicatesIgnored", totalDuplicatesIgnored.sum());
        root.put("protocolErrors", protocolErrors.sum());
        root.put("protocols", protocols);
        root.put("latency", latency);
        root.put("activeUsers", new TreeMap<>(activeUserProtocols));
        root.put("history", history);
        return root;
    }

    private void pushIfDue() {
        if (subscribers.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        long prev = lastPushMs.get();
        if (now - prev >= MIN_PUSH_INTERVAL_MS && lastPushMs.compareAndSet(prev, now)) {
            broadcastSnapshot(snapshot());
        }
    }

    private void broadcastSnapshot(Map<String, Object> snap) {
        String payload;
        try {
            payload = mapper.writeValueAsString(snap);
        } catch (Exception e) {
            return;
        }
        for (WebSocketSession s : subscribers) {
            sendText(s, payload);
        }
    }

    private void sendSnapshotTo(WebSocketSession session, Map<String, Object> snap) {
        try {
            sendText(session, mapper.writeValueAsString(snap));
        } catch (Exception ignored) {
        }
    }

    private void sendText(WebSocketSession session, String payload) {
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(payload));
                }
            }
        } catch (Exception e) {
            subscribers.remove(session);
        }
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
