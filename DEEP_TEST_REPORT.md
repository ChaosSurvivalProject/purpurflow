# PurpurFlow 深度测试 / 压力测试 / 实机端到端报告

日期：2026-12-04
范围：协议层模糊测试、并发压力、真实 Purpur 1.21.11 端到端握手/容错/恢复、客户端 JAR 完整性。

## 一、测试矩阵与结果

| 层面 | 手段 | 结果 |
|---|---|---|
| 全量构建 | `./gradlew clean build` | BUILD SUCCESSFUL |
| 单元测试 | JUnit 5（含新增 14 项压力/模糊测试） | **62/62 通过** |
| 协议模糊 | 2 万畸形帧 + 2 万畸形 delta + 5000 随机合法帧往返 | 无异常泄漏 |
| 并发压力 | DedupWindow / SnapshotStore / SharedSessionStore 各 8 线程 | 无异常、内存有界 |
| 实机握手 | 真实协议客户端连 Purpur 1.21.11 发 HELLO | 收到 HELLO_ACK |
| 实机容错 | 截断头 / 3 字节超短帧 / 300 字节垃圾帧后发 HELLO | 服务端不崩，仍正常应答 |
| 实机恢复 | HELLO 后 RESUME(ack=1) | 服务端正常处理，无异常 |
| 实机并发 | 2 波 × 20 客户端同时握手+畸形帧冲击 | 20/20 ACK，0 错误，内存稳定 |
| JAR 完整性 | 校验 server/velocity/client JAR 均含 31 个 common 类 | 全部通过 |

## 二、发现并修复的 Bug（6 项）

### BUG-1 《畸形帧解析泄漏运行时异常》（严重 · 安全边界）
- **位置**：`FrameCodec.decodeFrame`
- **现象**：截断帧（8~13 字节合法头后缺字段）或 count=0xFFFF 的帧触发 `BufferUnderflowException`，
  绕过 `catch (FrameException)` 抛到主线程，违反 H5"绝不抛到主线程"安全契约，可被恶意客户端用于刷异常/踢服。
- **修复**：解析主体包 try-catch，`BufferUnderflowException/IndexOutOfBoundsException/IllegalArgumentException`
  统一收敛为 `FrameException`，由调用方计入安全计数后静默丢弃。

### BUG-2 《Delta 载荷解析泄漏异常 + 字段 id 未校验》（严重 · 安全边界）
- **位置**：`DeltaCodec.decode`
- **现象**：随机字节可让 `readVarLong` 越界抛 `BufferUnderflowException`；
  非法字段 id（≥64）触发 `BitPacker.set` 抛 `IllegalArgumentException`。同样泄漏到主线程。
- **修复**：收敛为 `FrameException`；新增字段 id 范围校验 `0 <= key < 64`（DirtyBitmap 为 64 位）。

### BUG-3 《重组器分片 key 哈希冲突》（中 · 数据错乱）
- **位置**：`Reassembler`，key = `(session << 20) ^ (seq & 0xFFFFF)`
- **现象**：seq 高位被截断为 20 位。seq 相差 2^20 整数倍的两帧（如 1 与 1048577）碰撞到同一重组槽，
  导致分片串帧、重组出错。长连接 seq 增长后必然触发。
- **修复**：改用 `record Key(long session, long seq)` 复合 key，全 64 位参与，无截断。

### BUG-4 《恢复链路 delta seq 偏差一位》（严重 · 状态丢失）
- **位置**：`InboundDispatcher.pushDelta`
- **现象**：日志用 `s.seq().current()`（上一帧 seq），发送帧用 `s.seq().next()`（当前帧 seq），
  两者差 1。客户端 ack 帧 seq=N 后，服务端 `deltasAfter(N)` 漏掉最后一条未确认 delta，
  重连恢复（H4）永久丢失该状态更新。
- **修复**：先分配一次 seq，日志与帧共用同一值；空 delta 不占序号不写日志。
  新增集成测试经真实 `pushDelta` 验证日志 seq == 帧 seq 且 RESUME 能补发。

### BUG-5 《超大帧触发限速死锁》（严重 · 可用性）
- **位置**：`RateLimiter.tryAcquire` + `EgressPipeline.drain`
- **现象**：单帧字节数 > 整秒配额（如 1MiB 帧 vs 默认 256KiB/s）时 `tryAcquire` 永远返回 false，
  `drain` 反复把该帧放回队首并 break，导致该帧及其后所有帧永久饿死，链路卡死。
- **修复**：单帧超整秒预算时按满额扣费放行一次（每秒至多一帧超大帧），一旦本窗口已占满则拒绝。
  既解除死锁又保持吞吐上界。

### BUG-6 《客户端 mod JAR 未打包共享协议类》（致命 · 客户端必然崩溃）
- **位置**：`client/build.gradle`
- **现象**：客户端 7 个源文件引用 `com.purpurflow.common.*`，但 Fabric mod 运行时不从编译 classpath
  加载普通 jar 依赖，`implementation project(':common')` 的类不会进 mod jar。原客户端 JAR 含 0 个
  common 类，客户端一进入 play 阶段触碰 FrameCodec/DeltaCodec 即 `NoClassDefFoundError`。
  （服务端此前已 shade common，客户端被遗漏。）
- **修复**：将 common 源码直接纳入 client 的 main sourceSet 由 Loom 一起编译/remap 打进 jar；
  移除 `implementation project(':common')` 避免重复类。现客户端 JAR 含 31 个 common 类。
  CI 增加 JAR 内容断言，防止回归。

## 三、实机环境说明

- 服务端：Purpur 1.21.11-2568，`online-mode=false`，插件为本次修复后重新构建的 server JAR。
- 客户端：受沙箱无 GUI 限制，采用 Minecraft 1.21.11 真实协议客户端（minecraft-protocol 1.68）
  走真实 TCP 链路；因该库对 1.21.11 S2C 自定义载荷解码不可靠，S2C 断言改在原始 TCP socket 字节层完成。
- 客户端 mod JAR 完整性以"含全部共享类 + Fabric 元数据合法"验证；完整 GUI 启动建议在真实 Fabric 1.21.11 环境补测。

## 四、改动文件

- `common/.../protocol/FrameCodec.java`（BUG-1）
- `common/.../state/DeltaCodec.java`（BUG-2）
- `client/.../net/Reassembler.java`（BUG-3）
- `client/build.gradle`（BUG-6）
- `server/.../channel/InboundDispatcher.java`（BUG-4）
- `server/.../egress/RateLimiter.java`（BUG-5）
- `.github/workflows/ci.yml`（JAR 完整性回归）
- `test/src/test/java/com/purpurflow/test/StressFuzzTest.java`（14 项新增测试）
- `releases/0.1.0-maint2/*`（刷新三个 JAR，新增 client JAR）
