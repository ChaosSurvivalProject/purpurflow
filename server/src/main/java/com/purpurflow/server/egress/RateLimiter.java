package com.purpurflow.server.egress;

/** 每玩家速率限制（H3）：每秒字节数与包数双配额，基于简单令牌桶。 */
public final class RateLimiter {
    private final long maxBytesPerSec;
    private final int maxPacketsPerSec;
    private long windowStartMs;
    private long bytesUsed;
    private int packetsUsed;

    public RateLimiter(long maxBytesPerSec, int maxPacketsPerSec) {
        this.maxBytesPerSec = maxBytesPerSec;
        this.maxPacketsPerSec = maxPacketsPerSec;
        this.windowStartMs = System.currentTimeMillis();
    }

    /**
     * 尝试消费一次发送配额；失败则由调用方丢弃/合并。
     *
     * <p>修复 S5：单帧字节数大于整秒配额时（如 1MiB 帧 vs 256KiB/s），旧逻辑永远返回 false，
     * EgressPipeline.drain 反复把它放回队首并 break，导致该帧及其后所有帧永久饿死。
     * 现在对"单帧即超过整秒预算"的情况按满额扣费并放行一次（clamp charge 到预算上限），
     * 既避免死锁，又不突破"每秒至多放行一帧超大帧"的上界。正常帧仍按真实字节计费。
     */
    public synchronized boolean tryAcquire(int bytes) {
        long now = System.currentTimeMillis();
        if (now - windowStartMs >= 1000) {
            windowStartMs = now;
            bytesUsed = 0;
            packetsUsed = 0;
        }
        int charge = bytes;
        if (charge > maxBytesPerSec) {
            // 单帧超过整秒预算：本窗口已被它独占，放行这一帧并记满额，后续帧本窗口内被限。
            if (bytesUsed >= maxBytesPerSec) return false;
            bytesUsed = maxBytesPerSec;
            packetsUsed += 1;
            return true;
        }
        if (bytesUsed + charge > maxBytesPerSec || packetsUsed + 1 > maxPacketsPerSec) {
            return false;
        }
        bytesUsed += charge;
        packetsUsed += 1;
        return true;
    }
}
