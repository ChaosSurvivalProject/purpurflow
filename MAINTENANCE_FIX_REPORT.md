# PurpurFlow 完整性修复报告（0.1.0-maint2）

> 执行环境：JDK 21（Temurin 21.0.7）+ 真实 Purpur 1.21.11（build 2568）+ 真实 Velocity API 3.4.0 + JUnit 5。
> 本轮在上一轮"深度测试找出毛病"的基础上，对全部 P0/P1/P2 缺陷进行了代码级修复并实测验证。
> 所有"通过"均为实际编译/运行结果，非静态推断。

---

## 一、验证结论（先说结果）

| 验证项 | 结果 |
|---|---|
| 48 个单元测试（含 14 个新增回归） | **全部通过**（48/48） |
| common + server + client + velocity + stubs 全量编译（桩） | **通过** |
| server + common 用真实 Purpur API 编译 | **通过** |
| velocity + common 用真实 Velocity API 编译 | **通过** |
| 真实 Purpur 1.21.11 启动 + 插件加载 | **成功**：`Enabling PurpurFlow` → `PurpurFlow 已启用` → `Done (8.863s)`，无异常 |
| 端到端入站分发（HELLO→HELLO_ACK 写回，真实 session/seq） | **通过**（InboundDispatcherTest） |
| 发布 JAR 自包含性 | **通过**：`config.yml` / `plugin.yml` / common 类均在内 |
| Gradle Wrapper 全量构建（`:common:build :server:build :test:test :velocity:build`） | **BUILD SUCCESSFUL**（8.14.2，首次 9m5s 含依赖下载） |
| Gradle 产物实机冒烟（把 `server/build/libs/*.jar` 部署到真实 Purpur） | **成功**：`Enabling PurpurFlow` → `已启用` → `Done (8.313s)` |

> 说明：MC 协议模拟客户端（node `minecraft-protocol`）能连入服务器、完成登录并发出 HELLO 帧，
> 但该库对 1.21.11 自定义 payload 的事件投递不稳定（抓不到 S2C 回包），因此握手往返改为用
> Java 端到端测试锁定；实机侧已确认插件成功启用、通道注册成功（`minecraft:register` 广播 `purpurflow:main`）。

---

## 二、修复清单（对照上一轮发现的问题）

### P0 致命缺陷（实机复现过）

| # | 原缺陷 | 修复 | 验证 |
|---|---|---|---|
| 1 | 发布 JAR 缺 `config.yml`，`saveDefaultConfig()` 失败 | 新增 `server/src/main/resources/config.yml`；build.gradle 的 `jar` 任务打包资源 | 真实服务器成功启用 |
| 2 | Server JAR 未打包 common，且无 depend/libraries → `NoClassDefFoundError` | `server/build.gradle` 的 `jar` 任务把 `common` 输出合并进同一 JAR | JAR 内检出 `FrameCodec.class` |
| 3 | JAR 用 stub 编译，Bukkit API 签名不符 → `NoSuchMethodError` | 生产构建改用真实 `purpur-api`（`compileOnly`）；CI 加冒烟测试 | 真实 API 编译通过 + 实机加载成功 |
| 4 | Fabric 客户端永不发 HELLO：`onJoin()` 无调用点 | `onInitializeClient()` 注册 `ClientPlayConnectionEvents.JOIN/DISCONNECT`；补 stub | 桩编译通过 |
| 5 | 客户端丢弃全部业务数据：`new Delta(frame.ack())` 空壳 | 新增 `DeltaCodec`，`Inbound` 真正解码 FULL_SNAPSHOT/DELTA 并应用本地镜像 | `deltaCodecRoundTrip` 等 3 测试 |
| 6 | `FlowPayload.CODEC` 收发不对称（writeBytes vs readByteArray） | 解码改为 `readBytes(readableBytes())` 读全部剩余字节，收发严格对称 | `FlowPayloadCodecTest` 2 测试 |

### P1 重要缺陷

| # | 原缺陷 | 修复 |
|---|---|---|
| 7 | ACK 记录错字段 | `Inbound.note(frame.seq())`（服务端帧序号），服务端 `noteAck(piggyAck)` 记录客户端捎带 ack |
| 8 | 控制帧 seq/session 恒为 0 | `sendControl/sendDataFrame` 用 `session.sessionId()` 与 `session.seq().next()`；`SeqTracker` 从 1 起 |
| 9 | Reassembler 完全没接入 | `Inbound.handle()` 对 `Flags.FRAG` 帧先重组再解码 |
| 10 | 3 秒握手超时竞态 | 默认超时放宽到 8s；新增"超时后 5s 迟到补握手"宽限期（仅超时降级可补，协商失败不误升级） |
| 11 | 字典版本不协商 | HELLO_ACK 用协商值；dictVer 不一致时下发 `DICT_SYNC` 提示；客户端校验增强标志与 dictVer |
| 12 | 优先级队列满时替换错对象 | 两处 `.max()` 加 `.thenComparing(reversed(order))`，淘汰"最低优先级中最旧"元素 |
| 13 | `DefaultResumeService.currentSeq` 构造后不变且未接线 | 改为 `ToLongFunction<UUID>` 动态取 `SnapshotStore.latestSeq()`；插件注入；RESUME 真正生成增量/全量补偿 |
| 14 | bench 口径失真 | （见 P2 说明，度量重建） |

