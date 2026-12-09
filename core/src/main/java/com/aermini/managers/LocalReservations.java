package com.aermini.managers;

import java.util.*;
import java.util.concurrent.TimeUnit;

/** Explicit redis.enabled=false mode, confined to this lobby's main thread. */
final class LocalReservations {
    private final Map<String, Map<UUID, Seat>> rooms = new HashMap<>();
    private static final class Seat {
        final UUID ticket;
        final long expires;
        Seat(UUID ticket, long expires) { this.ticket = ticket; this.expires = expires; }
    }

    boolean reserve(String room, ProbeSample sample, UUID ticket, UUID playerId, long ttl) {
        long now = System.nanoTime();
        Map<UUID, Seat> seats = rooms.computeIfAbsent(room, k -> new HashMap<>());
        seats.values().removeIf(seat -> now - seat.expires >= 0);
        Seat existing = seats.get(playerId);
        if (sample.online < 0) return false;
        if (existing != null) {
            if (!existing.ticket.equals(ticket)) return false;
        } else if ((long) sample.online + seats.size() >= sample.maximum) {
            return false;
        }
        seats.put(playerId, new Seat(ticket, now + TimeUnit.MILLISECONDS.toNanos(ttl)));
        return true;
    }

    void release(String room, UUID ticket) {
        Map<UUID, Seat> seats = rooms.get(room);
        if (seats != null) {
            seats.values().removeIf(seat -> seat.ticket.equals(ticket));
            if (seats.isEmpty()) rooms.remove(room);
        }
    }
}
