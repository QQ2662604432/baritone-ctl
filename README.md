# baritone-ctl — 用法说明

Fabric 伴生 mod：在**真原版 26.3 客户端**里开一个 unix socket，双向 NDJSON，
协议对齐现有 Rust bot 控制通道（`crates/horizon-bots/src/puppet.rs`，protocol 777），
智能体现有的客户端脚本可直接复用。

- 依赖：Fabric Loader ≥ 0.19.5（26.3 对应 0.19.5）、Minecraft ~26.3
- 建议同装：Baritone（mod id `baritone-meteor`，26.3 构建）。未装 Baritone 时
  mod 照常启动并监听 socket，但所有用到 Baritone 的 op 返回
  `{"type":"error","error":"Baritone is not available ..."}`
- 无 socket 客户端连接时，mod 只开一个监听线程，**不影响任何游戏行为**。

## 1. 编译

```bash
# 在编译机上（先备好：~/jdk-25 与 Gradle 9.x，或 sdkman）
cd ctl-mod
mkdir -p libs
cp <下载到的 Baritone 26.3 fabric jar> libs/baritone.jar
gradle build          # 或用 TUNA 镜像装的 gradle
# 产物：build/libs/baritone-ctl-0.1.0.jar
```

说明：
- `build.gradle` 用 fabric-loom **1.20.1** + official Mojang mappings（mojmap）。
  若该 loom 版本的 DSL 有变动（`useOfficialMojangMappings()` 报未知方法），按报错
  换成对应写法即可，报错信息照抄回来调整。
  Baritone 源码（baritone-26.3 分支）同样基于 mojmap，类名一致。
- Baritone 只是 `compileOnly`，不打进本 mod；运行时 Baritone jar 放游戏
  `mods/` 目录即可。
- 若 loom 版本或 DSL 与编译机不符，报错信息照抄回这里即可调整。

## 2. 配置

| 配置项 | 系统属性 | 环境变量 | 默认 |
|---|---|---|---|
| socket 路径 | `baritone.ctl.socket` | `BARITONE_CTL_SOCKET` | `/tmp/baritone-ctl.sock` |

在启动命令里加 `-Dbaritone.ctl.socket=/tmp/xxx.sock` 即可改路径。

## 3. 协议

连接建立后，mod 立即发送一行：

```json
{"type":"hello","protocol":777,"bots":1}
```

之后每行一个 JSON 请求（`op` 必填，`id` 可选原样回传，`bot` 只支持 0）：

```json
{"op":"goto","id":42,"bot":0,"pos":[100,64,-200],"exact":false}
```

返回分两类（与 Rust bot 完全一致）：

- 数据类（无 ack）：`state`、`block`、`blocks`、`path`
- 确认类：其余 op 返回 `{"type":"ack","id":..,"op":..,"bot":0}`；出错返回
  `{"type":"error","id":..,"error":".."}`

### op 一览

| op | 入参 | 返回 |
|---|---|---|
| `state` | 无 | `{"type":"state",...}` 见下 |
| `block` | `pos:[x,y,z]` | `{"type":"block","id":..,"bot":0,"pos":..,"state":<注册序号>,"name":..,"loaded":true}` |
| `blocks` | `center:[x,y,z]`（缺省=玩家脚下）、`radius`（默认4，上限8）、`limit`（默认512） | `{"type":"blocks","id":..,"bot":0,"center":..,"radius":..,"limit":..,"scanned":..,"unloaded":0,"count":..,"truncated":..,"blocks":[{"pos":..,"state":..,"name":..}]}`，空气不列出 |
| `goto` | `pos:[x,y,z]`、`exact`（false→GoalXZ 只到该 xz 平面，true→GoalBlock 精确方块） | ack |
| `follow` | `uuid:<hex>` 或 `name:<玩家名>`（大小写不敏感）、`range`（可选，映射到 Baritone `followRadius` 设置，1–16） | ack |
| `path` | `pos:[x,y,z]`、`exact`、`timeout_ms`（默认1000，上限10000） | `{"type":"path","id":..,"bot":0,"start":[..],"goal":..,"length":..,"truncated":..,"cost":..,"partial":..,"unreachable":..,"reason":..,"nodes":..,"replans":..,"steps":[{"from":[..],"to":[..],"action":"walk\|jump\|fall","cost":..}]}`（steps 最多1024；只计算不执行，算完即 cancel） |
| `stop_path` | 无 | ack（`cancelEverything()` + 停 follow） |
| `chat` | `text:<字符串>` | ack（走 vanilla 聊天发送链路；带 `/` 开头服务器端按命令处理） |
| `command` | `text:<命令>` | ack（自动补 `/`，用 `ServerboundChatCommandPacket`） |
| `switch_slot` | `slot:0-8` | ack |
| `watch` | `interval_ms`（默认250，限50–5000） | ack，之后每 interval 自动推送 `state` |
| `unwatch` | 无 | ack，停止推送 |
| `quit` | 无 | ack 后优雅退出客户端 |

### `state` 字段

