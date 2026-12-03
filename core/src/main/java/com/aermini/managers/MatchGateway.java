package com.aermini.managers;

import com.aermini.AerJoiner;
import com.aermini.matchcore.MatchClient;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class MatchGateway {
    private final AerJoiner plugin;
    private final MatchClient client;
    private final String proxy;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128));
    private volatile Map<String, CategoryData> groups = Collections.emptyMap();

    public MatchGateway(AerJoiner plugin) {
        this.plugin = plugin;
        proxy = plugin.getConfig().getString("matchcore.proxy", "0");
        String secret = System.getenv("SECURITY_SECRET");
        client = new MatchClient(plugin.getConfig().getString("matchcore.endpoint", "http://127.0.0.1:8080"),
                secret == null ? plugin.getConfig().getString("matchcore.secret") : secret);
    }

    public Map<String, CategoryData> categories() { return groups; }

    public void refresh() {
        try {
            Map<String, CategoryData> snapshot = new HashMap<>();
            for (MatchClient.Room room : client.rooms(proxy, null)) {
                CategoryData category = snapshot.computeIfAbsent(room.group, group -> new CategoryData(
                        group, group, "matchcore", null, Collections.singleton("OPEN"), null, null, null, null,
                        new HashSet<>(), Collections.emptySet(), Collections.emptySet(), Collections.emptyMap()));
                ServerData server = new ServerData(room.server, room.game, "");
                server.setArenaName(room.game);
                server.setPlayerCount(room.online);
                server.setMaxPlayers(room.maxplayer);
                server.setState((room.status == 0 || room.status == 1 && room.allowAfterJoin)
                        && room.online + room.reserved < room.maxplayer ? "OPEN" : "CLOSED");
                category.getServerNames().add(room.game);
                category.getCategoryServers().put(room.game, server);
            }
            groups = snapshot;
        } catch (IOException error) {
            groups = Collections.emptyMap();
            plugin.getLogger().fine("MatchCore room list unavailable: " + error.getMessage());
        }
    }

    public void join(Player player, String group, String game) {
        TeleportLockManager locks = plugin.getTeleportLockManager();
        if (locks.isTeleporting(player)) {
            JoinLogic.sendTitle(player, "failed.too_fast");
            return;
        }
        locks.addTeleportLock(player, group);
        TeleportLockManager.TeleportLockState attempt = locks.getTeleportState(player);
        MatchClient.Identity identity = new MatchClient.Identity(player.getUniqueId(), player.getName());
        UUID request = UUID.randomUUID();
        try {
            workers.execute(() -> {
                try {
                    MatchClient.Session session = reserve(identity, group, game, request);
                    if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> {
                        if (Bukkit.getPlayer(player.getUniqueId()) != player || locks.getTeleportState(player) != attempt) {
                            release(session.player);
                            return;
                        }
                        try {
                            boolean local = routeLocally(player, session);
                            if (!local) JoinLogic.sendToServer(player, session.room.server);
                            JoinLogic.sendTitle(player, "success");
                            if (local) {
                                locks.removeTeleportLock(player);
                                return;
                            }
                            attempt.setTaskId(Bukkit.getScheduler().runTaskLater(plugin, () -> {
                                if (locks.getTeleportState(player) == attempt) locks.removeTeleportLock(player);
                            }, 600L).getTaskId());
                        } catch (RuntimeException | ReflectiveOperationException failure) {
                            release(session.player);
                            locks.removeTeleportLock(player);
                            JoinLogic.sendTitle(player, "failed.no_room");
                            plugin.getLogger().warning("MatchCore routing failed: " + failure.getClass().getSimpleName());
                        }
                    });
                } catch (IOException error) {
                    if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> {
                        if (locks.getTeleportState(player) == attempt) {
                            locks.removeTeleportLock(player);
                            JoinLogic.sendTitle(player, "failed.no_room");
                        }
                    });
                }
            });
        } catch (RejectedExecutionException busy) {
            locks.removeTeleportLock(player);
            JoinLogic.sendTitle(player, "failed.too_fast");
        }
    }

    private MatchClient.Session reserve(MatchClient.Identity player, String group, String game, UUID request)
            throws IOException {
        try {
            return client.join(player, proxy, group, game, request);
        } catch (MatchClient.ApiException error) {
            throw error;
        } catch (IOException lostReply) {
            // MatchCore may already have reserved a seat. A transport retry must use the same request ID.
            return client.join(player, proxy, group, game, request);
        }
    }

    private boolean routeLocally(Player player, MatchClient.Session session) throws ReflectiveOperationException {
        Plugin handler = Bukkit.getPluginManager().getPlugin("MatchHandler");
        if (handler == null || !handler.isEnabled()) return false;
        try {
            return Boolean.TRUE.equals(handler.getClass().getMethod("acceptLocal", Player.class, String.class,
                    String.class, String.class, String.class).invoke(handler, player, session.room.proxy,
                    session.room.server, session.room.game, session.player.sessionid));
        } catch (InvocationTargetException error) {
            throw new ReflectiveOperationException("Local MatchHandler failed", error.getCause());
        }
    }

    private void release(MatchClient.Identity player) {
        try {
            workers.execute(() -> {
                try { client.leave(player); }
                catch (IOException ignored) { /* Unconfirmed reservations expire server-side. */ }
            });
        } catch (RejectedExecutionException ignored) { /* Bounded by the same reservation TTL. */ }
    }

    public void close() { workers.shutdownNow(); }
}
