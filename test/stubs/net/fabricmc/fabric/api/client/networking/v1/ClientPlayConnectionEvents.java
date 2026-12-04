package net.fabricmc.fabric.api.client.networking.v1;

/** 编译用最小桩：对应真实 Fabric API 的 ClientPlayConnectionEvents。 */
public final class ClientPlayConnectionEvents {
    private ClientPlayConnectionEvents() {}

    @FunctionalInterface
    public interface JoinListener {
        void onPlayReady(Object handler, Object sender, Object client);
    }

    @FunctionalInterface
    public interface DisconnectListener {
        void onPlayDisconnect(Object handler, Object client);
    }

    /** 最小事件容器，测试桩的 register 为 no-op。 */
    public static final class Event<T> {
        public void register(T listener) { /* no-op in stub */ }
    }

    public static final Event<JoinListener> JOIN = new Event<>();
    public static final Event<DisconnectListener> DISCONNECT = new Event<>();
}