```json
{
  "type":"state","bot":0,"online":true,
  "pos":[x,y,z],"velocity":[x,y,z],"yaw":..,"pitch":..,"on_ground":true,
  "flying":false,"may_fly":false,"sprinting":false,
  "carried":3,
  "held":{"item":"minecraft:iron_pickaxe","count":1},
  "health":20.0,
  "entity_id":12,
  "dimension":"minecraft:overworld",
  "chunks":42,
  "entities":[
    {"id":3,"type":"minecraft:zombie","name":"minecraft:zombie","uuid":"..","pos":[..],"health":20.0}
  ],
  "path":{
    "active":true,"mode":"goto","goal":"100, 64, -200",
    "length":42,"done":false,"cost":180.5,"nodes":1234,
    "partial":false,"unreachable":false,"replans":1,"reason":""
  }
}
```

与 Rust bot 的已知差异（字段名对齐，语义按本 mod 实现）：
- 已实现：pos/velocity/yaw/pitch/on_ground/flying/may_fly/sprinting/carried/held/
  health/entity_id/dimension/chunks/entities/path（含 active/mode/goal/length/done/
  cost/partial/unreachable/reason/replans/nodes）。
- 不返回（Rust 有、本 mod 无）：collision、vertical_collision、stalled、
  fall_distance、shapes、entity_names、server_held、dead、respawn*、window、input。
  现有脚本按 key 取值时这些会是 null/缺省，注意兼容。
- `entities` 只含距玩家 ≤32 格的实体；非生物 `health` 为 `-1`。
- `path.mode`：`goto` / `follow` / `none`（由最后执行的 op 维护）。
- `path.replans`：监听 Baritone 路径重算（同一 goal 下路径起点变化）计数。
- `path` 的 `action` 由移动方向推导（jump/fall/walk），与 Rust 的 movement 名不同。
- `blocks` 的 `unloaded` 恒为 0（客户端查询成功即视为已加载）。

## 4. 与服务器/登录的关系

本 mod 不处理登录与连接：离线登录用启动参数（`--username YOUR_ACCOUNT
--accessToken 0`），自动连服用 `--quickPlayMultiplayer 127.0.0.1:25565`，
账号名和服务器地址都在 `scripts/run-client.sh` 里用环境变量覆盖。

## 5. 排障

| 现象 | 原因/处理 |
|---|---|
| 无 `/tmp/baritone-ctl.sock` | mod 未加载：查 `.minecraft` 日志里 `[baritone-ctl]` 行；确认 fabric.mod.json 的 depends 版本满足 |
| 连接后收到 `Baritone is not available` | 游戏 mods/ 里没有 Baritone 26.3 jar |
| 收到 `client not in game` | 客户端还在标题屏/没进服务器，稍等再试 |
| `chat` 成功但服务器无反应 | 服务器开了 enforce-secure-profile 且不接受未签名聊天；离线服务器一般无此问题，见部署方案 §9 |
| socket 被旧进程占用 | 启动脚本会先删旧 socket 文件 |

## 改成你自己的环境

> 项目还在测试阶段，op 名、字段和文件结构都可能变。

大部分已经用环境变量参数化，不用改代码：

| 要改什么 | 怎么改 | 默认 |
|---|---|---|
| 离线账号名 | `NAME=你的名字 ./scripts/run-client.sh` | `YOUR_ACCOUNT` |
| 服务器地址 | `SERVER=你的地址:25565 ./scripts/run-client.sh` | `127.0.0.1:25565`（本地隧道口） |
| 控制 socket 路径 | 启动客户端前 `export BARITONE_CTL_SOCKET=/你的/路径.sock` | `/tmp/baritone-ctl.sock` |
| Baritone jar | 编译期放 `libs/baritone.jar`，运行期放游戏 `mods/` | — |

> 仓库里的账号名、地址一律是占位符（`YOUR_ACCOUNT` / `YOUR_SERVER` / `~/shelf/...`）。
> 跑起来之前先按上表改成你自己的环境；`127.0.0.1:25565` 只是"本地隧道口"，
> 真实服务器地址放在你自己的启动脚本或 `~/.ssh/config` 里，不进仓库。

要动代码的地方：

- `build.gradle`：fabric-loom 1.20.1 + mojmap，Gradle 9.x + JDK 25。换 loom 版本时
  `useOfficialMojangMappings()` 可能要跟着改。
- `Ops.java` 顶部的判定常量：`WATCH_ANGLE_DEG=60` / `VIEW_ANGLE_DEG=51` /
  `NIGHT_START_TICK=12500` / `NIGHT_END_TICK=23500` / `TICKS_PER_DAY=24000`。
- 调试播报触发词（`调试开` / `调试关` / `!debug on` / `!debug off`）在 `Ops.java` 的聊天捕获里。

**注意**：本仓库假设客户端跑在一台机器、大脑跑在另一台（大脑走 SSH 隧道）。
机器够强想全跑本机的话，见 `bot-brain/README.md` 的"本地跑"一节。

