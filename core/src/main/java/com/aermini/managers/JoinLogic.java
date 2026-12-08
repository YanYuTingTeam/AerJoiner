package com.aermini.managers;

import com.aermini.AerJoiner;
import com.connorlinfoot.titleapi.TitleAPI;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.metadata.FixedMetadataValue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;

public class JoinLogic {
    private static final LocalReservations localSeats = new LocalReservations();
    private static final String PREPARE_METADATA = "aerjoiner.match.prepare";

    public static void sendToServer(Player player, String serverName) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(b);
        try {
            out.writeUTF("Connect");
            out.writeUTF(serverName);
        } catch (IOException e) {
            e.printStackTrace();
        }
        player.sendPluginMessage(AerJoiner.getPlugin(AerJoiner.class), "BungeeCord", b.toByteArray());
    }

    static boolean matchesMotd(CategoryData group, String name, String motd) {
        return group.getPrefixJoinablePatterns().entrySet().stream().anyMatch(entry ->
                name.startsWith(entry.getKey()) && entry.getValue().stream().anyMatch(p -> p.matcher(motd).find()));
    }

    public static boolean joinable(ServerData room, CategoryData group, int needed) {
        if ("redis".equals(group.getMethod())) {
            return room.getPlayerCount() >= 0 && (long) room.getPlayerCount() + needed <= room.getMaxPlayers()
                    && group.getJoinableStates().contains(room.getState())
                    && (!"bedwars:match".equals(group.getRedisChannel()) || "WAITING".equals(room.getState()));
        }
        ProbeSample sample = room.getProbe();
        return sample.online >= 0 && (long) sample.online + needed <= sample.maximum
                && matchesMotd(group, room.getName(), sample.motd);
    }

    public static void quickJoin(AerJoiner plugin, Player player, String categoryName) {
        if (plugin.getCooldownManager().isOnCooldown(player)) { sendTitle(player, "failed.too_fast"); return; }
        sendTitle(player, "start");
        plugin.requestPartyCheck(player, categoryName, null);
    }

    public static void executeQuickJoin(AerJoiner plugin, Player player, String categoryName, String arenaName) {
        plugin.requestPartyCheck(player, categoryName, arenaName);
    }

    static void start(AerJoiner plugin, Player player, String categoryName, String arenaName, AerPartyManager.Roster roster) {
        if (!player.isOnline() || Bukkit.getPlayer(player.getUniqueId()) != player) return;
        CategoryData group = plugin.getServerManager().getCategory(categoryName);
        if (group == null) { sendTitle(player, "failed.no_group"); return; }
        List<ServerData> rooms = new ArrayList<>(plugin.getServerManager().getServersInCategory(categoryName));
        Collections.shuffle(rooms);
        rooms.sort(Comparator.comparing((ServerData room) -> arenaName != null &&
                        !arenaName.equals(room.getArenaName()) && !arenaName.equals(room.getName()))
                .thenComparing(Comparator.comparingInt(ServerData::getPlayerCount).reversed()));
        plugin.getTeleportLockManager().addTeleportLock(player, categoryName);
        new Match(plugin, player, group, rooms.iterator(), roster).next();
    }

    private static final class Match {
        final AerJoiner plugin;
        final Player player;
        final CategoryData group;
        final Iterator<ServerData> rooms;
        final AerPartyManager.Roster roster;
        final TeleportLockManager.TeleportLockState lock;
        final RedisManager redis;
        final int maxTries, maxServers, retrySeconds;
        final long ttl;
        final boolean direct;
        int attempted;

        Match(AerJoiner plugin, Player player, CategoryData group, Iterator<ServerData> rooms, AerPartyManager.Roster roster) {
            this.plugin = plugin;
            this.player = player;
            this.group = group;
            this.rooms = rooms;
            this.roster = roster;
            this.lock = plugin.getTeleportLockManager().getTeleportState(player);
            this.redis = plugin.getRedisManager();
            this.direct = "redis".equals(group.getMethod()) && "bedwars:match".equals(group.getRedisChannel());
            maxTries = Math.max(0, plugin.getConfig().getInt("teleport_max_retries", 3));
            maxServers = Math.max(1, plugin.getConfig().getInt("teleport_max_servers", 3));
            retrySeconds = Math.max(1, plugin.getConfig().getInt("teleport_check_interval", 1));
            ttl = Math.max(30000L, plugin.getConfig().getLong("coordination.seat-ttl-ms", 30000));
        }

        boolean current() {
            if (!plugin.isEnabled() || !player.isOnline() || Bukkit.getPlayer(player.getUniqueId()) != player
                    || plugin.getTeleportLockManager().getTeleportState(player) != lock) return false;
            if (plugin.getServerManager().getCategory(group.getName()) == group) return true;
            clearPrepare(player, plugin);
            finish(false);
            return false;
        }

        void next() {
            if (!current()) return;
            if (redis == null && (plugin.getConfig().getBoolean("redis.enabled", false) || !"motd".equals(group.getMethod()))) {
                finish(false);
                return;
            }
            while (rooms.hasNext() && attempted < maxServers) {
                ServerData room = rooms.next();
                String target = "redis".equals(group.getMethod())
                        ? plugin.getServerManager().resolveBungeeServerName(room.getServerAddress()) : room.getName();
                if (target == null) continue;
                Set<UUID> members = roster.forTarget(target, player.getUniqueId());
                if (!joinable(room, group, members.size())) continue;
                new Attempt(room, target, members).reserve();
                return;
            }
            finish(false);
        }

        void finish(boolean success) {
            plugin.getTeleportLockManager().removeTeleportLock(player);
            sendTitle(player, success ? "success" : "failed.no_room");
        }

        final class Attempt {
            final ServerData room;
            final String target;
            final Set<UUID> members;
            final UUID ticket = UUID.randomUUID();
            int tries;
            boolean sentConnect;
            boolean first = true;
            long deadline;
            Attempt(ServerData room, String target, Set<UUID> members) {
                this.room = room;
                this.target = target;
                this.members = members;
            }

            void reserve() {
                long started = System.nanoTime();
                if (redis == null) {
                    boolean granted = localSeats.reserve(room.getProbeId(), room.getProbe(), ticket, members, ttl);
                    afterReserve(granted, started);
                    return;
                }
                Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                    boolean granted;
                    try { granted = redis.coordination().reserve(group, room, ticket, members, ttl); }
                    catch (RuntimeException e) {
                        plugin.getLogger().fine("房间预留失败: " + e.getMessage());
                        if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> { if (current()) finish(false); });
                        return;
                    }
                    if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> afterReserve(granted, started));
                });
            }

            void afterReserve(boolean granted, long start) {
                if (!current()) { if (granted && !sentConnect) release(); return; }
                if (!granted) { schedule(Match.this::next, 1); return; }
                deadline = start + TimeUnit.MILLISECONDS.toNanos(ttl);
                if (System.nanoTime() - deadline >= 0) { next(); return; }
                if (first) {
                    attempted++;
                    lock.setCurrentServer(target);
                }
                if (direct) {
                    UUID request = UUID.randomUUID();
                    player.setMetadata(PREPARE_METADATA, new FixedMetadataValue(plugin, request.toString()));
                    redis.prepareJoin(player.getUniqueId().toString(), room.getRedisMode(), room.getArenaName(),
                            room.getServerAddress(), request, ticket, members, reply -> {
                                if (!current()) return;
                                player.removeMetadata(PREPARE_METADATA, plugin);
                                if ("full".equals(reply) || "unavailable".equals(reply)) {
                                    if (!sentConnect) {
                                        release();
                                        if ("full".equals(reply)) attempted--;
                                    }
                                    next();
                                } else if ("seated".equals(reply)) {
                                    if (roster.check != null) plugin.getAerPartyManager().connect(player, target, roster.check, ticket, true);
                                    finish(true);
                                } else {
                                    if ("reserved".equals(reply) && System.nanoTime() - deadline < 0) connect();
                                    retry();
                                }
                            });
                } else if (first && "redis".equals(group.getMethod())) {
                    Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                        boolean published = redis.publishJoinMessage(player.getUniqueId().toString(), room.getRedisMode(),
                                room.getArenaName(), room.getServerAddress(), group.getRedisChannel());
                        if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> {
                            if (!current()) return;
                            if (!published || System.nanoTime() - deadline >= 0) { release(); next(); return; }
                            connect(); retry();
                        });
                    });
                } else { connect(); retry(); }
                first = false;
            }

            void connect() {
                if (roster.check == null) sendToServer(player, target);
                else plugin.getAerPartyManager().connect(player, target, roster.check, ticket, direct);
                if (!sentConnect) sendTitle(player, "success");
                sentConnect = true;
            }

            void retry() {
                schedule(() -> { if (tries++ < maxTries) reserve(); else next(); }, retrySeconds * 20L);
            }

            void release() {
                if (redis == null) { localSeats.release(room.getProbeId(), ticket); return; }
                Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                    try { redis.coordination().release(group, room, ticket, members); }
                    catch (RuntimeException e) { plugin.getLogger().fine("预留将按 TTL 释放: " + e.getMessage()); }
                });
            }
        }

        void schedule(Runnable action, long ticks) {
            lock.setTaskId(Bukkit.getScheduler().runTaskLater(plugin, () -> { if (current()) action.run(); }, ticks).getTaskId());
        }
    }

    public static void clearPrepare(Player player, AerJoiner plugin) {
        player.removeMetadata(PREPARE_METADATA, plugin);
    }

    public static void sendTitle(Player player, String configPath) {
        AerJoiner plugin = AerJoiner.getInstance();
        String titleString = plugin.getConfig().getString(configPath + ".title", "");
        String[] parts = titleString.split("\\|");
        if (parts.length < 5) return;
        String title = ChatColor.translateAlternateColorCodes('&', parts[0]);
        String subtitle = ChatColor.translateAlternateColorCodes('&', parts[1]);
        int fadeIn = Integer.parseInt(parts[2]);
        int stay = Integer.parseInt(parts[3]);
        int fadeOut = Integer.parseInt(parts[4]);
        TitleAPI.sendTitle(player, fadeIn, stay, fadeOut, title, subtitle);
    }
}
