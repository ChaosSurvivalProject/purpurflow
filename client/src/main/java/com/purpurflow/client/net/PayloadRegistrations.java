package com.purpurflow.client.net;

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;

/**
 * Payload 注册（L0）：双端都要注册，S2C 用 playS2C，C2S 用 playC2S。
 * 1.21.11 提供 registerLarge 官方分包 API：超过 vanilla 1 MiB 下行限的大帧可分包。
 * 上行仅 32 KiB，不做 large 注册，靠自研分片（见 Fragmenter/Reassembler 语义）。
 */
public final class PayloadRegistrations {
    private PayloadRegistrations() {}

    /** 与服务端 security.max-frame-bytes 保持一致，避免声明超过服务端可接受上限。 */
    public static final int MAX_FRAME_BYTES = 1_048_576; // 1 MiB，与 purpurflow.yml 一致

    public static void register() {
        // 下行：普通注册。帧大小受 HELLO_ACK.serverMaxChunk 协商限制（≤1 MiB，vanilla 下行上限内），
        // 不使用 registerLarge(4MB)——那会声明一个服务端根本不会发送的 4 MiB 上限，属误导性配置（修复 R-14）。
        PayloadTypeRegistry.playS2C().register(FlowPayload.TYPE, FlowPayload.CODEC);
        // 上行：普通注册，受 32 KiB 限制，大帧由业务侧分片（Fragmenter/Reassembler）
        PayloadTypeRegistry.playC2S().register(FlowPayload.TYPE, FlowPayload.CODEC);
    }
}
