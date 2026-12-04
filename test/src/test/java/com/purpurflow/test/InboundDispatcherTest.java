package com.purpurflow.test;

import com.purpurflow.common.control.Capability;
import com.purpurflow.common.control.ControlFrame;
import com.purpurflow.common.control.Hello;
import com.purpurflow.common.protocol.Frame;
import com.purpurflow.common.protocol.FrameCodec;
import com.purpurflow.common.protocol.FrameType;
import com.purpurflow.common.protocol.Message;
import com.purpurflow.server.channel.ChannelRegistrar;
import com.purpurflow.server.channel.InboundDispatcher;
import com.purpurflow.server.config.Config;
import com.purpurflow.server.session.Handshake;
import com.purpurflow.server.session.SessionMode;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 端到端入站分发验证：模拟客户端发 HELLO 帧 → InboundDispatcher 解码 → 协商 →
 * 经 H3 出站编排写出 HELLO_ACK。锁定"控制帧使用真实 session/seq（不再写死 0）"与
 * "HELLO_ACK 真正写回"两条关键链路——这是纯逻辑桩测试无法覆盖、实机探测又受协议库干扰的部分。
 */
class InboundDispatcherTest {

    static final class FakePlayer implements Player {
        final UUID id = UUID.randomUUID();
        final List<byte[]> sent = new ArrayList<>();
        @Override public UUID getUniqueId() { return id; }
        @Override public void sendPluginMessage(Object source, String channel, byte[] message) {
            assertEquals(ChannelRegistrar.CHANNEL, channel);
            sent.add(message.clone());
        }
    }

    private static Handshake newHandshake() {
        FileConfiguration c = new FileConfiguration(); // stub 全部返回默认
        return new Handshake(Config.from(c));
    }

    private static byte[] helloWire(long session) {
        Capability cap = new Capability(1, 1,
                Capability.FEATURE_ZIGZAG | Capability.FEATURE_DICT | Capability.FEATURE_DELTA, 32768);
        Frame f = Frame.data(session, 5L, 0L, 1,
                com.purpurflow.common.protocol.Flags.RELIABLE_ORDERED
                        | com.purpurflow.common.protocol.Flags.PRI_CONTROL,
                List.of(new Message(FrameType.HELLO, ControlFrame.encodeHello(new Hello(cap)))));
        return new FrameCodec().encode(f);
    }

    @Test
    void helloProducesHelloAckWithRealSessionAndSeq() {
        Handshake hs = newHandshake();
        InboundDispatcher d = new InboundDispatcher(hs, null);
        // 用直发回滚路径（egressEnabled=false）验证写回，避免依赖定时 drain
        d.configureEgress(false, 16, 1_000_000L, 100, 16);

        FakePlayer p = new FakePlayer();
        hs.open(p.id, 999L, 1L); // 会话 sessionId=999
        d.onPluginMessageReceived(ChannelRegistrar.CHANNEL, p, helloWire(123L));

        assertEquals(1, p.sent.size(), "HELLO 后必须写回一帧");
        Frame ack = new FrameCodec().decodeFrame(p.sent.get(0));
        assertEquals(FrameType.HELLO_ACK, ack.messages().get(0).type());
        assertEquals(999L, ack.session(), "HELLO_ACK 必须用真实 sessionId，不是写死 0");
        assertTrue(ack.seq() > 0, "HELLO_ACK 必须带真实 seq，不是写死 0");
        assertEquals(SessionMode.ENHANCED, hs.session(p.id).mode());
    }

    @Test
    void vanillaSessionIgnoresEnhancedFrames() {
        Handshake hs = newHandshake();
        InboundDispatcher d = new InboundDispatcher(hs, null);
        d.configureEgress(false, 16, 1_000_000L, 100, 16);
        FakePlayer p = new FakePlayer();
        hs.open(p.id, 1L, 1L);
        hs.session(p.id).setMode(SessionMode.VANILLA);
        d.onPluginMessageReceived(ChannelRegistrar.CHANNEL, p, helloWire(1L));
        assertEquals(0, p.sent.size(), "VANILLA 会话不得写回增强帧（H2）");
    }
}
