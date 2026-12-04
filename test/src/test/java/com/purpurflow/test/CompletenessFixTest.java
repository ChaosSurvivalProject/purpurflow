package com.purpurflow.test;

import com.purpurflow.common.state.*;
import com.purpurflow.server.egress.EgressPipeline;
import com.purpurflow.server.egress.Priority;
import com.purpurflow.server.session.SnapshotStore;
import com.purpurflow.common.protocol.Frame;
import com.purpurflow.common.protocol.FrameType;
import com.purpurflow.common.protocol.Message;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 完整性修复回归：覆盖本轮针对 P0/P1/P2 缺陷的修复点。
 */
class CompletenessFixTest {

    // ---- 客户端丢弃业务数据：DeltaCodec 往返 ----
    @Test
    void deltaCodecRoundTrip() {
        Delta d = new Delta(42L);
        d.put(0, -12345L, 7);
        d.put(17, 999999L, 3);
        d.put(63, Long.MIN_VALUE, 1);
        byte[] wire = DeltaCodec.encode(d);
        Delta back = DeltaCodec.decode(wire);
        assertEquals(42L, back.baseSeq());
        assertEquals(3, back.entries().size());
        assertEquals(-12345L, back.entries().get(0).value());
        assertEquals(7L, back.entries().get(0).version());
        assertEquals(Long.MIN_VALUE, back.entries().get(63).value());
    }

    @Test
    void deltaCodecRejectsTrailingBytes() {
        byte[] wire = DeltaCodec.encode(new Delta(1L));
        byte[] bad = java.util.Arrays.copyOf(wire, wire.length + 1);
        bad[bad.length - 1] = 0x01;
        assertThrows(com.purpurflow.common.protocol.FrameException.class, () -> DeltaCodec.decode(bad));
    }

    // ---- FULL_SNAPSHOT 真正清空旧状态 ----
    @Test
    void snapshotClearRemovesStaleFields() {
        Snapshot s = new Snapshot();
        s.put(0, 100, 1);
        s.put(1, 200, 1);
        assertEquals(2, s.size());
        s.clear();
        assertEquals(0, s.size());
        assertEquals(0, s.value(0), "清空后旧字段不得残留");
        assertEquals(-1, s.version(0));
    }

    // ---- 优先级队列满时淘汰最旧的最低优先级元素 ----
    @Test
    void evictionDropsOldestLowestPriority() {
        // maxQueue=2，限速足够高、背压开放。先塞入两条 TELEMETRY，再塞 CONTROL，
        // 应淘汰最早入队的那条 TELEMETRY（f1），保留 f2 与新 CONTROL。
        EgressPipeline ep = new EgressPipeline(2, 10_000_000L, 1000, 100, p -> true);
        List<String> got = new java.util.ArrayList<>();
        com.purpurflow.server.egress.EgressPipeline.Sink sink = f -> {
            got.add(new String(f.messages().get(0).payload(), java.nio.charset.StandardCharsets.UTF_8));
            return true;
        };
        assertTrue(ep.offer(frame("f1"), Priority.TELEMETRY, 1, "p", sink));
        assertTrue(ep.offer(frame("f2"), Priority.TELEMETRY, 1, "p", sink));
        assertTrue(ep.offer(frame("ctl"), Priority.CONTROL, 1, "p", sink));
        ep.drain(10, f -> 1);
        assertTrue(got.contains("f2"), "较新的 TELEMETRY 应保留");
        assertTrue(got.contains("ctl"), "控制帧应保留");
        assertFalse(got.contains("f1"), "应淘汰最早的最低优先级帧 f1");
    }

    private static Frame frame(String tag) {
        return Frame.data(1L, 1L, 0L, 1, 0,
                List.of(new Message(FrameType.RAW, tag.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
    }

    // ---- DefaultResumeService 动态 seq：新 delta 追加后能识别需补偿 ----
    @Test
    void resumeServiceUsesDynamicSeq() {
        SnapshotStore store = new SnapshotStore(16, 300);
        java.util.UUID id = java.util.UUID.randomUUID();
        com.purpurflow.server.session.DefaultResumeService svc =
                new com.purpurflow.server.session.DefaultResumeService(store, k -> store.latestSeq(k));
        // 无状态：none
        assertEquals(com.purpurflow.server.session.ResumeService.ResumePlan.Kind.NONE,
                svc.resume(id, 1, -1).kind());
        Delta d = new Delta(1); d.put(0, 5, 1);
        store.append(id, 1, d);
        store.append(id, 2, d);
        // ack=0 落后于最新 seq=2 → 增量
        assertEquals(com.purpurflow.server.session.ResumeService.ResumePlan.Kind.DELTA,
                svc.resume(id, 1, 0).kind());
        // ack=2 已是最新 → none
        assertEquals(com.purpurflow.server.session.ResumeService.ResumePlan.Kind.NONE,
                svc.resume(id, 1, 2).kind());
    }

    // ---- SnapshotStore.latestSeq 正确 ----
    @Test
    void latestSeqTracksAppend() {
        SnapshotStore store = new SnapshotStore(8, 300);
        java.util.UUID id = java.util.UUID.randomUUID();
        assertEquals(-1L, store.latestSeq(id));
        Delta d = new Delta(1); d.put(0, 1, 1);
        store.append(id, 5, d);
        store.append(id, 9, d);
        assertEquals(9L, store.latestSeq(id));
    }
}
