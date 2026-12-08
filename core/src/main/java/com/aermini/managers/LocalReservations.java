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

    boolean reserve(String room, ProbeSample sample, UUID ticket, Set<UUID> members, long ttl) {
        long now = System.nanoTime();
        Map<UUID, Seat> seats = rooms.computeIfAbsent(room, k -> new HashMap<>());
        seats.values().removeIf(seat -> now - seat.expires >= 0);
        int added = 0;
        for (UUID id : members) {
            Seat seat = seats.get(id);
            if (seat == null) added++;
            else if (!seat.ticket.equals(ticket)) return false;
        }
        if (sample.online < 0 || (added > 0 && (long) sample.online + seats.size() + added > sample.maximum)) return false;
        Seat hold = new Seat(ticket, now + TimeUnit.MILLISECONDS.toNanos(ttl));
        for (UUID id : members) seats.put(id, hold);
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
