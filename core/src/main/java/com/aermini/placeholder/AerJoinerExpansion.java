package com.aermini.placeholder;

import com.aermini.AerJoiner;
import com.aermini.managers.CategoryData;
import com.aermini.managers.ServerData;
import com.aermini.managers.ServerManager;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public class AerJoinerExpansion extends PlaceholderExpansion {

    private final AerJoiner plugin;

    public AerJoinerExpansion(AerJoiner plugin) { this.plugin = plugin; }

    @Override
    public String getIdentifier() { return "aerjoiner"; }

    @Override
    public String getAuthor() { return "AerMini"; }

    @Override
    public String getVersion() { return "2.0.0"; }

    @Override
    public String onPlaceholderRequest(Player player, String params) {
        String[] parts = params.split("_");
        if (parts.length != 2) return null;

        String type = parts[0];
        String name = parts[1];

        boolean isServerPrefixMode = false;
        String actualType = type.toLowerCase();

        if (type.length() > 0 && (type.endsWith("s") || type.endsWith("S"))) {
            String typeWithoutS = type.substring(0, type.length() - 1).toLowerCase();
            if (typeWithoutS.equals("o") || typeWithoutS.equals("r") ||
                typeWithoutS.equals("ar") || typeWithoutS.equals("sr") || typeWithoutS.equals("m")) {
                isServerPrefixMode = true;
                actualType = typeWithoutS;
            }
        }

        ServerManager manager = plugin.getServerManager();
        if (isServerPrefixMode) {
            Collection<ServerData> servers = manager.getServersByPrefix(name);
            if (servers == null || servers.isEmpty()) return "0";

            switch (actualType) {
                case "o": return String.valueOf(servers.stream().mapToInt(ServerData::getPlayerCount).sum());
                case "ar": return String.valueOf(servers.size());
                default: return null;
            }
        }

        Set<String> sources = manager.getPlaceholderSources(name);
        long total = 0;
        for (String source : sources) {
            CategoryData category = manager.getCategory(source);
            if (category == null) continue;
            Collection<ServerData> servers = manager.getServersForPlaceholderSource(source);
            if (servers.isEmpty()) continue;

            switch (actualType) {
                case "o": total += servers.stream().mapToLong(ServerData::getPlayerCount).sum(); break;
                case "ar": total += servers.size(); break;
                case "r":
                case "sr":
                    boolean joinable = "r".equals(actualType);
                    total += servers.stream().filter(server -> isJoinable(server, category) == joinable).count();
                    break;
                case "m":
                    // 纯 MOTD 分组保持原有行为，不提供 m 占位符。
                    if (sources.size() == 1 && "motd".equals(category.getMethod())) return null;
                    total += servers.stream().mapToLong(ServerData::getMaxPlayers).sum();
                    break;
                default: return null;
            }
        }
        return String.valueOf(total);
    }

    private boolean isJoinable(ServerData server, CategoryData category) {
        if ("redis".equals(category.getMethod())) {
            return category.getJoinableStates().contains(server.getState());
        }
        for (Map.Entry<String, Set<Pattern>> entry : category.getPrefixJoinablePatterns().entrySet()) {
            if (server.getName().startsWith(entry.getKey())) {
                for (Pattern pattern : entry.getValue()) {
                    if (pattern.matcher(server.getMotd()).find()) return true;
                }
            }
        }
        return false;
    }
}
