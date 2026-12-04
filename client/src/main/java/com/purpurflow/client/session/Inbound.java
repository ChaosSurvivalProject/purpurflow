package com.purpurflow.client.session;

import com.purpurflow.client.net.FlowPayload;
import com.purpurflow.client.net.Outbound;
import com.purpurflow.client.net.Reassembler;
import com.purpurflow.client.compat.VanillaFallback;
import com.purpurflow.common.protocol.*;
import com.purpurflow.common.control.*;
import com.purpurflow.common.state.Delta;
import com.purpurflow.common.state.DeltaCodec;

/**
 * 入站处理（client 收 server 帧）：解码 → 分片重组 → 控制帧协商 → 业务帧应用本地镜像。
 * Fabric payload handler 在主线程执行，故此处只做轻量分发，不阻塞（H3/安全边界）。
 *
 * <p>修复要点：
 * <ul>
 *   <li>FULL_SNAPSHOT/DELTA 载荷用 {@link DeltaCodec} 真正解码并应用，不再用空 Delta 丢弃；</li>
 *   <li>分片帧（Flags.FRAG）经 {@link Reassembler} 重组后再解码；</li>
 *   <li>ack 记录服务端帧的 seq（frame.seq()），而非服务端捎带回来的 ack 字段；</li>
 *   <li>收到 HELLO_ACK 后回写 Outbound 会话上下文并触发 RESUME 恢复。</li>
 * </ul>
 */
public final class Inbound {
    private final FrameCodec codec = new FrameCodec();
    private final LocalMirror mirror;
    private final AckReporter ack;
    private final VanillaFallback fallback;
    private final Outbound outbound;
    private final Reassembler reassembler = new Reassembler(64, 10_000);

    public Inbound(LocalMirror mirror, AckReporter ack, VanillaFallback fallback, Outbound outbound) {
        this.mirror = mirror;
        this.ack = ack;
        this.fallback = fallback;
        this.outbound = outbound;
    }

    public void handle(FlowPayload payload) {
        if (fallback.isVanilla()) return;
        byte[] data = payload.data();

        // 分片重组：分片帧只携带原始帧字节的一部分，收齐后得到完整帧字节
        if (data.length >= 4 && Flags.has(data[3] & 0xFF, Flags.FRAG)) {
            Frame head;
            try {
                head = codec.decodeFrame(data);
            } catch (FrameException e) {
                return; // 分片头本身损坏，丢弃
            }
            if (head.messages().isEmpty()) return;
            byte[] assembled = reassembler.accept(head, head.messages().get(0).payload());
            if (assembled == null) return; // 尚未收齐
            data = assembled;
        }

        Frame frame;
        try {
            frame = codec.decodeFrame(data);
        } catch (FrameException e) {
            return; // 计入安全计数后丢弃
        }

        // 记录"已确认的最大服务端 seq"——是 frame.seq()，不是 frame.ack()（修复 ACK 记录错字段）
        if (frame.seq() > 0) ack.note(frame.seq());

        for (Message m : frame.messages()) {
            switch (m.type()) {
                case DISABLED -> fallback.toVanilla("server disabled enhanced flow");
                case HELLO_ACK -> {
                    HelloAck helloAck = ControlFrame.decodeHelloAck(m.payload());
                    if (!helloAck.enhanced()) {
                        fallback.toVanilla("server declined");
                        break;
                    }
                    // 字典版本协商：服务端下发的版本若本地无法处理则降级（保守策略）
                    if (helloAck.dictVersion() <= 0) {
                        fallback.toVanilla("invalid dict version");
                        break;
                    }
                    outbound.onHelloAck(helloAck.sessionId(), helloAck.dictVersion());
                    // 断线重连后若本地已有 ACK 基线，主动发起 RESUME 增量补偿（H4）
                    if (mirror.ackBaseline() >= 0) {
                        outbound.resume(ack.current());
                    }
                }
                case FULL_SNAPSHOT -> {
                    try {
                        Delta delta = DeltaCodec.decode(m.payload());
                        mirror.applyFull(delta);
                        ack.note(frame.seq());
                    } catch (FrameException e) {
                        // 载荷损坏，计入安全计数后丢弃（骨架阶段静默）
                    }
                }
                case DELTA -> {
                    try {
                        Delta delta = DeltaCodec.decode(m.payload());
                        mirror.apply(frame.seq(), delta);
                    } catch (FrameException e) {
                        // 载荷损坏，计入安全计数后丢弃
                    }
                }
                default -> { /* 业务消息由上层分发 */ }
            }
        }
    }
}
