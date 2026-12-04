package com.purpurflow.test;

import com.purpurflow.common.protocol.Frame;
import com.purpurflow.common.protocol.FrameCodec;
import com.purpurflow.common.protocol.FrameException;
import com.purpurflow.common.protocol.FrameType;
import com.purpurflow.common.protocol.Flags;
import com.purpurflow.common.protocol.Message;
import com.purpurflow.common.protocol.VarInts;
import com.purpurflow.common.state.DedupWindow;
import com.purpurflow.common.state.Delta;
import com.purpurflow.common.state.DeltaCodec;
import com.purpurflow.common.state.Snapshot;
import com.purpurflow.client.net.Reassembler;
import com.purpurflow.server.egress.EgressPipeline;
import com.purpurflow.server.egress.Priority;
import com.purpurflow.server.session.SnapshotStore;
import com.purpurflow.velocity.state.SharedSessionStore;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 压力 / 模糊测试：用随机与恶意输入冲击协议解析、重组、去重、背压与共享状态，
 * 目标不是验证正常路径，而是找出会导致崩溃、越界、死锁或状态错乱的缺陷。
 */
class StressFuzzTest {

    // ------------------------------------------------------------------
    // 1. 解析器健壮性：任何畸形字节都只能抛 FrameException，绝不能泄漏
    //    BufferUnderflowException / IndexOutOfBounds 等运行时异常到主线程。
    // ------------------------------------------------------------------

    @Test
    void fuzz_decodeFrame_neverThrowsNonFrameException() {
        FrameCodec codec = new FrameCodec();
        Random rnd = new Random(20261204L);
        int cases = 20000;
        for (int i = 0; i < cases; i++) {
            byte[] bytes = new byte[rnd.nextInt(64)];
            rnd.nextBytes(bytes);
            attemptDecode(codec, bytes, "random-" + i);
        }
    }

    @Test
    void truncatedValidHeader_throwsFrameExceptionNotBufferUnderflow() {
        FrameCodec codec = new FrameCodec();
        // 合法 magic + ver + flags + session(4) = 8 字节，后面 seq/ack/dictVer 全缺
        byte[] h = new byte[8];
        h[0] = Frame.MAGIC0; h[1] = Frame.MAGIC1; h[2] = Frame.CURRENT_VERSION;
        for (int len = 8; len <= 13; len++) {
            byte[] cut = java.util.Arrays.copyOf(h, len);
            attemptDecode(codec, cut, "truncated-header-len-" + len);
        }
    }

    @Test
    void hugeMessageCount_throwsFrameExceptionNotUnderflow() {
        FrameCodec codec = new FrameCodec();
        // magic2 ver1 flags1 session4 seq1 ack1 dict2 = 12, 然后 count=0xFFFF（但无消息体）
        ByteBuffer buf = ByteBuffer.allocate(64);
        buf.put((byte) Frame.MAGIC0); buf.put((byte) Frame.MAGIC1);
        buf.put((byte) Frame.CURRENT_VERSION); buf.put((byte) 0);
        buf.putInt(1);
        VarInts.writeVarLong(buf, 1); VarInts.writeVarLong(buf, 0);
        buf.putShort((short) 1);
        VarInts.writeVarInt(buf, 0xFFFF);
        byte[] bytes = java.util.Arrays.copyOf(buf.array(), buf.position());
        attemptDecode(codec, bytes, "huge-count");
    }

    @Test
    void fuzz_deltaCodec_decodeNeverThrowsNonFrameException() {
        Random rnd = new Random(777L);
        for (int i = 0; i < 20000; i++) {
            byte[] bytes = new byte[rnd.nextInt(48)];
            rnd.nextBytes(bytes);
            try {
                DeltaCodec.decode(bytes);
            } catch (FrameException ok) {
                // 期望的受控异常
            } catch (RuntimeException bad) {
                fail("DeltaCodec 对畸形输入泄漏了非 FrameException: " + bad.getClass().getName()
                        + " @case " + i + ", bytes=" + bytes.length);
            }
        }
    }

    private static void attemptDecode(FrameCodec codec, byte[] bytes, String label) {
        try {
            codec.decodeFrame(bytes);
        } catch (FrameException ok) {
            // 受控异常，OK
        } catch (RuntimeException bad) {
            fail("decodeFrame 对畸形输入泄漏了非 FrameException: " + bad.getClass().getName()
                    + " @ " + label + ", len=" + bytes.length);
        }
    }

