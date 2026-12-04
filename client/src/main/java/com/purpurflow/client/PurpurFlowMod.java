package com.purpurflow.client;

import com.purpurflow.client.compat.VanillaFallback;
import com.purpurflow.client.net.Outbound;
import com.purpurflow.client.net.PayloadRegistrations;
import com.purpurflow.client.session.AckReporter;
import com.purpurflow.client.session.Inbound;
import com.purpurflow.client.session.LocalMirror;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

/** Fabric Mod 入口（client 端）。注册 payload、收发、维护本地镜像与降级状态。 */
public final class PurpurFlowMod implements ClientModInitializer {
    private final VanillaFallback fallback = new VanillaFallback();
    private final AckReporter ack = new AckReporter();
    private final LocalMirror mirror = new LocalMirror(256);
    private final Outbound outbound = new Outbound(ack);

    @Override
    public void onInitializeClient() {
        PayloadRegistrations.register();
        // 入站注册在 play 阶段（configuration 阶段不做增强流，规避登录时序坑）
        ClientPlayNetworking.registerGlobalReceiver(
                com.purpurflow.client.net.FlowPayload.TYPE,
                (payload, context) -> {
                    // handler 在主线程；只做轻量分发
                    new Inbound(mirror, ack, fallback, outbound).handle(payload);
                });

        // 修复 P0：真正注册 JOIN/DISCONNECT 事件钩子。
        // 旧实现 onJoin()/onDisconnect() 无任何调用点，客户端永不发 HELLO，握手无从发起。
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> onJoin());
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> onDisconnect());
    }

    /** 连接建立后由 PlayConnectionEvents.JOIN 调用，发起握手（H5）。 */
    public void onJoin() {
        // 每条连接重置本地会话状态；vanilla 标记清除以便重新协商
        fallback.reset();
        ack.reset(-1);
        outbound.hello(1, 32 * 1024);
    }

    /** 断线时保留本地镜像以便 RESUME，重置 vanilla 标记；重连在 JOIN 中发起。 */
    public void onDisconnect() {
        // 保留 mirror/ack 供下次 JOIN 走 RESUME 恢复（H4）；仅清除降级标记
        fallback.reset();
    }

    // 供测试/上层访问内部状态
    public VanillaFallback fallback() { return fallback; }
    public LocalMirror mirror() { return mirror; }
    public Outbound outbound() { return outbound; }
}
