package com.aermini.matchcore;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Blocking client. Call from an asynchronous task, never the Bukkit main thread. */
public final class MatchClient {
    private static final Gson GSON = new Gson();
    private static final int TIMEOUT_MS = 2500;
    private final URI endpoint;
    private final byte[] secret;
    private String token;
    private long expiresAt;

    public MatchClient(String address, String key) {
        endpoint = URI.create(address);
        if (!("https".equals(endpoint.getScheme()) || "http".equals(endpoint.getScheme()))
                || endpoint.getHost() == null || endpoint.getRawUserInfo() != null
                || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                || !("".equals(endpoint.getPath()) || "/".equals(endpoint.getPath()))) {
            throw new IllegalArgumentException("MatchCore endpoint must be an HTTP(S) origin");
        }
        if (key == null || key.trim().isEmpty()) throw new IllegalArgumentException("MatchCore HMAC secret is required");
        secret = key.getBytes(StandardCharsets.UTF_8);
    }

    public static final class Identity {
        public final String uuid;
        public final String name;
        public final String sessionid;

        public Identity(UUID uuid, String name) { this(uuid.toString(), name, null); }
        public Identity(UUID uuid, String name, String sessionid) { this(uuid.toString(), name, sessionid); }
        private Identity(String uuid, String name, String sessionid) {
            this.uuid = uuid;
            this.name = name;
            this.sessionid = sessionid;
        }
    }

    public static final class Room {
        public String proxy, group, game, server, name;
        public int online, reserved, minplayer, maxplayer, status;
        public boolean allowAfterJoin;
    }

    public static final class Session {
        public Identity player;
        public Room room;
    }

    public static final class ApiException extends IOException {
        public final int status;
        ApiException(int status) { super("MatchCore HTTP " + status); this.status = status; }
    }

    public Session join(Identity player, String proxy, String group, String game, UUID request) throws IOException {
        JsonObject body = withPlayer(player);
        body.add("proxy", GSON.toJsonTree(new String[]{proxy}));
        body.add("group", GSON.toJsonTree(new String[]{group}));
        if (game != null) body.add("game", GSON.toJsonTree(new String[]{game}));
        body.addProperty("requestid", request.toString());
        Session session = session(post("join?player=false", body), player);
        if (!proxy.equals(session.room.proxy) || !(group.equals(session.room.group)
                || session.room.group != null && session.room.group.startsWith(group + "/"))
                || (game != null && !game.equals(session.room.game))) throw new IOException("Unexpected room");
        return session;
    }

    public List<Room> rooms(String proxy) throws IOException { return rooms(proxy, null); }

    public List<Room> rooms(String proxy, String server) throws IOException {
        JsonObject filter = new JsonObject();
        filter.add("proxy", GSON.toJsonTree(new String[]{proxy}));
        if (server != null) filter.add("server", GSON.toJsonTree(new String[]{server}));
        List<Room> result = new ArrayList<>();
        // Each page is bounded by the server's configured limit.
        for (int page = 1; ; page++) {
            JsonObject data = post("info?player=false&p=" + page, filter);
            JsonArray entries = data.getAsJsonArray("game");
            for (JsonElement entry : entries) result.add(GSON.fromJson(entry, Room.class));
            if (entries.size() == 0 || result.size() >= data.get("games").getAsInt()) break;
        }
        return result;
    }

    public List<Session> pending(Identity player, String proxy, String server, String game) throws IOException {
        JsonObject body = withPlayer(player);
        body.addProperty("server", server);
        return sessions(post("pending", body), player, proxy, server, game);
    }

    public List<Session> active(Identity player, String proxy, String server, String game) throws IOException {
        return sessions(post("player", withPlayer(player)), player, proxy, server, game);
    }

    private List<Session> sessions(JsonObject response, Identity player, String proxy, String server, String game)
            throws IOException {
        JsonArray data = response.getAsJsonArray("sessions");
        List<Session> result = new ArrayList<>();
        for (JsonElement entry : data) {
            Session session = session(entry.getAsJsonObject(), player);
            if (server.equals(session.room.server) && proxy.equals(session.room.proxy)
                    && (game == null || game.equals(session.room.game))) result.add(session);
        }
        return result;
    }

