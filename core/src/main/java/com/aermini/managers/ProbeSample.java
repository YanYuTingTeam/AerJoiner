package com.aermini.managers;

import com.aermini.util.SLPing;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** The same immutable measurement is used for eligibility and the Redis capacity check. */
final class ProbeSample {
    static final ProbeSample OFFLINE = new ProbeSample(-1, 0, "");
    final int online;
    final int maximum;
    final String motd;

    ProbeSample(int online, int maximum, String motd) {
        this.online = online;
        this.maximum = maximum;
        this.motd = motd;
    }

    static ProbeSample of(SLPing.Response response) {
        return response == null ? OFFLINE : new ProbeSample(response.online, response.max, response.motdClean);
    }

    String encode() {
        return online + ":" + maximum + ":" + Base64.getEncoder().encodeToString(motd.getBytes(StandardCharsets.UTF_8));
    }

    static ProbeSample decode(String value) {
        String[] parts = value.split(":", 3);
        if (parts.length != 3) throw new IllegalArgumentException("Invalid SLP sample");
        return new ProbeSample(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]),
                new String(Base64.getDecoder().decode(parts[2]), StandardCharsets.UTF_8));
    }
}