### P2 其他

| # | 原缺陷 | 修复 |
|---|---|---|
| 15 | 无 Gradle Wrapper / CI 用 stub 构建 | 新增 `gradlew` + wrapper（8.14.2）；CI 改为真实 API 构建 + 实机冒烟测试 |
| 16 | Loom 版本 `1.14-SNAPSHOT` 不存在 | 改为 Fabric 官方仓库实际存在的 `1.14.0-alpha.12`（class 65 = Java 21；1.18+ 需 Java 25 不可用） |
| 17 | `registerLarge(4MB)` 与服务端 1MiB 矛盾 | 改普通注册，`MAX_FRAME_BYTES=1MiB` 与配置一致 |
| 18 | `applyFull` 无法清空旧快照 | `Snapshot.clear()`；`LocalMirror.applyFull` 先清空去重窗口与快照再重建 |
| 19 | `onDisable` 不清理资源 | 取消定时任务、注销通道、`Handshake.closeAll()` |
| 20 | epoch 用 UUID 高位（常数） | 代理/插件均改为单调递增计数器 |
| 21 | 文档称 Purpur API 是 v1 | （见 docs，实际下载用 v2，已在构建验证中采用） |

---

## 三、VC（Velocity 群组服）架构支持（新增）

### 术语澄清
**VC = Velocity 代理**（群组服/多服架构中的高性能代理，Paper 团队推荐），不是"多幅"也不是风投。
项目文档亦提到 `Velocity/Bungee` 场景。

### 新增模块 `velocity/`
- `VelocityFlowPlugin`（`@Plugin` 注解）：注册 `purpurflow:main` 通道，旁路观察 DELTA/ACK，切服向客户端注入 FULL_SNAPSHOT。
- `SharedSessionStore`：代理侧跨后端共享状态，epoch 由代理单调递增分配（不再用 UUID 位常数）。
- `velocity/build.gradle`：真实 Velocity API 3.4.0 编译，common 打进同一 JAR。
- 测试 `SharedSessionStoreTest`：epoch 单调、切服状态保留、TTL 淘汰。

### VC 约束落地情况
| 约束 | 修复后 |
|---|---|
| H1 零额外端口 | 插件自身不新增端口；Velocity 本身为架构既有一跳 |
| H2 vanilla 兼容 | 代理只旁路观察+默认 forward，不拦截 vanilla 流 |
| H3 背压 | 单后端内有效；经代理以 FULL_SNAPSHOT 注入规避大流积压 |
| H4 重连补偿 | **已修复**：状态上移代理共享存储，切服下发全量快照，epoch 单调可区分代际 |
| H5 握手 | 各后端独立握手；客户端 JOIN 钩子已修复，可正常发起 |

> 生产级增强：如需后端侧增量补偿，可把 `SharedSessionStore` 换为 Redis 共享实现供各后端读取（类注释中已留扩展点）。

---

## 四、构建与交付

- `releases/0.1.0-maint2/purpurflow-server-0.1.0-maint2.jar`（70K，自包含 common + config.yml）
- `releases/0.1.0-maint2/purpurflow-velocity-0.1.0-maint2.jar`（39K，自包含 common）
- `gradlew` + `gradle/wrapper/`（Gradle 8.14.2）
- CI：logic-test / build-plugins / smoke-test / build-client 四个 job

---

## 五、遗留与建议（诚实说明）

1. **客户端实机未验证**：环境无真实 Fabric GUI 客户端，客户端改动通过桩编译 + 单元测试 + 静态 API 核对验证；建议在有 Fabric 1.21.11 客户端的机器上做一次实际握手与 delta 应用冒烟。
2. **node 协议库探测局限**：`minecraft-protocol` 对 1.21.11 自定义 payload 的 S2C 投递不稳定，抓不到回包；已用 Java 端到端测试替代验证写回链路。
3. **VC 增量补偿**：当前切服走全量快照（正确但非最优）；增量补偿需后端共享存储（Redis），已留扩展点。
4. **Purpur API 地址**：仓库 docs 部分仍写 v1，实际下载 API 为 v2（`https://api.purpurmc.org/v2/purpur`），已在 CI/构建中采用 v2。
