package com.purpurflow.client.session;

import com.purpurflow.common.state.Delta;
import com.purpurflow.common.state.DedupWindow;
import com.purpurflow.common.state.Snapshot;

/** 客户端本地状态镜像（H4）：按 seq 去重、按版本号 last-write-wins。 */
public final class LocalMirror {
    private final Snapshot snapshot = new Snapshot();
    private final DedupWindow dedup;

    public LocalMirror(int dedupWindow) {
        this.dedup = new DedupWindow(dedupWindow);
    }

    /** 应用一条 delta，返回是否为首次应用（重复/过期返回 false）。 */
    public boolean apply(long seq, Delta delta) {
        if (!dedup.isNew(seq)) return false;
        snapshot.apply(delta);
        return true;
    }

    /** 应用全量快照（重连兜底）：先清空旧状态与去重窗口，再重建，避免陈旧字段残留。 */
    public void applyFull(Delta fullDelta) {
        dedup.clear();
        snapshot.clear();
        snapshot.apply(fullDelta);
        // 全量快照的 baseSeq 即为新的状态基线，后续 ACK 以它为下界
        ackBaseline = fullDelta.baseSeq();
    }

    private long ackBaseline = -1;

    public long ackBaseline() { return ackBaseline; }

    public Snapshot snapshot() { return snapshot; }
}