    public void confirm(Identity player) throws IOException { post("confirm", withPlayer(player)); }
    public void leave(Identity player) throws IOException { post("leave", withPlayer(player)); }
    public void report(List<Room> rooms) throws IOException {
        for (int start = 0; start < rooms.size(); start += 100) {
            JsonArray batch = new JsonArray();
            for (Room room : rooms.subList(start, Math.min(start + 100, rooms.size()))) {
                JsonObject update = new JsonObject();
                update.addProperty("proxy", room.proxy);
                update.addProperty("group", room.group);
                update.addProperty("game", room.game);
                update.addProperty("status", room.status);
                batch.add(update);
            }
            JsonObject body = new JsonObject();
            body.add("rooms", batch);
            body.addProperty("ttlms", 30000);
            post("status", body);
        }
    }

    private static Session session(JsonObject data, Identity expected) throws IOException {
        Session session = GSON.fromJson(data, Session.class);
        if (session == null || session.room == null || session.room.game == null
                || session.room.server == null || session.room.server.isEmpty() || session.player == null
                || !expected.uuid.equals(session.player.uuid) || !expected.name.equals(session.player.name)
                || session.player.sessionid == null || session.player.sessionid.isEmpty()) {
            throw new IOException("Invalid MatchCore session");
        }
        return session;
    }

    private static JsonObject withPlayer(Identity player) {
        JsonObject body = new JsonObject();
        body.add("player", GSON.toJsonTree(player));
        return body;
    }

    private JsonObject post(String route, JsonObject body) throws IOException {
        String current = authorization(null);
        try {
            return send(route, body, current);
        } catch (ApiException error) {
            if (error.status != 401) throw error;
            return send(route, body, authorization(current));
        }
    }

    private synchronized String authorization(String rejected) throws IOException {
        if (token != null && !token.equals(rejected) && System.currentTimeMillis() + 100 < expiresAt) return token;
        JsonObject data = send("authorization", new JsonObject(), null);
        token = data.get("token").getAsString();
        expiresAt = data.get("expiresAt").getAsLong();
        return token;
    }

    private JsonObject send(String route, JsonObject body, String bearer) throws IOException {
        String path = "/v1/game/" + route;
        byte[] bytes = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = (HttpURLConnection) endpoint.resolve(path).toURL().openConnection();
        try {
            connection.setRequestMethod("POST");
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(bytes.length);
            connection.setRequestProperty("Content-Type", "application/json");
            if (bearer != null) {
                connection.setRequestProperty("Authorization", "Bearer " + bearer);
            } else {
                String nonce = UUID.randomUUID().toString().replace("-", "");
                String timestamp = Long.toString(System.currentTimeMillis());
                connection.setRequestProperty("X-MatchCore-Timestamp", timestamp);
                connection.setRequestProperty("X-MatchCore-Nonce", nonce);
                connection.setRequestProperty("X-MatchCore-Signature", signature(secret, path, timestamp, nonce, bytes));
            }
            try (OutputStream output = connection.getOutputStream()) { output.write(bytes); }
            int status = connection.getResponseCode();
            if (status != 200) throw new ApiException(status);
            try (InputStream input = connection.getInputStream(); ByteArrayOutputStream content = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (count + content.size() > 2 * 1024 * 1024) throw new IOException("MatchCore response too large");
                    content.write(buffer, 0, count);
                }
                JsonObject response = new JsonParser().parse(content.toString("UTF-8")).getAsJsonObject();
                if (response.get("code").getAsInt() != 0) throw new IOException("MatchCore rejected request");
                return response.getAsJsonObject("data");
            }
        } catch (RuntimeException error) {
            throw new IOException("Invalid MatchCore response", error);
        } finally {
            connection.disconnect();
        }
    }

    static String signature(byte[] secret, String path, String time, String nonce, byte[] body) throws IOException {
        try {
            String payload = "POST\n" + path + "\n" + time + "\n" + nonce + "\n"
                    + hex(MessageDigest.getInstance("SHA-256").digest(body));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return hex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException error) {
            throw new IOException("HMAC-SHA256 unavailable", error);
        }
    }

    private static String hex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] result = new char[bytes.length * 2];
        for (int index = 0; index < bytes.length; index++) {
            int value = bytes[index] & 255;
            result[2 * index] = digits[value >>> 4];
            result[2 * index + 1] = digits[value & 15];
        }
        return new String(result);
    }
}
