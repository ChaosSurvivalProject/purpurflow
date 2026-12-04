package com.purpurflow.test;

import com.purpurflow.common.state.Delta;
import com.purpurflow.velocity.state.SharedSessionStore;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * VC 架构回归：代理侧共享状态存储。
 * 锁定"epoch 单调递增（不再用 UUID 位常数）""切服保留状态""全量快照重建"三类行为。
 */
class SharedSessionStoreTest {

    @Test
    void epochIsMonotonicAcrossTransfers() {
        SharedSessionStore store = new SharedSessionStore(300_000L);
        UUID p = UUID.randomUUID();
        long e1 = store.transfer(p, "lobby").epoch();
        long e2 = store.transfer(p, "survival").epoch();
        long e3 = store.transfer(p, "lobby").epoch();
        assertTrue(e1 < e2 && e2 < e3, "epoch 必须跨服单调递增，旧实现用 UUID 位为常数会失败");
    }

    @Test
    void stateSurvivesBackendTransfer() {
        SharedSessionStore store = new SharedSessionStore(300_000L);
        UUID p = UUID.randomUUID();
        Delta d = new Delta(1);
        d.put(0, 123L, 1);
        d.put(1, 456L, 1);
        store.observe(p, 10L, 1L, 5L, d, "survival");

        assertNotNull(store.get(p));
        assertEquals(2, store.get(p).snapshot().size(), "代理侧须保留状态快照");
        assertEquals(5L, store.get(p).ackSeq());

        // 切服后状态不丢
        SharedSessionStore.TransferContext ctx = store.transfer(p, "lobby");
        assertTrue(ctx.hasState());
        assertEquals(5L, ctx.ackSeq(), "切服上下文须携带旧 ackSeq 供补偿");
        Delta full = store.fullSnapshot(p);
        assertEquals(2, full.entries().size(), "全量快照须包含切服前的状态");
    }

    @Test
    void freshPlayerHasNoState() {
        SharedSessionStore store = new SharedSessionStore(300_000L);
        UUID p = UUID.randomUUID();
        SharedSessionStore.TransferContext ctx = store.transfer(p, "lobby");
        assertFalse(ctx.hasState(), "新玩家无历史状态，应走正常握手");
    }

    @Test
    void ttlEvictsStaleEntries() throws Exception {
        SharedSessionStore store = new SharedSessionStore(50L);
        UUID p = UUID.randomUUID();
        store.observeAck(p, 1L);
        assertEquals(1, store.size());
        Thread.sleep(80);
        assertTrue(store.evictExpired() >= 1, "过期条目须被回收");
        assertEquals(0, store.size());
    }
}