    // ------------------------------------------------------------------
    // 2. 往返一致性：随机合法帧 / delta 必须无损往返
    // ------------------------------------------------------------------

    @Test
    void fuzz_frameCodecRoundTrip_randomValidFrames() {
        FrameCodec codec = new FrameCodec();
        Random rnd = new Random(4242L);
        for (int i = 0; i < 5000; i++) {
            int n = rnd.nextInt(6);
            List<Message> msgs = new ArrayList<>();
            for (int j = 0; j < n; j++) {
                byte[] payload = new byte[rnd.nextInt(256)];
                rnd.nextBytes(payload);
                msgs.add(new Message(FrameType.RAW, payload));
            }
            int flags = rnd.nextBoolean() ? Flags.CRC : 0;
            // session 在线上是 u32（putInt/getInt + Integer.toUnsignedLong），故期望值须无符号化
            long session = Integer.toUnsignedLong(rnd.nextInt());
            Frame f = Frame.data(session, rnd.nextInt(1000) + 1, rnd.nextInt(1000),
                    rnd.nextInt(100), flags, msgs);
            byte[] enc = codec.encode(f);
            Frame dec = codec.decodeFrame(enc);
            assertEquals(f.seq(), dec.seq(), "seq @case " + i);
            assertEquals(f.session(), dec.session(), "session @case " + i);
            assertEquals(f.messages().size(), dec.messages().size(), "msg count @case " + i);
            for (int j = 0; j < n; j++) {
                assertArrayEquals(f.messages().get(j).payload(), dec.messages().get(j).payload(),
                        "payload " + j + " @case " + i);
            }
        }
    }

    @Test
    void fuzz_deltaCodecRoundTrip_randomDeltas() {
        Random rnd = new Random(99L);
        for (int i = 0; i < 5000; i++) {
            long base = rnd.nextInt(10000);
            Delta d = new Delta(base);
            int n = rnd.nextInt(64);
            for (int j = 0; j < n; j++) {
                // DirtyBitmap 是 64 位，字段 id 合法区间 0..63
                d.put(rnd.nextInt(64), rnd.nextLong(), rnd.nextInt(1000));
            }
            Delta dec = DeltaCodec.decode(DeltaCodec.encode(d));
            assertEquals(base, dec.baseSeq());
            assertEquals(d.entries().size(), dec.entries().size());
            for (var e : d.entries().entrySet()) {
                Delta.Entry got = dec.entries().get(e.getKey());
                assertNotNull(got, "key " + e.getKey() + " @case " + i);
                assertEquals(e.getValue().value(), got.value());
                assertEquals(e.getValue().version(), got.version());
            }
        }
    }

    // ------------------------------------------------------------------
    // 3. 重组器：seq 超过 2^20 时 key 冲突
    // ------------------------------------------------------------------

    @Test
    void reassembler_highSeqDoesNotCollide() {
        Reassembler r = new Reassembler(64, 10_000);
        // 三个不同 seq，但低 20 位相同（都是 1），使用相同 session。
        // 直接用 Frame 构造器指定 fragIndex 0/1，构造两片分片帧。
        long[] highSeqs = {1L, (1L << 20) + 1L, (1L << 21) + 1L};
        for (long seq : highSeqs) {
            byte[] part0 = new byte[]{(byte) seq};
            byte[] part1 = new byte[]{(byte) (seq + 100)};
            Frame f0 = new Frame(Frame.CURRENT_VERSION, Flags.FRAG | Flags.MORE, 7L, seq, 0, 1,
                    0, List.of(new Message(FrameType.RAW, part0)));
            Frame f1 = new Frame(Frame.CURRENT_VERSION, Flags.FRAG, 7L, seq, 0, 1,
                    1, List.of(new Message(FrameType.RAW, part1)));
            assertNull(r.accept(f0, part0), "seq=" + seq + " 第一片不应完成");
            byte[] out = r.accept(f1, part1);
            assertNotNull(out, "seq=" + seq + " 的两片分片应能独立重组，疑似 key 冲突");
            assertArrayEquals(new byte[]{part0[0], part1[0]}, out, "seq=" + seq + " 重组字节应正确");
        }
    }

