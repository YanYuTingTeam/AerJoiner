package com.aermini.managers;

import com.aermini.util.SLPing;
import org.bukkit.configuration.file.FileConfiguration;
import redis.clients.jedis.RedisClient;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Blocking operations. Call only from AerJoiner workers. */
final class Coordination {
    private static final String CLAIM = script("claim-probe"), PUBLISH = script("publish-probe");
    private static final String RESERVE = script("reserve"), RELEASE = script("release");
    private final RedisClient redis;
    private final String prefix;
    private final RedisClient gameStore;

    Coordination(RedisClient redis, RedisClient gameStore, String cluster) {
        this.redis = redis;
        this.prefix = component(cluster) + ":";
        this.gameStore = gameStore;
    }

    private static String script(String name) {
        try (InputStream input = Coordination.class.getResourceAsStream("/coordination/" + name + ".lua")) {
            if (input == null) throw new IllegalStateException("Missing Redis script: " + name);
            try (Scanner scanner = new Scanner(input, "UTF-8")) { return scanner.useDelimiter("\\A").next(); }
        } catch (java.io.IOException e) { throw new IllegalStateException(name, e); }
    }

    private static String component(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    static String endpoint(ServerData server) {
        String address = server.getIp().trim().toLowerCase(Locale.ROOT);
        if (address.indexOf(':') < 0 || address.endsWith("]")) address += ":25565";
        if (address.startsWith("localhost:") || address.startsWith("0.0.0.0:")) {
            return "127.0.0.1" + address.substring(address.lastIndexOf(':'));
        }
        return address;
    }

    static ProbeSample probe(ServerData server, int timeout) {
        return probe(server, timeout, 0L);
    }

    private static ProbeSample probe(ServerData server, int timeout, long latestStartNanos) {
        String address = endpoint(server);
        int colon = address.lastIndexOf(':');
        try {
            int port = Integer.parseInt(address.substring(colon + 1));
            return ProbeSample.of(SLPing.ping(address.substring(0, colon), port, timeout, latestStartNanos));
        } catch (NumberFormatException invalidAddress) {
            return ProbeSample.OFFLINE;
        }
    }

    private String sampleKey(ServerData server) { return "aerjoiner:slp:" + prefix + component(server.getProbeId()); }

    String roomKey(CategoryData group, ServerData server) {
        return "redis".equals(group.getMethod()) ? "aerjoiner:seats:" + prefix + "game:" + component(gameKey(group, server))
                : "aerjoiner:seats:" + prefix + "slp:" + component(server.getProbeId());
    }

    private static String gameKey(CategoryData group, ServerData room) {
        return group.getRedisKeyPrefix() + room.getRedisMode() + ":" + room.getServerAddress() + ":" + room.getArenaName();
    }

    void refreshProbes(Collection<ServerData> servers, FileConfiguration config) {
        if (servers.isEmpty()) return;
        Map<String, List<ServerData>> targets = new LinkedHashMap<>();
        for (ServerData server : servers) targets.computeIfAbsent(sampleKey(server), k -> new ArrayList<>()).add(server);
        List<String> keys = new ArrayList<>(targets.keySet());
        Collections.shuffle(keys);
        List<String> batch = new ArrayList<>();
        for (String key : keys) { batch.add(key); batch.add(key + ":fresh"); }
        List<String> values = redis.mget(batch.toArray(new String[0]));
        int timeout = Math.max(1, config.getInt("timeout", 500));
        long period = Math.max(100L, config.getLong("update_delay", 60) * 50L);
        long failureInterval = Math.max(period, config.getLong("coordination.probe-failure-ms", 1500));
        // If the process dies after opening the socket, the lease must still cover the whole window.
        long protectedTime = Math.max(period, timeout);
        long lease = Math.max(config.getLong("coordination.probe-lease-ms", 3000), protectedTime + 1000L);
        long startBudgetNanos = TimeUnit.MILLISECONDS.toNanos(lease - protectedTime);
        for (int i = 0; i < keys.size(); i++) {
            String key = keys.get(i);
            List<ServerData> aliases = targets.get(key);
            String value = values.get(2 * i);
            if (values.get(2 * i + 1) == null) {
                String token = UUID.randomUUID().toString();
                List<String> probeKeys = Arrays.asList(key, key + ":lock", key + ":fresh");
                long latestStart = System.nanoTime() + startBudgetNanos;
                value = (String) redis.eval(CLAIM, probeKeys, Arrays.asList(token, String.valueOf(lease), String.valueOf(period)));
                if ("owner".equals(value)) {
                    if (System.nanoTime() - latestStart >= 0) continue;
                    ProbeSample sample = probe(aliases.get(0), timeout, latestStart);
                    value = sample.encode();
                    long ttl = sample.online < 0 ? failureInterval : period;
                    long maxAge = sample.online < 0 ? ttl : ttl + Math.max(1000L, period);
                    if (!Long.valueOf(1).equals(redis.eval(PUBLISH, probeKeys, Arrays.asList(token, value,
                            String.valueOf(ttl), String.valueOf(maxAge))))) value = null;
                } else if ("busy".equals(value)) {
                    value = null;
                }
            }
            ProbeSample snapshot = value == null ? ProbeSample.OFFLINE : ProbeSample.decode(value);
            for (ServerData server : aliases) server.setProbe(snapshot);
        }
    }

    boolean reserve(CategoryData group, ServerData room, UUID ticket, Set<UUID> members, long ttl) {
        String key = roomKey(group, room);
        String source, guard, readKey;
        int online, max;
        if ("motd".equals(group.getMethod())) {
            ProbeSample sample = room.getProbe();
            if (!JoinLogic.matchesMotd(group, room.getName(), sample.motd)) return false;
            source = "slp";
            guard = sample.encode();
            readKey = sampleKey(room);
            online = sample.online;
            max = sample.maximum;
        } else {
            guard = "bedwars:match".equals(group.getRedisChannel()) ? "|WAITING|" : "|" + String.join("|", group.getJoinableStates()) + "|";
            readKey = gameKey(group, room);
            online = room.getPlayerCount();
            max = room.getMaxPlayers();
            source = "game";
            if (redis != gameStore) {
                // With separate databases, re-read the authoritative input before reserving on the coordination Redis.
                List<String> status = gameStore.hmget(readKey, "state", "playerCount", "maxPlayers");
                if (status.contains(null) || !guard.contains("|" + status.get(0) + "|")) return false;
                online = Integer.parseInt(status.get(1));
                max = Integer.parseInt(status.get(2));
                source = "snapshot";
                readKey = key;
            }
        }
        List<String> args = new ArrayList<>(Arrays.asList(ticket.toString(), String.valueOf(ttl), source, guard,
                String.valueOf(online), String.valueOf(max)));
        for (UUID member : members) args.add(member.toString());
        return Long.valueOf(1).equals(redis.eval(RESERVE, Arrays.asList(key, key + ":owners", readKey), args));
    }

    void release(CategoryData group, ServerData room, UUID ticket, Set<UUID> members) {
        String key = roomKey(group, room);
        List<String> args = new ArrayList<>();
        args.add(ticket.toString());
        for (UUID member : members) args.add(member.toString());
        redis.eval(RELEASE, Arrays.asList(key, key + ":owners"), args);
    }
}
