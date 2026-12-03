package com.aermini.handler;

import com.aermini.matchcore.MatchClient;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.metadata.FixedMetadataValue;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MatchHandler extends JavaPlugin implements Listener {
    private static final String ARENA_METADATA = "matchhandler.bedwars.game";
    private final Map<UUID, Arrival> arrivals = new ConcurrentHashMap<>();
    // An old PlayerQuit callback must never touch a replacement connection with the same UUID.
    private final Map<Player, Map<String, Membership>> memberships = new IdentityHashMap<>();
    private ScheduledThreadPoolExecutor workers;
    private MatchClient client;
    private String proxy, server, fixedGame;
    private boolean requireReservation;
    private int fixedStatus;
    private BedwarsAdapter bedwars;
    private final AtomicBoolean publishing = new AtomicBoolean();
    private boolean refreshScheduled;

    @Override public void onEnable() {
        saveDefaultConfig();
        if (!getConfig().getBoolean("enabled")) return;
        String secret = System.getenv("SECURITY_SECRET");
        client = new MatchClient(getConfig().getString("endpoint"), secret == null ? getConfig().getString("secret") : secret);
        proxy = required("proxy");
        server = required("server");
        requireReservation = getConfig().getBoolean("require-reservation", true);
        String adapter = required("adapter");
        if ("bedwars".equals(adapter)) {
            bedwars = new BedwarsAdapter(this);
        } else if ("server".equals(adapter)) {
            fixedGame = required("game");
            String value = getConfig().getString("room-status", "waiting");
            switch (value) {
                case "waiting": fixedStatus = 0; break;
                case "running": fixedStatus = 1; break;
                case "closed": fixedStatus = 2; break;
                case "external": fixedStatus = -1; break;
                default: throw new IllegalArgumentException("Invalid room-status");
            }
        } else {
            throw new IllegalArgumentException("Unknown MatchHandler adapter");
        }
        workers = new ScheduledThreadPoolExecutor(4);
        workers.setRemoveOnCancelPolicy(true);
        workers.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        Bukkit.getPluginManager().registerEvents(this, this);
        if (bedwars != null || fixedStatus >= 0)
            Bukkit.getScheduler().runTaskTimer(this, this::publishRoomStates, 1L, 100L);
        Bukkit.getScheduler().runTaskTimer(this, () ->
                arrivals.entrySet().removeIf(entry -> entry.getValue().expired()), 200L, 200L);
        for (Player connected : Bukkit.getOnlinePlayers()) restore(connected);
    }

    private String required(String key) {
        String value = getConfig().getString(key);
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("MatchHandler requires " + key);
        return value;
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void prelogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) return;
        MatchClient.Identity who = new MatchClient.Identity(event.getUniqueId(), event.getName());
        try {
            List<MatchClient.Session> pending = client.pending(who, proxy, server, fixedGame);
            if (pending.isEmpty()) {
                if (requireReservation) event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                        "§c请先从大厅匹配房间。");
                return;
            }
            if (pending.size() != 1) {
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, "§c匹配目标不唯一，请重新匹配。");
                return;
            }
            Arrival arrival = new Arrival(pending.get(0));
            Arrival previous = arrivals.compute(event.getUniqueId(), (id, old) ->
                    old == null || old.expired() ? arrival : old);
            if (previous != arrival) {
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, "§c该玩家正在进入房间。");
            }
        } catch (IOException failure) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, "§c无法验证匹配状态，请稍后重试。");
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void login(PlayerLoginEvent event) {
        Player player = event.getPlayer();
        Arrival arrival = arrivals.remove(player.getUniqueId());
        if (arrival == null || arrival.expired() || !player.getName().equals(arrival.session.player.name)) return;
        if (event.getResult() != PlayerLoginEvent.Result.ALLOWED) {
            release(arrival.session.player, 0);
            return;
        }
        attach(player, arrival.session);
        if (bedwars != null) player.setMetadata(ARENA_METADATA, new FixedMetadataValue(this, arrival.session.room.game));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void loginFinished(PlayerLoginEvent event) {
        if (event.getResult() != PlayerLoginEvent.Result.ALLOWED) disconnect(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void arrived(PlayerJoinEvent event) {
        if (bedwars == null) entered(event.getPlayer(), fixedGame);
        else {
            Player player = event.getPlayer();
            player.removeMetadata(ARENA_METADATA, this);
            Map<String, Membership> owned = memberships.get(player);
            if (owned != null) for (Membership member : new ArrayList<>(owned.values())) {
                if (!bedwars.contains(player, member.session.room.game)) {
                    remove(player, member);
                    if (player.isOnline()) player.kickPlayer("§c未进入预订的房间，请重新匹配。");
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) { disconnect(event.getPlayer()); }

    /** Main-thread entry from AerJoiner for a match targeting this same backend. */
    public boolean acceptLocal(Player player, String targetProxy, String targetServer, String game, String sessionId) {
        if (workers == null || !proxy.equals(targetProxy) || !server.equals(targetServer)) return false;
        if (fixedGame != null && !fixedGame.equals(game)) throw new IllegalArgumentException("Incorrect local target");
        MatchClient.Session session = new MatchClient.Session();
        session.player = new MatchClient.Identity(player.getUniqueId(), player.getName(), sessionId);
        session.room = new MatchClient.Room();
        session.room.game = game;
        Membership member = attach(player, session);
        if (bedwars != null && !bedwars.enter(player, game)) {
            remove(player, member);
            throw new IllegalStateException("BedwarsRel refused this room");
        }
        entered(player, game);
        return true;
    }

    private Membership attach(Player player, MatchClient.Session session) {
        return memberships.computeIfAbsent(player, ignored -> new HashMap<>())
                .computeIfAbsent(session.player.sessionid, ignored -> new Membership(session));
    }

    void entered(Player player, String game) {
        Map<String, Membership> owned = memberships.get(player);
        if (owned == null) return;
        for (Membership member : owned.values()) {
            if (!member.confirming && member.session.room.game.equals(game)) {
                member.confirming = true;
                workers.execute(() -> confirm(player, member, 0));
            }
        }
    }

    void left(Player player, String game) {
        Map<String, Membership> owned = memberships.get(player);
        if (owned == null) return;
        for (Membership member : new ArrayList<>(owned.values())) {
            if (member.session.room.game.equals(game)) remove(player, member);
        }
    }

    private void disconnect(Player player) {
        Map<String, Membership> owned = memberships.remove(player);
        if (owned != null) for (Membership member : owned.values()) {
            member.closed = true;
            release(member.session.player, 0);
        }
        player.removeMetadata(ARENA_METADATA, this);
    }

    private void remove(Player player, Membership member) {
        Map<String, Membership> owned = memberships.get(player);
        if (owned == null || !owned.remove(member.session.player.sessionid, member)) return;
        if (owned.isEmpty()) memberships.remove(player);
        member.closed = true;
        release(member.session.player, 0);
    }

    private void confirm(Player player, Membership member, int attempt) {
        if (member.closed) return;
        try {
            client.confirm(member.session.player);
        } catch (IOException error) {
            if (member.closed || workers.isShutdown()) return;
            if (retryable(error) && attempt < 4) {
                workers.schedule(() -> confirm(player, member, attempt + 1), 1L << attempt, TimeUnit.SECONDS);
                return;
            }
            if (isEnabled()) Bukkit.getScheduler().runTask(this, () -> {
                if (member.closed || Bukkit.getPlayer(player.getUniqueId()) != player) return;
                remove(player, member);
                player.kickPlayer("§c匹配会话未能确认，请重新匹配。");
            });
        }
    }

    private void release(MatchClient.Identity identity, int attempt) {
        if (workers.isShutdown()) return;
        workers.schedule(() -> {
            try {
                client.leave(identity);
            } catch (IOException error) {
                if (!workers.isShutdown() && retryable(error)) release(identity, Math.min(attempt + 1, 6));
            }
        }, attempt == 0 ? 0 : 1L << (attempt - 1), TimeUnit.SECONDS);
    }

    private static boolean retryable(IOException error) {
        if (!(error instanceof MatchClient.ApiException)) return true;
        return ((MatchClient.ApiException) error).status >= 500;
    }

    private void restore(Player player) {
        MatchClient.Identity identity = new MatchClient.Identity(player.getUniqueId(), player.getName());
        workers.execute(() -> {
            try {
                List<MatchClient.Session> confirmed = client.active(identity, proxy, server, fixedGame);
                if (isEnabled()) Bukkit.getScheduler().runTask(this, () -> {
                    boolean present = player == Bukkit.getPlayer(player.getUniqueId());
                    for (MatchClient.Session session : confirmed) {
                        if (!present) continue; // Monitor reconciles offline connections.
                        if (bedwars != null && !bedwars.contains(player, session.room.game)) {
                            release(session.player, 0);
                        } else {
                            attach(player, session).confirming = true;
                        }
                    }
                });
            } catch (IOException failure) {
                getLogger().warning("Could not restore MatchCore memberships: " + failure.getMessage());
            }
        });
    }

    private void publishRoomStates() {
        if (publishing.get()) return;
        Map<String, Integer> states = bedwars == null
                ? java.util.Collections.singletonMap(fixedGame, fixedStatus) : bedwars.statuses();
        publishing.set(true);
        workers.execute(() -> {
            try {
                List<MatchClient.Room> rooms = client.rooms(proxy, server);
                if (fixedGame != null) rooms.removeIf(room -> !fixedGame.equals(room.game));
                for (MatchClient.Room room : rooms) room.status = states.getOrDefault(room.game, 3);
                client.report(rooms);
            } catch (IOException failure) {
                getLogger().fine("MatchCore room status update failed: " + failure.getMessage());
            } finally {
                publishing.set(false);
            }
        });
    }

    void roomStateChanged() {
        if (refreshScheduled) return;
        refreshScheduled = true;
        // BedwarsRel may set the new state after its event returns.
        Bukkit.getScheduler().runTask(this, () -> {
            refreshScheduled = false;
            publishRoomStates();
        });
    }

    @Override public void onDisable() {
        if (workers == null) return;
        for (Player player : memberships.keySet()) player.removeMetadata(ARENA_METADATA, this);
        // Confirmed online memberships survive plugin reload. Restore them against the real room on enable.
        workers.shutdown();
        arrivals.clear();
        memberships.clear();
    }

    private static final class Arrival {
        final MatchClient.Session session;
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        Arrival(MatchClient.Session session) { this.session = session; }
        boolean expired() { return System.nanoTime() - deadline >= 0; }
    }

    private static final class Membership {
        final MatchClient.Session session;
        boolean confirming;
        volatile boolean closed;
        Membership(MatchClient.Session session) { this.session = session; }
    }
}
