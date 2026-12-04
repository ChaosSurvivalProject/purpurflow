package com.purpurflow.client.net;

import com.purpurflow.client.session.AckReporter;
import com.purpurflow.common.control.ControlFrame;
import com.purpurflow.common.control.Hello;
import com.purpurflow.common.control.Capability;
import com.purpurflow.common.control.Resume;
import com.purpurflow.common.protocol.*;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

import java.util.List;

/**
 * 出站（client → server）：HELLO 握手、RESUME 恢复、ack 捎带、能力探测后发送（H2/H4/H5）。
 *
 * <p>修复要点：
 * <ul>
 *   <li>每条上行帧都捎带 {@link AckReporter#current()}（客户端已确认的最大服务端 seq），不再写死 ack=0；</li>
 *   <li>session/seq 使用真实协商值与本地递增序号，不再写死 0；</li>
 *   <li>新增 {@link #resume(long, long, long)}，断线重连走 RESUME 而非直接降级。</li>
 * </ul>
 */
public final class Outbound {
    private final FrameCodec codec = new FrameCodec();
    private final SeqTrackerLocal seq = new SeqTrackerLocal();
    private final AckReporter ack;

    private volatile int dictVersion = 1;
    private volatile long sessionId = 0;   // HELLO_ACK 下发后写入
    private volatile long epoch = 0;        // 由服务端 sessionId 派生，重连代际

    private static final class SeqTrackerLocal {
        private long v;
        long next() { return v++; }
    }

    public Outbound(AckReporter ack) { this.ack = ack; }

    /** 发送 HELLO（上行极简，远小于 32 KiB）。 */
    public void hello(int dictVersion, int localMaxChunk) {
        this.dictVersion = dictVersion;
        Capability cap = new Capability(1, dictVersion,
                Capability.FEATURE_ZIGZAG | Capability.FEATURE_DICT | Capability.FEATURE_DELTA,
                localMaxChunk);
        sendControl(FrameType.HELLO, ControlFrame.encodeHello(new Hello(cap)));
    }

    /** 收到 HELLO_ACK 后确立会话上下文，供后续帧捎带真实 session/字典版本。 */
    public void onHelloAck(long serverSessionId, int serverDictVersion) {
        this.sessionId = serverSessionId;
        this.dictVersion = serverDictVersion;
        this.epoch = serverSessionId; // 服务端分配的会话代际
    }

    /** 断线重连：发送 RESUME(sessionId, epoch, ackSeq) 请求增量补偿（H4）。 */
    public void resume(long ackSeq) {
        sendControl(FrameType.RESUME, ControlFrame.encodeResume(new Resume(sessionId, epoch, ackSeq)));
    }

    /** 上行控制帧：session/seq/ack/dictVer 均为真实值。 */
    private void sendControl(FrameType type, byte[] payload) {
        Frame frame = Frame.data(sessionId, seq.next(), ack.current(), dictVersion,
                Flags.RELIABLE_ORDERED | Flags.PRI_CONTROL,
                List.of(new Message(type, payload)));
        send(frame);
    }

    private void send(Frame frame) {
        if (!ClientPlayNetworking.canSend(FlowPayload.TYPE)) return; // L6 探测
        ClientPlayNetworking.send(new FlowPayload(codec.encode(frame)));
    }

    public long sessionId() { return sessionId; }
    public long epoch() { return epoch; }
}
