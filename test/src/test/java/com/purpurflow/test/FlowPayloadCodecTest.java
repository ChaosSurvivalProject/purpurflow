package com.purpurflow.test;

import com.purpurflow.client.net.FlowPayload;
import net.minecraft.network.RegistryFriendlyByteBuf;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R-01 修复回归：FlowPayload.CODEC 收发必须严格对称。
 * 修复前编码 writeBytes（裸字节）、解码 readByteArray（VarInt 长度前缀），
 * 首字节会被误当长度 → 往返必然损坏。本测试锁定对称语义。
 */
class FlowPayloadCodecTest {

    @Test
    void codecRoundTripRawBytes() {
        byte[] data = new byte[]{0x50, 0x46, 0x01, 0x00, 0x00, 0x00, 0x00, 0x01, 0x01, 0x00, 0x05};
        FlowPayload src = new FlowPayload(data);

        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf();
        FlowPayload.CODEC.encode(buf, src);
        byte[] wire = buf.snapshot();

        // 裸字节写：线上字节应与 data 完全一致（无长度前缀）
        assertArrayEquals(data, wire, "编码必须是裸字节，无长度前缀");

        RegistryFriendlyByteBuf in = new RegistryFriendlyByteBuf();
        in.writeBytes(wire); // 模拟把收到的字节填入读缓冲
        FlowPayload decoded = FlowPayload.CODEC.decode(in);
        assertArrayEquals(data, decoded.data(), "收发对称：解码须完整还原原始帧字节");
    }

    @Test
    void codecRoundTripLargeFrame() {
        byte[] data = new byte[4096];
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i & 0xFF);
        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf();
        FlowPayload.CODEC.encode(buf, new FlowPayload(data));
        RegistryFriendlyByteBuf in = new RegistryFriendlyByteBuf();
        in.writeBytes(buf.snapshot());
        assertArrayEquals(data, FlowPayload.CODEC.decode(in).data());
    }
}
