package com.purpurflow.velocity.state;

import com.purpurflow.common.state.Delta;
import com.purpurflow.common.state.Snapshot;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 代理侧跨后端共享会话状态（VC 架构核心，H4）。
 *
 * <p>问题背景：原服务端 SnapshotStore 是每后端 JVM 内存；玩家经 Velocity 切服后状态丢失，
 * 且 epoch 用 UUID 高位（常数）无法区分代际。本类把状态上移到代理层：
 * <ul>
 *   <li>以玩家 UUID 为 key 持久保存状态快照与最近 ackSeq；</li>
 *   <li>epoch 由代理单调递增分配（{@link #nextEpoch}），跨服/重连严格递增；</li>
 *   <li>切服时 {@link #transfer} 生成新的会话上下文，供代理向下发 RESUME/FULL_SNAPSHOT。</li>
 * </ul>
 *
 * <p>本类零 Velocity 依赖（纯 Java），便于在测试模块中直接单元验证。
 * 生产部署可将后端实现替换为 Redis 等共享存储（见 {@code SharedSessionStore} 的扩展点说明）。
 */
public final class SharedSessionStore {
    /** 单个玩家的共享状态条目。 */
    public static final class Entry {
        private final Snapshot snapshot = new Snapshot();
        private volatile long ackSeq = -1;
        private volatile long epoch;
        private volatile long sessionId;
        private volatile String backend;
        private volatile long lastAccessMs = System.currentTimeMillis();

        public Snapshot snapshot() { return snapshot; }
        public long ackSeq() { return ackSeq; }
        public long epoch() { return epoch; }
        public long sessionId() { return sessionId; }
        public String backend() { return backend; }
        public long lastAccessMs() { return lastAccessMs; }
        void touch() { this.lastAccessMs = System.currentTimeMillis(); }
    }

    /** 切服后生成的新会话上下文。 */
    public record TransferContext(long sessionId, long epoch, long ackSeq, boolean hasState) {}

    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicLong epochSeq = new AtomicLong();
    private final long ttlMs;

    public SharedSessionStore(long ttlMs) { this.ttlMs = ttlMs; }

    /** 代理分配单调递增 epoch（不再用 UUID 位，跨服/重连可区分代际）。 */
    public long nextEpoch() { return epochSeq.incrementAndGet(); }

    /** 记录/更新某玩家来自后端的状态增量与 ack。 */
    public void observe(UUID player, long sessionId, long epoch, long ackSeq, Delta delta, String backend) {
        Entry e = entries.computeIfAbsent(player, k -> new Entry());
        if (delta != null && !delta.isEmpty()) e.snapshot().apply(delta);
        if (ackSeq > e.ackSeq) e.ackSeq = ackSeq;
        if (epoch >= e.epoch) e.epoch = epoch;
        e.sessionId = sessionId;
        e.backend = backend;
        e.touch();
    }

    /** 记录纯 ACK（心跳/捎带帧无 delta 时）。 */
    public void observeAck(UUID player, long ackSeq) {
        Entry e = entries.computeIfAbsent(player, k -> new Entry());
        if (ackSeq > e.ackSeq) e.ackSeq = ackSeq;
        e.touch();
    }

    public Entry get(UUID player) { return entries.get(player); }

    /**
     * 切服/重连：分配新 epoch 与 sessionId，返回携带旧 ackSeq 与"是否有状态"的上下文。
     * 代理据此向新后端下发 RESUME（有状态）或让其等待 FULL_SNAPSHOT。
     */
    public TransferContext transfer(UUID player, String newBackend) {
        Entry e = entries.computeIfAbsent(player, k -> new Entry());
        long newEpoch = nextEpoch();
        long newSessionId = System.currentTimeMillis() + newEpoch;
        boolean hasState = e.snapshot().size() > 0 || e.ackSeq >= 0;
        e.epoch = newEpoch;
        e.sessionId = newSessionId;
        e.backend = newBackend;
        e.touch();
        return new TransferContext(newSessionId, newEpoch, e.ackSeq, hasState);
    }

    /** 生成全量快照 delta，供代理在切服后向下发 FULL_SNAPSHOT 兜底。 */
    public Delta fullSnapshot(UUID player) {
        Entry e = entries.get(player);
        return e == null ? new Delta(-1) : e.snapshot().fullDelta(e.ackSeq);
    }

    /** 周期清理过期条目，防止代理内存无界增长。 */
    public int evictExpired() {
        long cutoff = System.currentTimeMillis() - ttlMs;
        int before = entries.size();
        entries.entrySet().removeIf(en -> en.getValue().lastAccessMs < cutoff);
        return before - entries.size();
    }

    public int size() { return entries.size(); }
}
