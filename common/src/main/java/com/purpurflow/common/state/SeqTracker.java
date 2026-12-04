package com.purpurflow.common.state;

/**
 * 单调递增序号追踪器（每会话独立）。seq 用于幂等去重与 ack 捎带。
 */
public final class SeqTracker {
    private long next;

    // 从 1 开始：seq=0 保留为"未分配/无效"哨兵，避免首帧 seq 与旧的"写死 0"缺陷混淆
    public SeqTracker() { this(1L); }
    public SeqTracker(long initial) { this.next = initial; }

    /** 取下一个 seq 并自增。 */
    public synchronized long next() { return next++; }

    /** 当前最大值（最后一个已分配 seq）。 */
    public synchronized long current() { return next - 1; }

    public synchronized void reset(long value) { this.next = value; }
}
