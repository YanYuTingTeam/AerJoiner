# AerJoiner 的 MatchCore 接入

运行 `mvn clean verify`，在 `plugin/target/` 获取两个插件。

| 安装位置 | 插件 | 配置 |
| --- | --- | --- |
| 允许使用 `/join` 的大厅或子服 | AerJoiner | 在 `plugins/AerJoiner/config.yml` 设置 `matchcore.enabled: true`、`matchcore.endpoint` 和当前代理的 `matchcore.proxy`。 |
| 接收匹配的游戏子服 | MatchHandler | 在 `plugins/MatchHandler/config.yml` 设置 `enabled: true`、`endpoint`、`proxy` 和 Bungee 中真实的 `server` 名称。 |

两端使用与 MatchCore 相同的 `SECURITY_SECRET` 环境变量，也可分别配置 `matchcore.secret` 与 `secret`。首次启动生成配置，填好后重启插件所在服务。跨主机访问使用 HTTPS 或受控私网。旧配置默认使用原有 Redis/MOTD 模式。

**单房间子服**使用 `adapter: server`，将 `game` 设置为 MatchCore 房间文件名（去掉 `.yml`）。玩家进入该子服即进入这个房间。`room-status` 默认是 `waiting`，也可固定为 `running` 或 `closed`。玩法自行控制状态时，设置为 `external` 并由玩法负责向 `POST /v1/game/status` 上报和续租。

**BedwarsRel 子服**使用 `adapter: bedwars`，安装支持 MatchHandler 直登的 BedwarsRel 版本。每个 MatchCore 房间的 `game` 使用该子服的 BedwarsRel 游戏名，可使用 `name` 设置展示名称。MatchHandler 在预登录时读取已为该玩家预留的目标，BedwarsRel 负责出生位置、房间检查、正式加入。MatchHandler 在 BedwarsRel 的入房事件确认会话，离房或断线时释放对应的 `sessionid`。开局、结束和重置会触发状态同步，另每五秒上报该子服的房间状态。固定状态和 Bedwars 上报均使用 30 秒租约，子服断联后房间会随租约到期离线。

大厅的 `/join <group>`、`/aerjoiner quick <group>` 和选房 GUI 都使用 MatchCore。玩家可拥有同一代理上的多个不同房间会话。出现指向同一目标子服的多个未确认预留、且无法唯一确定本次连接应进入哪间 Bedwars 房时，处理插件拒绝这次入服。预留到期由 MatchCore 释放，已确认会话通过对应的 `sessionid` 离开。


启用处理插件后，专用子服默认要求预留。临时共用旧入口时可将 `require-reservation` 设为 `false`，手动直连及服内的原生 `/bw join` 按 BedwarsRel 原有规则执行，其房间成员不计入 MatchCore。需要完整统计的大厅和游戏服统一使用 AerJoiner 的 `/join` 或 GUI；目标就是当前子服时会在本服进入指定房间。
