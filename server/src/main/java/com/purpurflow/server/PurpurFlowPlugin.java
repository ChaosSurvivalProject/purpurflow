package com.purpurflow.server;

import com.purpurflow.common.protocol.FrameCodec;
import com.purpurflow.server.channel.ChannelRegistrar;
import com.purpurflow.server.channel.InboundDispatcher;
import com.purpurflow.server.config.Config;
import com.purpurflow.server.session.DefaultResumeService;
import com.purpurflow.server.session.Handshake;
import com.purpurflow.server.session.ResumeService;
import com.purpurflow.server.session.SnapshotStore;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * PurpurFlow 插件入口。
 * 完全使用官方 API（Messenger / plugin messaging），不碰 NMS，零额外端口（H1）。
 */
public final class PurpurFlowPlugin extends JavaPlugin {
    private Config config;
    private FrameCodec codec;
    private Handshake handshake;
    private SnapshotStore snapshots;
    private ResumeService resumeService;
    private ChannelRegistrar channels;
    private InboundDispatcher dispatcher;
    private BukkitTask tickTask;

    // 单调递增的会话代际计数器（H4）：旧实现用 UUID 高位当 epoch，是常数，
    // 无法区分同一玩家的多次会话，导致跨代 RESUME 判定错误。
    private final java.util.concurrent.atomic.AtomicLong epochCounter = new java.util.concurrent.atomic.AtomicLong();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        config = Config.from(getConfig());
        codec = new FrameCodec();
        codec.setLimits(config.maxFrameBytes, config.maxFrameBytes);
        snapshots = new SnapshotStore(config.resumeSeqLogLength, config.resumeSnapshotTtlSec);
        resumeService = new DefaultResumeService(snapshots, id -> snapshots.latestSeq(id));
        handshake = new Handshake(config);

        channels = new ChannelRegistrar(this);
        dispatcher = new InboundDispatcher(handshake, this);
        dispatcher.configureEgress(config.enabled, config.maxQueuePerPlayer,
                config.limitBytesPerSec, config.limitPacketsPerSec, config.highWatermark);
        dispatcher.configureState(config.dictionaryVersion, resumeService, snapshots);
        channels.register(config.enabled, dispatcher);

        getServer().getPluginManager().registerEvents(new SessionLifecycleListener(), this);
        // 握手超时巡检 + 快照 TTL 清理 + 出站队列排空（H3/H4/H5）
        tickTask = getServer().getScheduler().runTaskTimer(this, this::periodicTick, 20L, 20L);

        if (!config.enabled) {
            getLogger().info("PurpurFlow 已禁用（enabled=false），行为与原版一致。");
            return;
        }
        if (config.packetEventsEnabled) {
            getLogger().warning("可选 PacketEvents 层已开启：请确认 1.21.11 适配与维护状态。");
        }
        getLogger().info("PurpurFlow 已启用，通道=" + ChannelRegistrar.CHANNEL);
    }

    @Override
    public void onDisable() {
        // 修复：取消定时任务、注销通道、清理所有会话与出站队列，避免重载后任务泄漏/Map 残留
        if (tickTask != null) { tickTask.cancel(); tickTask = null; }
        if (channels != null) channels.unregister();
        if (handshake != null) handshake.closeAll();
    }

    /** 玩家进入/离开时维护会话生命周期（H4/H5）。 */
    private final class SessionLifecycleListener implements Listener {
        @EventHandler
        public void onJoin(PlayerJoinEvent e) {
            if (!config.enabled) return;
            Player p = e.getPlayer();
            long sessionId = System.currentTimeMillis() + epochCounter.getAndIncrement();
            // epoch 单调递增，重连可据此判定代际（H4），不再用常数 UUID 位
            long epoch = epochCounter.get();
            handshake.open(p.getUniqueId(), sessionId, epoch);
        }

        @EventHandler
        public void onQuit(PlayerQuitEvent e) {
            java.util.UUID id = e.getPlayer().getUniqueId();
            handshake.close(id);
            if (dispatcher != null) dispatcher.removePlayer(id);
        }
    }

    /** 定时：握手超时降级 + 快照 TTL 清理 + 排空各玩家出站队列（H3/H4/H5）。 */
    private void periodicTick() {
        if (handshake != null) handshake.expireAll();
        if (snapshots != null) snapshots.evictExpired();
        if (dispatcher != null && dispatcher.egressEnabled()) {
            for (Player p : org.bukkit.Bukkit.getOnlinePlayers()) {
                dispatcher.drain(p, 32);
            }
        }
    }

    // ---- 供业务侧调用的对外 API ----

    public Config config() { return config; }
    public FrameCodec codec() { return codec; }
    public Handshake handshake() { return handshake; }
    public SnapshotStore snapshots() { return snapshots; }
    public InboundDispatcher dispatcher() { return dispatcher; }
}
