package com.team.chat.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Canonical internal representation of a chat protocol message, independent of wire encoding.
 * Both Protocol 1 (JSON) and Protocol 2 (CHATBIN v1) decode into and encode from this model.
 */
public class ChatPacket {

    private String type;
    private String id;
    private String from;
    private String to;
    private long timestamp;
    private long seq;
    private String body;
    private long lastSeen;
    private List<String> online = Collections.emptyList();
    private List<String> all = Collections.emptyList();
    private List<Long> lastSeenAt = Collections.emptyList();   // users packet: when each of "all" was last online (0 = online/unknown)
    private long clientTs;
    private double lastMsgRttMs = -1.0;
    private double lastPingRttMs = -1.0;

    public ChatPacket() {
    }

    public static ChatPacket ack(String id) {
        ChatPacket p = new ChatPacket();
        p.setType("ack");
        p.setId(id);
        return p;
    }

    public static ChatPacket users(List<String> online, List<String> all) {
        ChatPacket p = new ChatPacket();
        p.setType("users");
        p.setOnline(new ArrayList<>(online));
        p.setAll(new ArrayList<>(all));
        return p;
    }

    /**
     * Typing indicator: "from is typing to to". Relayed live, never stored or acked.
     */
    public static ChatPacket typing(String from, String to) {
        ChatPacket p = new ChatPacket();
        p.setType("typing");
        p.setFrom(from);
        p.setTo(to);
        return p;
    }

    public static ChatPacket users(List<String> online, List<String> all, List<Long> lastSeenAt) {
        ChatPacket p = users(online, all);
        p.setLastSeenAt(new ArrayList<>(lastSeenAt));
        return p;
    }

    /**
     * Read receipt: "from has read everything to up to and including message id". Relayed live, never stored.
     */
    public static ChatPacket read(String from, String to, String id) {
        ChatPacket p = new ChatPacket();
        p.setType("read");
        p.setFrom(from);
        p.setTo(to);
        p.setId(id);
        return p;
    }

    public static ChatPacket pong(long clientTs) {
        ChatPacket p = new ChatPacket();
        p.setType("pong");
        p.setClientTs(clientTs);
        return p;
    }

    /**
     * Returns an independent copy of this chat message with the canonical sender and sequence number.
     */
    public ChatPacket copyForDelivery(String verifiedSender, long assignedSeq) {
        ChatPacket copy = new ChatPacket();
        copy.setType("message");
        copy.setId(this.id);
        copy.setFrom(verifiedSender);
        copy.setTo(this.to);
        copy.setTimestamp(this.timestamp);
        copy.setSeq(assignedSeq);
        copy.setBody(this.body);
        return copy;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getFrom() {
        return from;
    }

    public void setFrom(String from) {
        this.from = from;
    }

    public String getTo() {
        return to;
    }

    public void setTo(String to) {
        this.to = to;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(long timestamp) {
        this.timestamp = timestamp;
    }

    public long getSeq() {
        return seq;
    }

    public void setSeq(long seq) {
        this.seq = seq;
    }

    public String getBody() {
        return body;
    }

    public void setBody(String body) {
        this.body = body;
    }

    public long getLastSeen() {
        return lastSeen;
    }

    public void setLastSeen(long lastSeen) {
        this.lastSeen = lastSeen;
    }

    public List<String> getOnline() {
        return online;
    }

    public void setOnline(List<String> online) {
        this.online = online == null ? Collections.emptyList() : online;
    }

    public List<String> getAll() {
        return all;
    }

    public void setAll(List<String> all) {
        this.all = all == null ? Collections.emptyList() : all;
    }

    public List<Long> getLastSeenAt() {
        return lastSeenAt;
    }

    public void setLastSeenAt(List<Long> lastSeenAt) {
        this.lastSeenAt = lastSeenAt == null ? Collections.emptyList() : lastSeenAt;
    }

    public long getClientTs() {
        return clientTs;
    }

    public void setClientTs(long clientTs) {
        this.clientTs = clientTs;
    }

    public double getLastMsgRttMs() {
        return lastMsgRttMs;
    }

    public void setLastMsgRttMs(double lastMsgRttMs) {
        this.lastMsgRttMs = lastMsgRttMs;
    }

    public double getLastPingRttMs() {
        return lastPingRttMs;
    }

    public void setLastPingRttMs(double lastPingRttMs) {
        this.lastPingRttMs = lastPingRttMs;
    }
}
