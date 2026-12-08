package com.aermini.placeholder;

import com.aermini.AerJoiner;
import com.aermini.managers.CategoryData;
import com.aermini.managers.JoinLogic;
import com.aermini.managers.ServerData;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.entity.Player;

import java.util.Collection;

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

        Collection<ServerData> servers;

        if (isServerPrefixMode) {
            String prefix = name;
            servers = plugin.getServerManager().getServersByPrefix(prefix);
            if (servers == null || servers.isEmpty()) return "0";

            switch (actualType) {
                case "o": return String.valueOf(servers.stream().mapToInt(room -> Math.max(0, room.getPlayerCount())).sum());
                case "ar": return String.valueOf(servers.size());
                default: return null;
            }
        }

        CategoryData category = plugin.getServerManager().getCategory(name);
        if (category == null) return "0";
        servers = plugin.getServerManager().getServersInCategory(name);
        if (servers == null || servers.isEmpty()) return "0";

        switch (actualType) {
            case "o": return String.valueOf(servers.stream().mapToInt(s -> Math.max(0, s.getPlayerCount())).sum());
            case "r": return String.valueOf(servers.stream().filter(s -> JoinLogic.joinable(s, category, 1)).count());
            case "ar": return String.valueOf(servers.size());
            case "sr": return String.valueOf(servers.stream().filter(s -> !JoinLogic.joinable(s, category, 1)).count());
            case "m": return "redis".equals(category.getMethod())
                    ? String.valueOf(servers.stream().mapToInt(ServerData::getMaxPlayers).sum()) : null;
            default: return null;
        }
    }
}
