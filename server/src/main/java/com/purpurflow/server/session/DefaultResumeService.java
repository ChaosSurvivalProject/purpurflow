package com.purpurflow.server.session;

import java.util.UUID;
import java.util.function.ToLongFunction;

/**
 * ResumeService 默认实现：命中则增量，否则全量快照。
 *
 * <p>修复：旧实现持有构造时固定的 currentSeq，新 delta 追加后仍判定"无需恢复"。
 * 现在当前 seq 由 {@link ToLongFunction} 按 session 动态提供（接到 SnapshotStore 的最新 seq），
 * 且快照不存在（跨代/被清理）时回退全量，防止跨代误用旧快照。
 */
public final class DefaultResumeService implements ResumeService {
    private final SnapshotStore store;
    private final ToLongFunction<UUID> currentSeqFn;

    /** 兼容旧构造：以固定值作为序列源（仅测试/无动态源时使用）。 */
    public DefaultResumeService(SnapshotStore store, long fixedCurrentSeq) {
        this(store, id -> fixedCurrentSeq);
    }

    public DefaultResumeService(SnapshotStore store, ToLongFunction<UUID> currentSeqFn) {
        this.store = store;
        this.currentSeqFn = currentSeqFn;
    }

    @Override
    public ResumePlan resume(UUID sessionId, long epoch, long ackSeq) {
        long current = currentSeqFn.applyAsLong(sessionId);
        if (current < 0) return ResumePlan.none();       // 无任何状态
        if (ackSeq >= current) return ResumePlan.none(); // 已是最新
        // 快照不存在（跨代/被清理）→ 全量；存在且日志命中 → 增量
        if (store.snapshot(sessionId) == null) return ResumePlan.full();
        if (store.canResumeIncrementally(sessionId, ackSeq)) {
            return ResumePlan.delta(ackSeq);
        }
        return ResumePlan.full();
    }
}
