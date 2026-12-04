package net.minecraft.network;

/**
 * 编译/测试用最小桩：模拟 Netty ByteBuf 的读写语义。
 * 真实 1.21.11 的 RegistryFriendlyByteBuf 继承 ByteBuf，具备 readBytes/readableBytes/writeBytes。
 * 这里用可增长的字节数组实现一个读写游标，使 FlowPayload.CODEC 的收发对称可被单元测试验证。
 */
public class RegistryFriendlyByteBuf {
    private byte[] buf = new byte[0];
    private int readerIndex = 0;
    private int writerIndex = 0;

    private void ensureWritable(int extra) {
        int need = writerIndex + extra;
        if (need <= buf.length) return;
        int cap = Math.max(Math.max(buf.length * 2, 16), need);
        buf = java.util.Arrays.copyOf(buf, cap);
    }

    /** Netty ByteBuf.writeBytes(byte[])：裸写，无长度前缀。 */
    public RegistryFriendlyByteBuf writeBytes(byte[] src) {
        ensureWritable(src.length);
        System.arraycopy(src, 0, buf, writerIndex, src.length);
        writerIndex += src.length;
        return this;
    }

    /** Netty ByteBuf.readableBytes()：剩余可读字节数。 */
    public int readableBytes() { return writerIndex - readerIndex; }

    /** Netty ByteBuf.readBytes(byte[])：读满目标数组，不足抛异常（与真实 ByteBuf 一致）。 */
    public RegistryFriendlyByteBuf readBytes(byte[] dst) {
        if (dst.length > readableBytes()) throw new IndexOutOfBoundsException("not enough readable bytes");
        System.arraycopy(buf, readerIndex, dst, 0, dst.length);
        readerIndex += dst.length;
        return this;
    }

    /** FriendlyByteBuf.readByteArray()：读 VarInt 长度前缀 + 该长度字节（保留以兼容旧调用）。 */
    public byte[] readByteArray() {
        int len = 0, shift = 0, b;
        do {
            b = buf[readerIndex++] & 0xFF;
            len |= (b & 0x7F) << shift;
            shift += 7;
        } while ((b & 0x80) != 0 && shift < 35);
        byte[] out = new byte[len];
        readBytes(out);
        return out;
    }

    /** FriendlyByteBuf.writeByteArray(byte[])：写 VarInt 长度前缀 + 字节。 */
    public RegistryFriendlyByteBuf writeByteArray(byte[] src) {
        int len = src.length;
        do {
            int part = len & 0x7F;
            len >>>= 7;
            ensureWritable(1);
            buf[writerIndex++] = (byte) (part | (len != 0 ? 0x80 : 0));
        } while (len != 0);
        return writeBytes(src);
    }

    /** 测试辅助：返回已写入的全部字节。 */
    public byte[] snapshot() { return java.util.Arrays.copyOf(buf, writerIndex); }
}