    // ------------------------------------------------------------------
    // 4. 背压/限速：超大帧不得永久阻塞队列
    // ------------------------------------------------------------------

    @Test
    void egressOversizeFrameDoesNotBlockFollowingFrames() {
        // 每秒 10 字节，但单帧 100 字节 → 旧 tryAcquire 永远失败，队首死锁
        EgressPipeline ep = new EgressPipeline(16, 10, 1000, 1000, p -> true);
        FrameCodec codec = new FrameCodec();
        Frame big = Frame.data(1, 1, 0, 1, 0,
                List.of(new Message(FrameType.RAW, new byte[100])));
        AtomicInteger bigSent = new AtomicInteger();
        // 超大帧作为唯一队首（最高优先级）也必须能被放行，否则整条链路饿死
        ep.offer(big, Priority.CONTROL, 100, new Object(), f -> { bigSent.incrementAndGet(); return true; });
        for (int i = 0; i < 20; i++) ep.drain(8, f -> codec.encode(f).length);
        assertEquals(1, bigSent.get(),
                "单帧超过整秒配额时被无限放回队首，超大帧永远发不出（限速死锁）");
    }

    // ------------------------------------------------------------------
    // 5. 恢复链路：delta 记录的 seq 必须与承载它的帧 seq 一致（off-by-one）
    // ------------------------------------------------------------------

    @Test
    void snapshotStoreResumeDoesNotSkipLastUnackedDelta() {
        // 直接驱动修复后的 InboundDispatcher.pushDelta：它应保证日志 seq == 承载帧 seq。
        // 客户端只收到第 1 帧（ack=1），第 2 帧丢失；RESUME(ack=1) 必须能补发第 2 帧的 delta。
        com.purpurflow.server.channel.InboundDispatcher d = resumeDispatcher();
        InboundDispatcherTest.FakePlayer p = new InboundDispatcherTest.FakePlayer();
        d.getHandshake().open(p.id, 1L, 1L);
        d.getHandshake().session(p.id).setMode(com.purpurflow.server.session.SessionMode.ENHANCED);

        Delta d1 = new Delta(0); d1.put(1, 10, 1);
        Delta d2 = new Delta(0); d2.put(2, 20, 2);
        d.pushDelta(p, d1);
        d.pushDelta(p, d2);
        d.drain(p, 8); // 排空 egress 队列，使帧真正写出

        assertEquals(2, p.sent.size(), "两次 pushDelta 应产生两帧");
        FrameCodec codec = new FrameCodec();
        Frame f1 = codec.decodeFrame(p.sent.get(0));
        Frame f2 = codec.decodeFrame(p.sent.get(1));
        assertEquals(1L, f1.seq());
        assertEquals(2L, f2.seq());

        // 服务端快照日志里的 seq 应等于帧 seq（S4 修复点）
        assertEquals(f2.seq(), d.getSnapshots().latestSeq(p.id),
                "delta 日志 seq 必须等于承载它的帧 seq");

        long clientAck = f1.seq(); // 客户端只确认第 1 帧
        Delta resumed = d.getSnapshots().deltasAfter(p.id, clientAck);
        assertNotNull(resumed);
        assertTrue(resumed.entries().containsKey(2),
                "RESUME(ack=" + clientAck + ") 应补发 field 2，不能因 seq 偏差漏发");
    }

    /** 构造一条接线了 SnapshotStore + ResumeService 的直发 InboundDispatcher（egress 关闭）。 */
    private static com.purpurflow.server.channel.InboundDispatcher resumeDispatcher() {
        org.bukkit.configuration.file.FileConfiguration c = new org.bukkit.configuration.file.FileConfiguration();
        com.purpurflow.server.config.Config cfg = com.purpurflow.server.config.Config.from(c);
        com.purpurflow.server.session.Handshake hs = new com.purpurflow.server.session.Handshake(cfg);
        com.purpurflow.server.channel.InboundDispatcher d =
                new com.purpurflow.server.channel.InboundDispatcher(hs, null);
        d.configureEgress(true, 16, 1_000_000L, 1000, 16);
        SnapshotStore store = new SnapshotStore(16, 3600);
        d.configureState(1,
                new com.purpurflow.server.session.DefaultResumeService(store, id -> store.latestSeq(id)),
                store);
        return d;
    }

