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
import java.util.UUID;

public class JoinLogic {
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

    public static void quickJoin(AerJoiner plugin, Player player, String categoryName) {
        if (plugin.getCooldownManager().isOnCooldown(player)) {
            sendTitle(player, "failed.too_fast");
            return;
        }
        sendTitle(player, "start");
        executeQuickJoin(plugin, player, categoryName, null);
    }

    public static void executeQuickJoin(AerJoiner plugin, Player player, String categoryName, String arenaName) {
        if (!player.isOnline() || Bukkit.getPlayer(player.getUniqueId()) != player) {
            return;
        }
        CategoryData category = plugin.getServerManager().getCategory(categoryName);
        if (category == null) {
            sendTitle(player, "failed.no_group");
            return;
        }

        MatchWindow.Target target = plugin.getServerManager().selectAndReserve(player.getUniqueId(), category, arenaName, null);
        if (target == null) {
            sendTitle(player, "failed.no_room");
            return;
        }

        plugin.getTeleportLockManager().addTeleportLock(player, categoryName);
        startTarget(plugin, player, category, target);
    }

    private static void startTarget(AerJoiner plugin, Player player, CategoryData category, MatchWindow.Target target) {
        TeleportLockManager.TeleportLockState lockState = plugin.getTeleportLockManager().getTeleportState(player);
        lockState.setCurrentServer(target.room.getName());
        if (lockState.getTaskId() != null) Bukkit.getScheduler().cancelTask(lockState.getTaskId());
        if ("redis".equals(category.getMethod())) {
            startRedisTeleportProcess(plugin, player, target, category, lockState);
        } else {
            startTeleportProcess(plugin, player, target, lockState);
        }
    }

    private static void tryNextRoom(AerJoiner plugin, Player player, MatchWindow.Target previous,
                                    TeleportLockManager.TeleportLockState lockState, int maxServers) {
        if (lockState.getServerAttemptCount() < maxServers) {
            ServerManager manager = plugin.getServerManager();
            CategoryData category = manager.getCategory(lockState.getCategoryName());
            MatchWindow.Target next = manager.selectAndReserve(player.getUniqueId(), category, null, previous);
            if (next != null) {
                lockState.incrementServerAttemptCount();
                lockState.resetRetryCount();
                startTarget(plugin, player, category, next);
                return;
            }
        }
        failMatch(plugin, player);
    }

    private static void failMatch(AerJoiner plugin, Player player) {
        // 正常转服也会触发退出并清除匹配锁，此时占位必须保留到下次刷新。
        plugin.getServerManager().releaseReservation(player.getUniqueId());
        plugin.getTeleportLockManager().removeTeleportLock(player);
        sendTitle(player, "failed.no_room");
    }

    // ==================== MOTD 模式转服 ====================

    private static void startTeleportProcess(AerJoiner plugin, Player player, MatchWindow.Target target,
                                             TeleportLockManager.TeleportLockState lockState) {
        int maxRetries = plugin.getConfig().getInt("teleport_max_retries", 3);
        int maxServers = plugin.getConfig().getInt("teleport_max_servers", 3);
        int checkInterval = plugin.getConfig().getInt("teleport_check_interval", 1);
        sendToServer(player, target.bungeeName);
        //sendTitle(player, "success");
        final int[] retryCount = {0};
        int taskId = Bukkit.getScheduler().runTaskTimer(plugin, new Runnable() {
            @Override
            public void run() {
                if (plugin.getTeleportLockManager().getTeleportState(player) != lockState) return;
                if (!player.isOnline()) {
                    plugin.getTeleportLockManager().removeTeleportLock(player);
                    return;
                }
                retryCount[0]++;
                if (retryCount[0] <= maxRetries) {
                    sendToServer(player, target.bungeeName);
                } else {
                    tryNextRoom(plugin, player, target, lockState, maxServers);
                }
            }
        }, checkInterval * 20L, checkInterval * 20L).getTaskId();
        lockState.setTaskId(taskId);
    }

    // ==================== Redis 模式转服 ====================

    /**
     * Redis 模式:
     * 1. 选房时已通过 ip-map 解析目标服务器并占位，重发请求不再重复占位
     * 2. BedwarsRel 确认登记直登目标后再 Connect, 其他频道保留原加入流程
     * 3. 失败时重试，达到上限后尝试下一个房间
     */
    private static void startRedisTeleportProcess(final AerJoiner plugin, final Player player,
                                                  final MatchWindow.Target target, final CategoryData category,
                                                  final TeleportLockManager.TeleportLockState lockState) {
        final int maxServers = plugin.getConfig().getInt("teleport_max_servers", 3);
        final int maxRetries = plugin.getConfig().getInt("teleport_max_retries", 3);
        final int checkInterval = plugin.getConfig().getInt("teleport_check_interval", 1);

        RedisManager redisManager = plugin.getRedisManager();
        if (redisManager == null) {
            failMatch(plugin, player);
            return;
        }

        ServerData targetGame = target.room;
        String redisAddress = targetGame.getServerAddress();
        String bungeeServerName = target.bungeeName;
        final String fPlayerName = player.getUniqueId().toString();
        final String fMode = targetGame.getRedisMode();
        final String fArenaName = targetGame.getArenaName();
        final String fChannel = category.getRedisChannel();
        boolean prepare = "bedwars:match".equals(fChannel);
        if (!prepare) {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () ->
                    redisManager.publishJoinMessage(fPlayerName, fMode, fArenaName, redisAddress, fChannel));
        }

        new Runnable() {
            private int retryCount;

            @Override
            public void run() {
                if (!isCurrentMatch()) return;
                if (!prepare) {
                    sendToServer(player, bungeeServerName);
                    //if (retryCount == 0) sendTitle(player, "success");
                    scheduleRetry();
                    return;
                }

                UUID requestId = UUID.randomUUID();
                player.setMetadata(PREPARE_METADATA, new FixedMetadataValue(plugin, requestId.toString()));
                redisManager.prepareJoin(fPlayerName, fMode, fArenaName, redisAddress, requestId, reply -> {
                    if (!isCurrentMatch()) return;
                    player.removeMetadata(PREPARE_METADATA, plugin);
                    if ("joined".equals(reply)) {
                        plugin.getTeleportLockManager().removeTeleportLock(player);
                        //sendTitle(player, "success");
                        return;
                    }
                    if ("ready".equals(reply)) {
                        sendToServer(player, bungeeServerName);
                        //sendTitle(player, "success");
                    } else if (reply == null) {
                        plugin.getLogger().fine("RedisManager > 匹配回执超时: " + fArenaName + " - " + redisAddress);
                    }
                    scheduleRetry();
                });
            }

            private boolean isCurrentMatch() {
                return player.isOnline() && Bukkit.getPlayer(player.getUniqueId()) == player
                        && plugin.getTeleportLockManager().getTeleportState(player) == lockState;
            }

            private void scheduleRetry() {
                int taskId = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (!isCurrentMatch()) return;
                    if (retryCount++ < maxRetries) {
                        run();
                        return;
                    }

                    tryNextRoom(plugin, player, target, lockState, maxServers);
                }, checkInterval * 20L).getTaskId();
                lockState.setTaskId(taskId);
            }
        }.run();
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
