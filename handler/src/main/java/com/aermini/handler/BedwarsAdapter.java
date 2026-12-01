package com.aermini.handler;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventException;
import org.bukkit.event.EventPriority;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/** Optional BedwarsRel adapter. Cache the supported plugin API once, outside gameplay callbacks. */
final class BedwarsAdapter {
    private final Plugin bedwars;
    private final Method manager, getGame, getGameOfPlayer, transfer, gameName;
    private final Method games, state, stopping, over;

    BedwarsAdapter(MatchHandler handler) {
        bedwars = Bukkit.getPluginManager().getPlugin("BedwarsRel");
        if (bedwars == null || !bedwars.isEnabled())
            throw new IllegalStateException("The bedwars adapter requires BedwarsRel");
        try {
            ClassLoader loader = bedwars.getClass().getClassLoader();
            Class<?> game = loader.loadClass("io.github.bedwarsrel.game.Game");
            Class<?> match = loader.loadClass("io.github.bedwarsrel.utils.match.MatchUtils");
            manager = bedwars.getClass().getMethod("getGameManager");
            getGame = manager.getReturnType().getMethod("getGame", String.class);
            getGameOfPlayer = manager.getReturnType().getMethod("getGameOfPlayer", Player.class);
            gameName = game.getMethod("getName");
            games = manager.getReturnType().getMethod("getGames");
            state = game.getMethod("getState");
            stopping = game.getMethod("isStopping");
            over = game.getMethod("isOverSet");
            transfer = match.getMethod("transferPlayer", Player.class, game);
            observe(handler, "BedwarsPlayerJoinedEvent", true);
            observe(handler, "BedwarsPlayerLeaveEvent", false);
            for (String name : new String[]{"BedwarsGameStartedEvent", "BedwarsGameOverEvent", "BedwarsGameEndEvent"}) {
                Class<? extends Event> type = loader.loadClass("io.github.bedwarsrel.events." + name).asSubclass(Event.class);
                Bukkit.getPluginManager().registerEvent(type, handler, EventPriority.MONITOR,
                        (listener, event) -> handler.roomStateChanged(), handler, true);
            }
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Unsupported BedwarsRel API", failure);
        }
    }

    private void observe(MatchHandler handler, String name, boolean joined) throws ReflectiveOperationException {
        Class<? extends Event> eventType = bedwars.getClass().getClassLoader()
                .loadClass("io.github.bedwarsrel.events." + name).asSubclass(Event.class);
        Method eventPlayer = eventType.getMethod("getPlayer");
        Method eventGame = eventType.getMethod("getGame");
        Bukkit.getPluginManager().registerEvent(eventType, handler, EventPriority.MONITOR, (listener, event) -> {
            if (!eventType.isInstance(event)) return;
            try {
                Player player = (Player) eventPlayer.invoke(event);
                String arena = (String) gameName.invoke(eventGame.invoke(event));
                if (joined) handler.entered(player, arena);
                else handler.left(player, arena);
            } catch (ReflectiveOperationException failure) {
                throw new EventException(failure);
            }
        }, handler, true);
    }

    boolean enter(Player player, String name) {
        try {
            Object target = getGame.invoke(manager.invoke(bedwars), name);
            return target != null && Boolean.TRUE.equals(transfer.invoke(null, player, target)) && contains(player, name);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("BedwarsRel admission failed", failure);
        }
    }

    boolean contains(Player player, String name) {
        try {
            Object current = getGameOfPlayer.invoke(manager.invoke(bedwars), player);
            return current != null && name.equals(gameName.invoke(current));
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("BedwarsRel lookup failed", failure);
        }
    }

    Map<String, Integer> statuses() {
        try {
            Map<String, Integer> result = new HashMap<>();
            for (Object game : (Iterable<?>) games.invoke(manager.invoke(bedwars))) {
                String current = ((Enum<?>) state.invoke(game)).name();
                boolean closed = Boolean.TRUE.equals(stopping.invoke(game)) || Boolean.TRUE.equals(over.invoke(game));
                int status = 2;
                if (!closed && "WAITING".equals(current)) status = 0;
                if (!closed && "RUNNING".equals(current)) status = 1;
                result.put((String) gameName.invoke(game), status);
            }
            return result;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("BedwarsRel state lookup failed", failure);
        }
    }
}
