package com.purpurflow.client.net;

import com.purpurflow.common.protocol.Frame;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * Fabric 自定义 payload（L0/L1）：承载一帧字节。
 * 1.20.5+ 新网络 API：CustomPacketPayload + StreamCodec + CustomPacketPayload.Type。
 * 1.21.11 采用 Mojang mappings（Identifier.fromNamespaceAndPath）。
 */
public record FlowPayload(byte[] data) implements CustomPacketPayload {

    public static final Identifier ID = Identifier.fromNamespaceAndPath("purpurflow", "main");
    public static final CustomPacketPayload.Type<FlowPayload> TYPE = new CustomPacketPayload.Type<>(ID);

    /**
     * 收发严格对称（修复 R-01）：两端都按"裸字节 + 由包边界界定长度"处理。
     *
     * <p>关键事实：Bukkit 服务端用 {@code sendPluginMessage(channel, byte[])} 发送的是裸字节，
     * vanilla 协议层自动为 plugin-message 的 data 字段加 VarInt 长度前缀；Fabric 客户端的
     * {@code StreamCodec} 收到的是已剥离该前缀的 data 区。因此解码必须读"全部剩余字节"
     * （{@code readBytes(readableBytes())}），而绝不能用 {@code readByteArray()}——后者会把
     * 帧的前 1~5 字节误当作长度前缀，造成握手首帧即被破坏。C2S 方向同理：{@code writeBytes}
     * 裸写，服务端按裸字节解析。
     */
    public static final StreamCodec<RegistryFriendlyByteBuf, FlowPayload> CODEC =
            StreamCodec.of(
                    (buf, payload) -> buf.writeBytes(payload.data),
                    buf -> {
                        byte[] data = new byte[buf.readableBytes()];
                        buf.readBytes(data);
                        return new FlowPayload(data);
                    }
            );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
