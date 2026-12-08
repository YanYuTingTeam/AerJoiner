package com.aermini.managers;

import com.aermini.AerJoiner;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class AerPartyManager {
    private final AerJoiner plugin;
    private final Map<UUID, Check> pending = new HashMap<>();
    public AerPartyManager(AerJoiner plugin) { this.plugin = plugin; }

    public boolean requestMatchCheck(Player player, String group, String arena) {
        if (player == null || !player.isOnline()) return false;
        clear(player);
        plugin.getTeleportLockManager().removeTeleportLock(player);
        JoinLogic.clearPrepare(player, plugin);
        if (!plugin.getConfig().getBoolean("party.enabled", true)) {
            JoinLogic.start(plugin, player, group, arena, new Roster(Collections.singleton(player.getUniqueId()), Collections.emptySet(), null));
            return true;
        }
        Check check = new Check(player, group, arena);
        pending.put(player.getUniqueId(), check);
        check.timeout = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (pending.remove(player.getUniqueId(), check)) {
                if (plugin.getConfig().contains("failed.party.title")) JoinLogic.sendTitle(player, "failed.party");
                else player.sendMessage("§c未能确认队伍，请重试。");
            }
        }, 40L);
        send(player, "action=joinServer,player=" + player.getName() + ",group=" + group + ",request=" + check.id);
        return true;
    }

    public void handleResponse(byte[] message) {
        Map<String, String> fields = new HashMap<>();
        for (String part : new String(message, StandardCharsets.UTF_8).split(",")) {
            String[] pair = part.split("=", 2);
            if (pair.length == 2) fields.put(pair[0], pair[1]);
        }
        if (!"joinServer".equals(fields.get("action")) || !fields.containsKey("player")) return;
        Player player = Bukkit.getPlayerExact(fields.get("player"));
        if (player == null) return;
        Check check = pending.get(player.getUniqueId());
        if (check == null || check.player != player || !check.id.toString().equals(fields.get("request"))) return;
        clear(player);
        if (!"allowed".equals(fields.get("result"))) return;
        Set<UUID> members = new LinkedHashSet<>();
        try {
            for (String id : fields.getOrDefault("members", "").split(";")) members.add(UUID.fromString(id));
        } catch (IllegalArgumentException ex) { JoinLogic.sendTitle(player, "failed.party"); return; }
        if (!members.contains(player.getUniqueId())) { JoinLogic.sendTitle(player, "failed.party"); return; }
        Set<String> noFollow = new HashSet<>(Arrays.asList(fields.getOrDefault("noFollow", "").split(";")));
        JoinLogic.start(plugin, player, check.group, check.arena, new Roster(members, noFollow, check.id));
    }

    void connect(Player player, String server, UUID check, UUID ticket, boolean prepared) {
        send(player, "action=matchConnect,player=" + player.getName() + ",server=" + server + ",request=" + check + ",ticket=" + ticket + ",prepared=" + prepared);
    }

    private void send(Player player, String message) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(); DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(message);
            player.sendPluginMessage(plugin, "aerparty:main", bytes.toByteArray());
        } catch (IOException e) { throw new IllegalStateException(e); }
    }

    public void clear(Player player) {
        Check check = pending.remove(player.getUniqueId());
        if (check != null) check.timeout.cancel();
    }

    public void cleanup() {
        for (Check check : pending.values()) check.timeout.cancel();
        pending.clear();
    }

    static final class Roster {
        final UUID check;
        private final Set<UUID> members;
        private final Set<String> noFollow;

        Roster(Set<UUID> members, Set<String> noFollow, UUID check) {
            this.members = Collections.unmodifiableSet(new LinkedHashSet<>(members));
            this.noFollow = noFollow;
            this.check = check;
        }

        Set<UUID> forTarget(String server, UUID leader) {
            return noFollow.contains(server.toLowerCase(Locale.ROOT)) ? Collections.singleton(leader) : members;
        }
    }

    private static final class Check {
        final UUID id = UUID.randomUUID();
        final Player player;
        final String group, arena;
        BukkitTask timeout;
        Check(Player player, String group, String arena) { this.player = player; this.group = group; this.arena = arena; }
    }
}
