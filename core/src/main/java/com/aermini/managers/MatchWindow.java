package com.aermini.managers;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.regex.Pattern;

/** 一个刷新周期内的本地占位。由 ServerManager 在同一把锁下选房、占位和切换周期。 */
final class MatchWindow {
    private final Map<UUID, String> playerRooms = new HashMap<>();
    private final Map<String, Integer> pending = new HashMap<>();
    private final Function<String, String> resolveAddress;

    MatchWindow(Function<String, String> resolveAddress) {
        this.resolveAddress = resolveAddress;
    }

    static final class Target {
        final ServerData room;
        final String bungeeName;
        final String key;

        Target(ServerData room, String bungeeName, String key) {
            this.room = room;
            this.bungeeName = bungeeName;
            this.key = key;
        }
    }

    Target selectAndReserve(UUID player, CategoryData category, Collection<ServerData> rooms,
                            String preferredArena, Target excluded) {
        boolean redis = "redis".equals(category.getMethod());
        String previous = playerRooms.get(player);
        Target best = null;
        boolean preferredFound = false;
        int bestCount = -1;
        int ties = 0;
        for (ServerData room : rooms) {
            if (!isJoinable(room, category, redis)) continue;
            String key = room.getRoomKey();
            if (excluded != null && excluded.key.equals(key)) continue;

            // 重复匹配时扣除自己的旧占位。没有上报有效容量的房间沿用原有准入规则。
            int count = room.getPlayerCount() + pending.getOrDefault(key, 0) - (key.equals(previous) ? 1 : 0);
            if (room.getMaxPlayers() > 0 && count >= room.getMaxPlayers()) continue;

            boolean preferred = preferredArena != null && preferredArena.equals(room.getArenaName());
            if (preferredFound && !preferred) continue;
            if (preferred == preferredFound && count < bestCount) continue;
            String bungeeName = redis ? resolveAddress.apply(room.getServerAddress()) : room.getName();
            if (bungeeName == null) continue;

            // 优先指定地图，其次选预计人数最多的房间，同人数时等概率选择。
            if (preferred != preferredFound || count > bestCount) {
                preferredFound = preferred;
                bestCount = count;
                ties = 0;
            }
            ties++;
            if (ties == 1 || ThreadLocalRandom.current().nextInt(ties) == 0) {
                best = new Target(room, bungeeName, key);
            }
        }

        if (best != null && !best.key.equals(previous)) {
            release(player);
            playerRooms.put(player, best.key);
            pending.merge(best.key, 1, Integer::sum);
        }
        return best;
    }

    void release(UUID player) {
        String key = playerRooms.remove(player);
        if (key != null) pending.computeIfPresent(key, (k, count) -> count == 1 ? null : count - 1);
    }

    private boolean isJoinable(ServerData room, CategoryData category, boolean redis) {
        if (room.getPlayerCount() < 0) return false;
        if (redis) return category.getJoinableStates().contains(room.getState());
        for (Map.Entry<String, Set<Pattern>> entry : category.getPrefixJoinablePatterns().entrySet()) {
            if (!room.getName().startsWith(entry.getKey())) continue;
            for (Pattern pattern : entry.getValue()) {
                if (pattern.matcher(room.getMotd()).find()) return true;
            }
        }
        return false;
    }
}
