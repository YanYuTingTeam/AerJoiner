package com.aermini.matchcore;

import org.junit.Test;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class MatchClientTest {
    @Test public void signsTheSharedGoVector() throws Exception {
        assertEquals("5c943a325cef4699806b1d124db080954ffbbc641706da0e5a3c1a1aeef3db24",
                MatchClient.signature("unit-test-only-secret-for-both-clients".getBytes(StandardCharsets.UTF_8),
                        "/v1/game/authorization", "1700000000000", "000102030405060708090a0b0c0d0e0f",
                        "{}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test public void refreshesRejectedBearerAndReportsUnchangedRoomsTogether() throws Exception {
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger issued = new AtomicInteger();
        AtomicInteger reports = new AtomicInteger();
        java.util.List<JsonObject> bodies = new java.util.concurrent.CopyOnWriteArrayList<>();
        http.createContext("/v1/game/", req -> {
            int status = 200;
            JsonObject data = new JsonObject();
            if (req.getRequestURI().getPath().endsWith("authorization")) {
                data.addProperty("token", "test-" + issued.incrementAndGet());
                data.addProperty("expiresAt", System.currentTimeMillis() + 3000);
            } else {
                reports.incrementAndGet();
                bodies.add(new JsonParser().parse(new InputStreamReader(req.getRequestBody(), StandardCharsets.UTF_8)).getAsJsonObject());
                if (!"Bearer test-2".equals(req.getRequestHeaders().getFirst("Authorization"))) status = 401;
                data.addProperty("updated", 2);
            }
            JsonObject response = new JsonObject();
            response.addProperty("code", status == 200 ? 0 : status);
            response.add("data", data);
            byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
            req.sendResponseHeaders(status, bytes.length);
            req.getResponseBody().write(bytes);
            req.close();
        });
        http.start();
        try {
            MatchClient client = new MatchClient("http://127.0.0.1:" + http.getAddress().getPort(), UUID.randomUUID().toString());
            MatchClient.Room a = new MatchClient.Room(), b = new MatchClient.Room();
            a.proxy = b.proxy = "0";
            a.group = b.group = "bed";
            a.game = "River";
            b.game = "Cliff";
            b.status = 1;
            client.report(Arrays.asList(a, b));
            client.report(Arrays.asList(a, b));
            assertEquals(2, issued.get());
            assertEquals(3, reports.get());
            assertEquals(bodies.get(0), bodies.get(2));
            assertEquals(30000, bodies.get(2).get("ttlms").getAsInt());
            JsonArray rooms = bodies.get(2).getAsJsonArray("rooms");
            assertEquals(2, rooms.size());
            assertEquals("Cliff", rooms.get(1).getAsJsonObject().get("game").getAsString());
            assertTrue(rooms.get(1).getAsJsonObject().get("status").getAsInt() == 1);
        } finally {
            http.stop(0);
        }
    }
}
