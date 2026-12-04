package com.purpurflow.server.channel;

import com.purpurflow.common.control.*;
import com.purpurflow.common.protocol.*;
import com.purpurflow.common.state.Delta;
import com.purpurflow.common.state.DeltaCodec;
import com.purpurflow.server.egress.EgressPipeline;
import com.purpurflow.server.egress.Priority;
import com.purpurflow.server.session.Handshake;
import com.purpurflow.server.session.PerPlayerSession;
import com.purpurflow.server.session.ResumeService;
import com.purpurflow.server.session.SessionMode;
import com.purpurflow.server.session.SnapshotStore;
import org.bukkit.entity.Player;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 入站分发：解码帧（白名单 schema），按类型分派。异常计入安全计数，绝不抛到主线程（H5/2.9）。
 *
 * <p>修复要点：
 * <ul>
 *   <li>控制帧 HELLO_ACK/RESUME 应答使用真实 session/seq（不再写死 0）；</li>
 *   <li>RESUME 真正交给 {@link ResumeService} 生成补偿计划，回 FULL_SNAPSHOT / DELTA(fromSeq)；</li>
 *   <li>字典版本协商：客户端声明 dictVer 与服务端不一致时随 HELLO_ACK 下发 DICT_SYNC；</li>
 *   <li>超时降级的会话允许"迟到补握手"（在宽限期内收到 HELLO 可重新升级）。</li>
 * </ul>
 */
public final class InboundDispatcher implements PluginMessageListener {
    private final FrameCodec codec = new FrameCodec();
    private final Handshake handshake;
    private final org.bukkit.plugin.Plugin plugin;
    private long securityInvalidFrames = 0;

    // 由插件注入的重连补偿与快照存储（H4）
    private ResumeService resumeService;
    private SnapshotStore snapshots;

    // 每玩家独立出站编排器（H3）
    private final Map<UUID, EgressPipeline> egress = new ConcurrentHashMap<>();
    private volatile boolean egressEnabled = false;
    private int maxQueue, highWater, maxPackets;
    private long maxBytes;
    private int dictVersion = 1;

    // 迟到补握手宽限期（ms）：超时降级后仍允许在此窗口内升级
    private static final long LATE_HELLO_GRACE_MS = 5000L;

    private Sender sender;

    public InboundDispatcher(Handshake handshake, org.bukkit.plugin.Plugin plugin) {
        this.handshake = handshake;
        this.plugin = plugin;
        this.sender = (p, bytes) -> p.sendPluginMessage(plugin, ChannelRegistrar.CHANNEL, bytes);
    }

    /** 由插件按 Config 启用出站编排（H3）。关闭时 sendControl 退化为直发（H2 回滚）。 */
    public void configureEgress(boolean enabled, int maxQueue, long maxBytesPerSec,
                                int maxPacketsPerSec, int highWatermark) {
        this.egressEnabled = enabled;
        this.maxQueue = maxQueue;
        this.maxBytes = maxBytesPerSec;
        this.maxPackets = maxPacketsPerSec;
        this.highWater = highWatermark;
        if (!enabled) egress.clear();
    }

    /** 注入字典版本、重连补偿服务与快照存储。 */
    public void configureState(int dictVersion, ResumeService resumeService, SnapshotStore snapshots) {
        this.dictVersion = dictVersion;
        this.resumeService = resumeService;
        this.snapshots = snapshots;
    }

    public boolean egressEnabled() { return egressEnabled; }
    public EgressPipeline pipeline(UUID id) { return egress.get(id); }
    /** 测试/诊断用：暴露握手与快照存储以验证 seq 一致性。 */
    public Handshake getHandshake() { return handshake; }
    public SnapshotStore getSnapshots() { return snapshots; }

    /** 由插件在 channel 可写/定时 tick 时调用：排空指定玩家的出站队列。 */
    public int drain(Player player, int maxFrames) {
        EgressPipeline ep = egress.get(player.getUniqueId());
        if (ep == null) return 0;
        return ep.drain(maxFrames, frame -> codec.encode(frame).length);
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!ChannelRegistrar.CHANNEL.equals(channel)) return;
        UUID pid = player.getUniqueId();
        PerPlayerSession session = handshake.session(pid);
        if (session == null) return; // H2：无会话（未握手）直接忽略

