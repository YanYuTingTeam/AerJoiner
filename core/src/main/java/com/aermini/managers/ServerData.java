package com.aermini.managers;

public class ServerData {
    private String name;
    private final String displayName;
    private final String ip;
    private volatile int playerCount = 0;
    private String probeId;
    String getProbeId() { return probeId == null ? Coordination.endpoint(this) : probeId; }
    void setProbeId(String id) { probeId = id; }
    private volatile ProbeSample probe = ProbeSample.OFFLINE;
    private volatile int maxPlayers = 0;
    private volatile String state = "";
    private volatile String arenaName = "";
    private volatile String serverAddress = "";
    private volatile String redisMode = "";

    public ServerData(String name, String displayName, String ip) {
        this.name = name;
        this.displayName = displayName;
        this.ip = ip;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getDisplayName() { return displayName; }
    public String getIp() { return ip; }
    public int getPlayerCount() { return redisMode.isEmpty() ? probe.online : playerCount; }
    public void setPlayerCount(int playerCount) {
        this.playerCount = playerCount;
        if (redisMode.isEmpty()) probe = new ProbeSample(playerCount, probe.maximum, probe.motd);
    }
    public String getMotd() { return probe.motd; }
    public void setMotd(String motd) { probe = new ProbeSample(probe.online, probe.maximum, motd); }
    ProbeSample getProbe() { return probe; }
    void setProbe(ProbeSample probe) { this.probe = probe; }
    public int getMaxPlayers() { return redisMode.isEmpty() ? probe.maximum : maxPlayers; }
    public void setMaxPlayers(int maxPlayers) {
        this.maxPlayers = maxPlayers;
        if (redisMode.isEmpty()) probe = new ProbeSample(probe.online, maxPlayers, probe.motd);
    }
    public String getState() { return state; }
    public void setState(String state) { this.state = state; }
    public String getArenaName() { return arenaName; }
    public void setArenaName(String arenaName) { this.arenaName = arenaName; }
    public String getServerAddress() { return serverAddress; }
    public void setServerAddress(String serverAddress) { this.serverAddress = serverAddress; }
    public String getRedisMode() { return redisMode; }
    public void setRedisMode(String redisMode) { this.redisMode = redisMode; }
}