    // ------------------------------------------------------------------
    // 6. 并发压力：共享状态在多线程下不得抛异常 / 越界
    // ------------------------------------------------------------------

    @Test
    void concurrentDedupWindow_isThreadSafeAndBounded() throws Exception {
        DedupWindow w = new DedupWindow(128);
        int threads = 8, per = 5000;
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> err = new AtomicReference<>();
        List<Thread> ts = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int base = t * per;
            Thread th = new Thread(() -> {
                try { start.await(); } catch (InterruptedException e) { return; }
                try {
                    for (int i = 0; i < per; i++) w.isNew(base + i);
                } catch (Throwable e) { err.compareAndSet(null, e); }
            });
            ts.add(th); th.start();
        }
        start.countDown();
        for (Thread th : ts) th.join();
        assertNull(err.get(), "DedupWindow 并发异常: " + err.get());
        assertTrue(w.size() <= 128, "去重窗口超过上界: " + w.size());
    }

    @Test
    void concurrentSharedSessionStore_isThreadSafe() throws Exception {
        SharedSessionStore store = new SharedSessionStore(60_000);
        UUID pid = UUID.randomUUID();
        int threads = 8, per = 2000;
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> err = new AtomicReference<>();
        List<Thread> ts = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int base = t * per;
            Thread th = new Thread(() -> {
                try { start.await(); } catch (InterruptedException e) { return; }
                try {
                    for (int i = 0; i < per; i++) {
                        Delta d = new Delta(base + i);
                        d.put(i % 64, base + i, base + i);
                        store.observe(pid, 1, 1, base + i, d, "backend");
                        if ((i & 31) == 0) store.transfer(pid, "next");
                    }
                } catch (Throwable e) { err.compareAndSet(null, e); }
            });
            ts.add(th); th.start();
        }
        start.countDown();
        for (Thread th : ts) th.join();
        assertNull(err.get(), "SharedSessionStore 并发异常: " + err.get());
    }

    @Test
    void concurrentSnapshotStore_isThreadSafeAndBounded() throws Exception {
        SnapshotStore store = new SnapshotStore(64, 60_000);
        UUID pid = UUID.randomUUID();
        int threads = 8, per = 2000;
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> err = new AtomicReference<>();
        List<Thread> ts = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int base = t * per;
            Thread th = new Thread(() -> {
                try { start.await(); } catch (InterruptedException e) { return; }
                try {
                    for (int i = 0; i < per; i++) {
                        Delta d = new Delta(base + i);
                        d.put(i % 16, i, base + i);
                        store.append(pid, base + i, d);
                    }
                } catch (Throwable e) { err.compareAndSet(null, e); }
            });
            ts.add(th); th.start();
        }
        start.countDown();
        for (Thread th : ts) th.join();
        assertNull(err.get(), "SnapshotStore 并发异常: " + err.get());
        Snapshot snap = store.snapshot(pid);
        assertNotNull(snap);
    }

    // ------------------------------------------------------------------
    // 7. VarInt 边界：负数 int 用 writeVarInt 写 5 字节，读回必须一致
    // ------------------------------------------------------------------

    @Test
    void varIntNegativeBoundariesRoundTrip() {
        int[] vals = {0, 1, 127, 128, 255, 256, Integer.MAX_VALUE, -1, Integer.MIN_VALUE};
        for (int v : vals) {
            ByteBuffer b = ByteBuffer.allocate(8);
            VarInts.writeVarInt(b, v);
            b.flip();
            assertEquals(v, VarInts.readVarInt(b), "varint " + v);
        }
    }

    @Test
    void snapshotLastWriteWinsUnderFuzz() {
        Random rnd = new Random(31337L);
        Snapshot s = new Snapshot();
        for (int i = 0; i < 20000; i++) {
            int key = rnd.nextInt(32);
            long val = rnd.nextLong();
            long ver = rnd.nextInt(1000);
            s.put(key, val, ver);
        }
        // 再按版本升序应用，最终值必须是最高版本
        Delta d = new Delta(0);
        for (int key = 0; key < 32; key++) d.put(key, key + 5000, 9999);
        s.apply(d);
        for (int key = 0; key < 32; key++) {
            assertEquals(key + 5000, s.value(key));
            assertEquals(9999, s.version(key));
        }
    }
}
