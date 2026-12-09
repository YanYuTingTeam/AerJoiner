package com.aermini.managers;

import com.aermini.AerJoiner;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public final class AerPartyManager {
    private final AerJoiner plugin;
    private final Map<Player, Check> pending = new IdentityHashMap<>();
    // Legacy joinServer replies carry the player name but no request ID.
    private final Set<Player> outstanding = Collections.newSetFromMap(new IdentityHashMap<>());

    public AerPartyManager(AerJoiner plugin) {
        this.plugin = plugin;
    }

    public boolean requestMatchCheck(Player player, String group, String arena) {
        if (player == null || !player.isOnline()) return false;
        plugin.getTeleportLockManager().removeTeleportLock(player);
        JoinLogic.clearPrepare(player, plugin);
        if (!plugin.getConfig().getBoolean("party.enabled", true)) {
            clear(player);
            JoinLogic.start(plugin, player, group, arena);
            return true;
        }
        Check previous = pending.get(player);
        if (previous != null) {
            if (previous.group.equals(group) && Objects.equals(previous.arena, arena)) return true;
            previous.timeout.cancel();
        }
        Check check = new Check(group, arena);
        pending.put(player, check);
        check.timeout = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (pending.remove(player, check)) {
                if (plugin.getConfig().contains("failed.party.title")) JoinLogic.sendTitle(player, "failed.party");
                else player.sendMessage("§c未能确认队伍，请重试。");
            }
        }, 40L);
        if (outstanding.contains(player)) {
            // Drain the cancelled/timed-out decision before sending another permission check. The
            // existing getParty response echoes a lookup UUID even for an unknown player, on the same connection.
            check.marker = UUID.randomUUID();
            send(player, "action=getparty,player=" + check.marker);
        } else {
            sendCheck(player, check);
        }
        return true;
    }

    private void sendCheck(Player player, Check check) {
        outstanding.add(player);
        send(player, "action=joinServer,player=" + player.getName() + ",group=" + check.group);
    }

    public void handleResponse(Player player, byte[] message) {
        Check check = pending.get(player);
        if (check == null || !player.isOnline()) return;
        if (check.marker != null) {
            // getParty uses writeUTF, whereas joinServer decisions use plain UTF-8 bytes.
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(message))) {
                if (in.readUTF().equals("action=getpartyresp,player=" + check.marker + ",leader=,members=")) {
                    check.marker = null;
                    sendCheck(player, check);
                }
            } catch (IOException ignored) { }
            return;
        }
        Map<String, String> fields = new HashMap<>();
        for (String part : new String(message, StandardCharsets.UTF_8).split(",")) {
            String[] pair = part.split("=", 2);
            if (pair.length == 2) fields.put(pair[0], pair[1]);
        }
        if (!"joinServer".equals(fields.get("action")) || !player.getName().equals(fields.get("player"))) return;
        String result = fields.get("result");
        if (!"allowed".equals(result) && !"denied".equals(result)) return;
        clear(player);
        if ("allowed".equals(result)) JoinLogic.start(plugin, player, check.group, check.arena);
    }

    private void send(Player player, String message) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(); DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(message);
            player.sendPluginMessage(plugin, "aerparty:main", bytes.toByteArray());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public void clear(Player player) {
        outstanding.remove(player);
        Check check = pending.remove(player);
        if (check != null) check.timeout.cancel();
    }

    public void cleanup() {
        for (Check check : pending.values()) check.timeout.cancel();
        pending.clear();
        outstanding.clear();
    }

    private static final class Check {
        final String group;
        final String arena;
        UUID marker;
        BukkitTask timeout;

        Check(String group, String arena) {
            this.group = group;
            this.arena = arena;
        }
    }
}
