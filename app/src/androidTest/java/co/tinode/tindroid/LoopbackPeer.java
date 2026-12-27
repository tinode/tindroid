package co.tinode.tindroid;

import android.os.SystemClock;
import android.util.Log;

import org.webrtc.DataChannel;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RTCStats;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import co.tinode.tinodesdk.model.MsgServerInfo;

import static org.junit.Assert.assertTrue;

/** A receive-only WebRTC caller. All SDP and ICE messages stay in this process. */
final class LoopbackPeer implements PeerConnection.Observer, AutoCloseable {
    private static final String TAG = "LoopbackPeer";
    private PeerConnectionFactory factory;
    private PeerConnection peer;
    private CallSession session;
    private final CountDownLatch connected = new CountDownLatch(1);

    void connect(CallSession session) throws InterruptedException {
        this.session = session;
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory();
        peer = factory.createPeerConnection(new PeerConnection.RTCConfiguration(Collections.emptyList()), this);
        peer.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                new RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY));
        peer.createOffer(new Observer() {
            @Override
            public void onCreateSuccess(SessionDescription description) {
                peer.setLocalDescription(new Observer(), description);
                Map<String, Object> offer = new HashMap<>();
                offer.put("type", "offer");
                offer.put("sdp", description.description);
                send("offer", offer);
            }
        }, new MediaConstraints());
        assertTrue("Loopback connection failed", connected.await(10, TimeUnit.SECONDS));
    }

    private void send(String event, Map<String, Object> payload) {
        MsgServerInfo info = new MsgServerInfo();
        info.what = "call";
        info.topic = session.call.getTopic();
        info.seq = session.call.getSeq();
        info.event = event;
        info.payload = payload;
        session.onInfoMessage(info);
    }

    @Override
    public void onIceCandidate(IceCandidate candidate) {
        Map<String, Object> ice = new HashMap<>();
        ice.put("sdpMid", candidate.sdpMid);
        ice.put("sdpMLineIndex", candidate.sdpMLineIndex);
        ice.put("candidate", candidate.sdp);
        send("ice-candidate", ice);
    }

    void answer(CallSession.SDPAux answer) {
        peer.setRemoteDescription(new Observer(),
                new SessionDescription(SessionDescription.Type.ANSWER, answer.sdp));
    }

    void addCandidate(CallSession.IceCandidateAux ice) {
        peer.addIceCandidate(new IceCandidate(ice.sdpMid, ice.sdpMLineIndex, ice.candidate));
    }

    @Override
    public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
        if (state == PeerConnection.IceConnectionState.CONNECTED ||
                state == PeerConnection.IceConnectionState.COMPLETED) {
            connected.countDown();
        }
    }

    private long packetsReceived() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        AtomicLong count = new AtomicLong();
        peer.getStats(report -> {
            for (RTCStats stats : report.getStatsMap().values()) {
                if ("inbound-rtp".equals(stats.getType())) {
                    count.addAndGet(((Number) stats.getMembers().get("packetsReceived")).longValue());
                }
            }
            done.countDown();
        });
        assertTrue("Timed out reading WebRTC statistics", done.await(3, TimeUnit.SECONDS));
        return count.get();
    }

    void assertReceivingAudio(long intervalMs) throws InterruptedException {
        long before = packetsReceived();
        SystemClock.sleep(intervalMs);
        long after = packetsReceived();
        Log.i(TAG, "Received " + (after - before) + " audio packets in " + intervalMs + " ms");
        assertTrue("Audio stopped", after > before);
    }

    @Override
    public void close() {
        if (peer != null) {
            peer.dispose();
        }
        if (factory != null) {
            factory.dispose();
        }
    }

    @Override public void onSignalingChange(PeerConnection.SignalingState state) {}
    @Override public void onIceConnectionReceivingChange(boolean receiving) {}
    @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {}
    @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
    @Override public void onAddStream(MediaStream stream) {}
    @Override public void onRemoveStream(MediaStream stream) {}
    @Override public void onDataChannel(DataChannel channel) {}
    @Override public void onRenegotiationNeeded() {}

    private static class Observer implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription description) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String reason) { Log.e(TAG, reason); }
        @Override public void onSetFailure(String reason) { Log.e(TAG, reason); }
    }
}