        Frame frame;
        try {
            frame = codec.decodeFrame(message);
        } catch (FrameException e) {
            onInvalidFrame(e);
            return;
        }

        for (Message msg : frame.messages()) {
            // 迟到补握手：仅"因超时降级"的会话在 deadline 后的宽限期内收到 HELLO 才重新协商（H5 竞态修复）。
            // 版本协商失败主动降级的会话 deadline 仍在未来，不应被此逻辑误升级。
            if (msg.type() == FrameType.HELLO && session.mode() == SessionMode.VANILLA) {
                long now = System.currentTimeMillis();
                long overdue = now - session.handshakeDeadlineMs();
                if (overdue >= 0 && overdue < LATE_HELLO_GRACE_MS) {
                    session.setMode(SessionMode.HANDSHAKING);
                    session.setHandshakeDeadline(now + 5000L);
                } else {
                    return; // 非超时降级或超过宽限期，维持 vanilla（H2）
                }
            }
            if (session.mode() == SessionMode.VANILLA) return; // H2：降级后零增强流量

            try {
                dispatch(player, session, msg, frame.ack());
            } catch (RuntimeException e) {
                onInvalidFrame(e);
            }
        }
    }

    private void dispatch(Player player, PerPlayerSession s, Message msg, long piggyAck) {
        s.noteAck(piggyAck); // 记录客户端捎带的 ack（它确认的最大服务端 seq）

        switch (msg.type()) {
            case HELLO -> {
                Hello hello = ControlFrame.decodeHello(msg.payload());
                HelloAck ackFrame = handshake.onHello(player.getUniqueId(), hello);
                if (ackFrame != null) {
                    sendControl(player, s, FrameType.HELLO_ACK, ControlFrame.encodeHelloAck(ackFrame));
                    // 字典版本协商：客户端声明版本与服务端不同 → 下发 DICT_SYNC 增量提示
                    if (hello.capability().dictVersion() != dictVersion) {
                        byte[] sync = com.purpurflow.common.dict.DictSync.encode(
                                new com.purpurflow.common.dict.DictSync.Payload(
                                        hello.capability().dictVersion(), java.util.List.of()));
                        sendControl(player, s, FrameType.DICT_SYNC, sync);
                    }
                } else {
                    // 协商失败：下发 DISABLED，客户端降级 vanilla（不踢人）
                    sendControl(player, s, FrameType.DISABLED, new byte[0]);
                }
            }
            case RESUME -> {
                Resume resume = ControlFrame.decodeResume(msg.payload());
                s.noteAck(resume.ackSeq());
                handleResume(player, s, resume);
            }
            case DICT_SYNC_ACK -> { /* 字典确认，进入稳态 */ }
            case HEARTBEAT -> { /* RTT 估算由上层记录时间戳 */ }
            default -> { /* 业务消息由上层 dispatcher 处理 */ }
        }
    }

    /** H4 重连补偿：按 ResumeService 计划增量补发或下发全量快照。 */
    private void handleResume(Player player, PerPlayerSession s, Resume resume) {
        if (resumeService == null || snapshots == null) return; // 未接线时安全跳过
        UUID key = player.getUniqueId();
        ResumeService.ResumePlan plan = resumeService.resume(key, resume.epoch(), resume.ackSeq());
        switch (plan.kind()) {
            case DELTA -> {
                Delta d = snapshots.deltasAfter(key, plan.fromSeq());
                if (d != null && !d.isEmpty()) {
                    sendDataFrame(player, s, FrameType.DELTA, DeltaCodec.encode(d));
                }
            }
            case FULL_SNAPSHOT -> {
                com.purpurflow.common.state.Snapshot snap = snapshots.snapshot(key);
                Delta full = snap == null ? new Delta(plan.fromSeq()) : snap.fullDelta(plan.fromSeq());
                sendDataFrame(player, s, FrameType.FULL_SNAPSHOT, DeltaCodec.encode(full));
            }
            case NONE -> { /* 已是最新，无需补偿 */ }
        }
    }

    /** 业务侧对外 API：向单个玩家推送状态增量（由上层业务调用）。 */
    public void pushDelta(Player player, Delta delta) {
        PerPlayerSession s = handshake.session(player.getUniqueId());
        if (s == null || !s.canSendEnhanced(egressEnabled)) return;
        // 修复 S4：日志 seq 必须与承载该 delta 的帧 seq 严格一致。旧实现 append 用
        // current()（上一帧 seq），sendDataFrame 内部再 next()（当前帧 seq），两者差 1，
        // 导致 RESUME 时 deltasAfter(ack) 漏掉最后一条未确认 delta。现在先分配一次 seq，
        // 日志与帧共用同一值。
        if (delta.isEmpty()) {
            // 空 delta 不占帧序号，也不写日志，避免制造 seq 空洞干扰恢复判定
            return;
        }
        long seq = s.seq().next();
        if (snapshots != null) snapshots.append(player.getUniqueId(), seq, delta);
        sendDataFrame(player, s, FrameType.DELTA, DeltaCodec.encode(delta), seq);
    }

    private void sendControl(Player player, PerPlayerSession s, FrameType type, byte[] payload) {
        int ctlFlags = Flags.RELIABLE_ORDERED | Flags.PRI_CONTROL;
        // 修复：使用真实 session/seq（不再写死 0），dictVer 用协商值
        Frame frame = Frame.data(s.sessionId(), s.seq().next(), s.lastAckSeq(), dictVersion, ctlFlags,
                java.util.List.of(new Message(type, payload)));
        emit(player, frame, Priority.CONTROL);
    }

    private void sendDataFrame(Player player, PerPlayerSession s, FrameType type, byte[] payload) {
        sendDataFrame(player, s, type, payload, s.seq().next());
    }

    /** 使用调用方已分配的 seq 发送数据帧，保证日志 seq 与帧 seq 一致（S4）。 */
    private void sendDataFrame(Player player, PerPlayerSession s, FrameType type, byte[] payload, long seq) {
        int flags = Flags.RELIABLE_ORDERED | Flags.PRI_STATE;
        Frame frame = Frame.data(s.sessionId(), seq, s.lastAckSeq(), dictVersion, flags,
                java.util.List.of(new Message(type, payload)));
        emit(player, frame, Priority.STATE);
    }

    private void emit(Player player, Frame frame, Priority priority) {
        if (egressEnabled) {
            EgressPipeline ep = egress.computeIfAbsent(player.getUniqueId(), id ->
                    new EgressPipeline(maxQueue, maxBytes, maxPackets, highWater,
                            p -> channelWritable.getOrDefault(id, true)));
            byte[] bytes = codec.encode(frame);
            ep.offer(frame, priority, bytes.length, player,
                    f -> { sender.send(player, codec.encode(f)); return true; });
        } else {
            sender.send(player, codec.encode(frame)); // 回滚路径：直发
        }
    }

    /** 可写性探测结果缓存，由插件在 Netty 可写性变化时更新（H3）。 */
    private final Map<UUID, Boolean> channelWritable = new ConcurrentHashMap<>();
    public void setWritable(UUID id, boolean writable) { channelWritable.put(id, writable); }

    /** 玩家离开时清理其编排器，避免无界增长（R-12）。 */
    public void removePlayer(UUID id) {
        egress.remove(id);
        channelWritable.remove(id);
    }

    private void onInvalidFrame(Exception e) {
        securityInvalidFrames++;
        // 生产环境接入 Metrics 计数 + 日志降噪；骨架阶段计数但不崩服
    }

    public long securityInvalidFrames() { return securityInvalidFrames; }

    public interface Sender {
        void send(Player player, byte[] bytes);
    }
    public void setSender(Sender sender) { this.sender = sender; }
}
