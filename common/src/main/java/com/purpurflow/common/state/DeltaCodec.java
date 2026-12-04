package com.purpurflow.common.state;

import com.purpurflow.common.protocol.FrameException;
import com.purpurflow.common.protocol.VarInts;

import java.nio.ByteBuffer;

/**
 * Delta 载荷编解码（L3）：把 {@link Delta} 序列化为紧凑二进制，供 FULL_SNAPSHOT / DELTA 消息承载。
 *
 * <p>线格式（全部无符号 varint / varlong，ZigZag 编码有符号 value）：
 * <pre>
 *   baseSeq : varlong
 *   count   : varint
 *   repeat count times:
 *     key     : varint  (字段 id)
 *     value   : varlong(zigzag)
 *     version : varlong (单调递增，last-write-wins)
 * </pre>
 *
 * <p>零 MC 依赖、纯字节操作，双端共享同一实现，保证服务端写入与客户端读取严格对称。
 * 这也是修复"客户端 Inbound 用空 Delta 丢弃 payload"缺陷的关键：现在载荷可被真正解码并应用到本地镜像。
 */
public final class DeltaCodec {
    private DeltaCodec() {}

    /** 把 delta 编码为字节。容量按真实 var 长度精确预计算，避免 BufferOverflow。 */
    public static byte[] encode(Delta delta) {
        long cap = 10L + VarInts.sizeOfVarInt(delta.entries().size()); // baseSeq(varlong≤10) + count
        for (var e : delta.entries().entrySet()) {
            cap += VarInts.sizeOfVarInt(e.getKey());
            cap += varLongSize(VarInts.zigZagEncode(e.getValue().value()));
            cap += varLongSize(e.getValue().version());
        }
        if (cap > Integer.MAX_VALUE) throw new FrameException("delta 载荷过大");
        ByteBuffer buf = ByteBuffer.allocate((int) cap);
        VarInts.writeVarLong(buf, delta.baseSeq());
        VarInts.writeVarInt(buf, delta.entries().size());
        for (var e : delta.entries().entrySet()) {
            VarInts.writeVarInt(buf, e.getKey());
            VarInts.writeVarLong(buf, VarInts.zigZagEncode(e.getValue().value()));
            VarInts.writeVarLong(buf, e.getValue().version());
        }
        return java.util.Arrays.copyOf(buf.array(), buf.position());
    }

    /** 从字节解码 delta；任何越界/非法长度都抛 {@link FrameException}，由上层计入安全计数后丢弃。 */
    public static Delta decode(byte[] bytes) {
        if (bytes == null || bytes.length < 2) throw new FrameException("delta 载荷过短");
        // 修复 S2：恶意/截断载荷不得泄漏 BufferUnderflowException；非法字段 id（DirtyBitmap
        // 仅支持 0..63）不得泄漏 IllegalArgumentException（BitPacker.set 抛）。全部收敛为
        // FrameException，由调用方计入安全计数后静默丢弃（H5 安全边界）。
        try {
            return decode0(bytes);
        } catch (FrameException e) {
            throw e;
        } catch (java.nio.BufferUnderflowException | IllegalArgumentException e) {
            throw new FrameException("delta 载荷越界或字段非法", e);
        }
    }

    private static Delta decode0(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        long baseSeq = VarInts.readVarLong(buf);
        int count = VarInts.readVarInt(buf);
        if (count < 0 || count > 0xFFFF) throw new FrameException("delta 条目数非法: " + count);
        Delta d = new Delta(baseSeq);
        for (int i = 0; i < count; i++) {
            int key = VarInts.readVarInt(buf);
            if (key < 0 || key >= 64) throw new FrameException("delta 字段 id 越界: " + key);
            long value = VarInts.zigZagDecode(VarInts.readVarLong(buf));
            long version = VarInts.readVarLong(buf);
            d.put(key, value, version);
        }
        if (buf.hasRemaining()) throw new FrameException("delta 载荷尾部有多余字节");
        return d;
    }

    private static int varLongSize(long value) {
        int n = 1;
        while ((value & ~0x7FL) != 0) { n++; value >>>= 7; }
        return n;
    }
}
