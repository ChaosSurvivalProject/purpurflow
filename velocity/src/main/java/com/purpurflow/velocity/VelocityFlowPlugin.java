package com.purpurflow.velocity;

import com.purpurflow.common.protocol.Flags;
import com.purpurflow.common.protocol.Frame;
import com.purpurflow.common.protocol.FrameCodec;
import com.purpurflow.common.protocol.FrameException;
import com.purpurflow.common.protocol.FrameType;
import com.purpurflow.common.protocol.Message;
import com.purpurflow.common.state.DeltaCodec;
import com.purpurflow.velocity.state.SharedSessionStore;
import com.velocitypowered.api.event.EventHandler;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import org.slf4j.Logger;

import javax.inject.Inject;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * VC（Velocity 群组服）架构配套代理插件。
 *
 * <p>解决审计发现的 VC 致命缺陷：状态原存于每后端 JVM，切服即丢失；epoch 用 UUID 位为常数。
 * 本插件在代理层：
 * <ol>
 *   <li>显式注册并转发 {@code purpurflow:main}（否则 Velocity 默认不转发自定义通道）；</li>
 *   <li>监听插件消息，把 DELTA/ACK 汇入代理侧 {@link SharedSessionStore}，epoch 由代理单调分配；</li>
 *   <li>玩家切服时向客户端注入 {@code FULL_SNAPSHOT}，使其本地镜像在新后端立即可用（H4）；</li>
 *   <li>断线/TTL 回收，防止内存泄漏。</li>
 * </ol>
 *
 * <p>设计取舍：Velocity 公共 API 不允许向后端任意注入 plugin message，但允许 {@code Player.sendPluginMessage}
 * 向客户端发包。因此切服补偿采用"代理向客户端下发全量快照"路径——客户端的本地镜像在切服后立即正确，
 * 新后端按正常 HELLO 握手建立自己的会话。若需后端侧也能增量补偿，生产环境可把
 * {@link SharedSessionStore} 换成 Redis 共享实现供各后端读取（扩展点，见类注释）。
 *
 * <p>转发策略默认 allowed（不破坏 vanilla/H2）；代理只"旁路观察 + 切服注入"，不改变正常帧流。
 */
@Plugin(id = "purpurflow", name = "PurpurFlow VC", version = "0.1.0-maint2",
        description = "PurpurFlow 群组服(VC)代理配套：跨后端共享状态与单调 epoch，保证 H4 重连补偿",
        authors = "ChaosSurvivalProject", url = "https://github.com/ChaosSurvivalProject/purpurflow")
public final class VelocityFlowPlugin {
    public static final ChannelIdentifier CHANNEL =
            MinecraftChannelIdentifier.create("purpurflow", "main");

    private final ProxyServer server;
    private final Logger logger;
    private final FrameCodec codec = new FrameCodec();
    private final SharedSessionStore store = new SharedSessionStore(300_000L); // 5 min TTL

    @Inject
    public VelocityFlowPlugin(ProxyServer server, Logger logger) {
        this.server = server;
        this.logger = logger;
    }

    /** Velocity 在代理初始化时调用（插件入口约定）。 */
    public void onProxyInitialization() {
        server.getChannelRegistrar().register(CHANNEL);
        server.getEventManager().register(this, PluginMessageEvent.class, new FlowMessageListener());
        server.getEventManager().register(this, ServerConnectedEvent.class, new TransferListener());
        server.getScheduler().buildTask(this, store::evictExpired)
                .repeat(30, TimeUnit.SECONDS).schedule();
        logger.info("[PurpurFlow-VC] 已注册通道 {}，共享状态存储已启用", CHANNEL.getId());
    }

    public SharedSessionStore store() { return store; }

    /** 旁路观察 purpurflow:main 帧，把状态增量与 ACK 汇入共享存储。 */
    private final class FlowMessageListener implements EventHandler<PluginMessageEvent> {
        @Override
        public void execute(PluginMessageEvent event) {
            if (!event.getIdentifier().equals(CHANNEL)) return;
            event.setResult(PluginMessageEvent.ForwardResult.forward()); // 默认继续转发（H2）
            byte[] data = event.getData();
            if (data.length < 8) return;
            Frame frame;
            try {
                frame = codec.decodeFrame(data);
            } catch (FrameException e) {
                return; // 非本工程帧/损坏帧，忽略
            }
            // 仅关联到玩家来源的帧
            if (!(event.getSource() instanceof Player player)) return;
            UUID pid = player.getUniqueId();
            String backend = player.getCurrentServer()
                    .map(cs -> cs.getServerInfo().getName()).orElse("unknown");
            for (Message m : frame.messages()) {
                if (m.type() == FrameType.DELTA || m.type() == FrameType.FULL_SNAPSHOT) {
                    try {
                        store.observe(pid, frame.session(), frame.seq(), frame.ack(),
                                DeltaCodec.decode(m.payload()), backend);
                    } catch (FrameException ignored) { /* 载荷损坏，忽略 */ }
                } else if (m.type() == FrameType.HEARTBEAT) {
                    store.observeAck(pid, frame.ack());
                }
            }
        }
    }

    /** 切服/重连：分配新 epoch，并向客户端下发全量快照，保证状态连续（H4）。 */
    private final class TransferListener implements EventHandler<ServerConnectedEvent> {
        @Override
        public void execute(ServerConnectedEvent event) {
            Player player = event.getPlayer();
            UUID pid = player.getUniqueId();
            String target = event.getServer().getServerInfo().getName();
            SharedSessionStore.TransferContext ctx = store.transfer(pid, target);
            if (!ctx.hasState()) return; // 无历史状态，新后端走正常 HELLO 握手

            // 代理直接向客户端下发 FULL_SNAPSHOT：客户端 Inbound 会清空旧镜像并重建（H4）。
            byte[] payload = DeltaCodec.encode(store.fullSnapshot(pid));
            Frame frame = Frame.data(ctx.sessionId(), 0L, ctx.ackSeq(), 1,
                    Flags.RELIABLE_ORDERED | Flags.PRI_STATE,
                    List.of(new Message(FrameType.FULL_SNAPSHOT, payload)));
            player.sendPluginMessage(CHANNEL, codec.encode(frame));
            logger.info("[PurpurFlow-VC] 玩家 {} 切服至 {}，下发全量快照(epoch={}, ackSeq={})",
                    player.getUsername(), target, ctx.epoch(), ctx.ackSeq());
        }
    }

    /** 断线：保留短期状态供快速重连（TTL 到期自动淘汰），不主动删除。 */
    @Subscribe(order = PostOrder.LAST)
    public void onDisconnect(DisconnectEvent event) {
        logger.debug("[PurpurFlow-VC] 玩家 {} 断线，状态保留至 TTL 到期",
                event.getPlayer().getUsername());
    }
}
