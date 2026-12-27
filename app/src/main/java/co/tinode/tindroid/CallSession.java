package co.tinode.tindroid;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.Camera1Enumerator;
import org.webrtc.CameraEnumerator;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpSender;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSink;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;

import java.io.Serializable;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import androidx.annotation.NonNull;
import androidx.annotation.RawRes;
import co.tinode.tindroid.media.VxCard;
import co.tinode.tinodesdk.ComTopic;
import co.tinode.tinodesdk.PromisedReply;
import co.tinode.tinodesdk.Tinode;
import co.tinode.tinodesdk.model.Drafty;
import co.tinode.tinodesdk.model.MsgServerInfo;
import co.tinode.tinodesdk.model.ServerMessage;

/** One WebRTC session per call. Media and signaling survive detaching the entire call UI. */
@SuppressLint("UnsafeOptInUsageError")
final class CallSession implements Tinode.EventListener {
    private static final String TAG = "CallSession";
    final CallInProgress call;
    final String peerName;
    private final Context mContext;
    private final Tinode mTinode;
    private final ComTopic<VxCard> mTopic;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final boolean mAudioOnly;
    private OngoingCallService mService;
    private CallFragment mUi;
    private boolean mDisposed;
    private boolean mCallStarted;
    private Boolean mRemoteVideoLive;
    private SurfaceTextureHelper mCaptureThread;
    private final RendererSink mLocalSink = new RendererSink(null);
    // Some peers send video without announcing their mute state on the data channel.
    private final RendererSink mRemoteSink = new RendererSink(() -> post(() -> {
        if (mRemoteVideoLive == null) {
            mRemoteVideoLive = true;
            refreshControls();
        }
    }));

    // Video mute/unmute events.
    private static final String VIDEO_MUTED_EVENT = "video:muted";
    private static final String VIDEO_UNMUTED_EVENT = "video:unmuted";

    // Camera constants.
    // TODO: hardcoded for now. Consider querying camera for supported values.
    private static final int CAMERA_RESOLUTION_WIDTH = 1024;
    private static final int CAMERA_RESOLUTION_HEIGHT = 720;
    private static final int CAMERA_FPS = 30;

    private PeerConnectionFactory mPeerConnectionFactory;
    private VideoCapturer mVideoCapturerAndroid;
    private VideoSource mVideoSource;
    private VideoTrack mLocalVideoTrack;
    private AudioSource mAudioSource;
    private AudioTrack mLocalAudioTrack;
    private PeerConnection mLocalPeer;
    private DataChannel mDataChannel;
    private List<PeerConnection.IceServer> mIceServers;
    private EglBase mRootEglBase;

    // Saved original audio settings.
    private AudioSettings mAudioSettings;

    // If true, the client has received a remote SDP from the peer and has sent a local SDP to the peer.
    private boolean mCallInitialSetupComplete;
    // Stores remote ice candidates until initial call setup is complete.
    private final List<IceCandidate> mRemoteIceCandidatesCache;

    // Media state
    private boolean mAudioOff = false;
    private boolean mVideoOff = false;

    // For playing ringing sounds.
    private MediaPlayer mMediaPlayer = null;

    private final ComTopic.CTListener<VxCard> mTopicListener = new ComTopic.CTListener<>() {
        @Override
        public void onSubscribe(int code, String text) {
            post(CallSession.this::handleCallStart);
        }
    };

    @SuppressWarnings("unchecked")
    CallSession(CallInProgress owner, boolean audioOnly, String name) {
        call = owner;
        peerName = name;
        mAudioOnly = audioOnly;
        mVideoOff = audioOnly;
        mContext = TindroidApp.getAppContext();
        mTinode = Cache.getTinode();
        mTopic = (ComTopic<VxCard>) mTinode.getTopic(call.getTopic());
        mRemoteIceCandidatesCache = new ArrayList<>();
    }

    // Serialize signaling callbacks with UI actions and disposal. Never dispose a PeerConnection
    // on a WebRTC callback thread or process callbacks queued by a previous call.
    private void post(Runnable action) {
        mMain.post(() -> {
            if (!mDisposed && call == Cache.getCallInProgress()) {
                action.run();
            }
        });
    }

    // Tracks retain these sinks for the whole call. Detach waits for any frame in flight
    // before allowing the fragment to release its SurfaceViewRenderers.
    private static final class RendererSink implements VideoSink {
        private VideoSink target;
        private Runnable onFirstFrame;

        RendererSink(Runnable onFirstFrame) {
            this.onFirstFrame = onFirstFrame;
        }

        synchronized void setTarget(VideoSink sink) {
            target = sink;
        }

        @Override
        public synchronized void onFrame(VideoFrame frame) {
            if (onFirstFrame != null) {
                onFirstFrame.run();
                onFirstFrame = null;
            }
            if (target != null) {
                target.onFrame(frame);
            }
        }
    }

    void setRenderers(VideoSink local, VideoSink remote) {
        mLocalSink.setTarget(local);
        mRemoteSink.setTarget(remote);
    }

    void attach(CallFragment ui) {
        mUi = ui;
        if (mRootEglBase != null) {
            ui.initVideos(mRootEglBase.getEglBaseContext());
        }
    }

    void detach(CallFragment ui) {
        if (ui == mUi) {
            setRenderers(null, null);
            mUi = null;
        }
    }

    boolean isReady() {
        return mCallInitialSetupComplete;
    }

    boolean isAudioOff() {
        return mAudioOff;
    }

    boolean isVideoOff() {
        return mVideoOff;
    }

    boolean isRemoteVideoLive() {
        return Boolean.TRUE.equals(mRemoteVideoLive);
    }

    private void refreshControls() {
        if (mUi != null) {
            mUi.refreshControls();
        }
    }

    void start(OngoingCallService service) {
        mService = service;
        try {
            if (!initIceServers()) {
                Toast.makeText(mContext, R.string.video_calls_unavailable, Toast.LENGTH_LONG).show();
                hangUp("ICE servers unavailable");
                return;
            }
            initMedia();
            if (mUi != null) {
                mUi.initVideos(mRootEglBase.getEglBaseContext());
            }
            mTinode.addListener(this);
            mTopic.addListener(mTopicListener);
            handleCallStart();
        } catch (RuntimeException e) {
            Log.e(TAG, "Cannot start media", e);
            Toast.makeText(mContext, R.string.unable_to_place_call, Toast.LENGTH_LONG).show();
            hangUp("media initialization failed");
        }
    }

    private void initMedia() {
        mAudioSettings = new AudioSettings();
        AudioManager audioManager = TindroidApp.getAudioManager();
        mAudioSettings.audioMode = audioManager.getMode();
        mAudioSettings.microphone = audioManager.isMicrophoneMute();
        mAudioSettings.speakerphone = TindroidApp.isSpeakerphoneOn();
        audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
        TindroidApp.setSpeakerphoneOn(!mAudioOnly);

        mRootEglBase = EglBase.create();
        // Initialize PeerConnectionFactory globals.
        PeerConnectionFactory.InitializationOptions initializationOptions =
                PeerConnectionFactory.InitializationOptions.builder(mContext)
                        .createInitializationOptions();
        PeerConnectionFactory.initialize(initializationOptions);

        // Create a new PeerConnectionFactory instance - using Hardware encoder and decoder.
        PeerConnectionFactory.Options options = new PeerConnectionFactory.Options();
        PeerConnectionFactory.Builder pcfBuilder = PeerConnectionFactory.builder()
                .setOptions(options);
        DefaultVideoEncoderFactory defaultVideoEncoderFactory = new DefaultVideoEncoderFactory(
                mRootEglBase.getEglBaseContext(), true, true);
        DefaultVideoDecoderFactory defaultVideoDecoderFactory = new DefaultVideoDecoderFactory(
                mRootEglBase.getEglBaseContext());
        pcfBuilder.setVideoEncoderFactory(defaultVideoEncoderFactory)
                .setVideoDecoderFactory(defaultVideoDecoderFactory);

        mPeerConnectionFactory = pcfBuilder.createPeerConnectionFactory();

        // Create MediaConstraints - Will be useful for specifying video and audio constraints.
        MediaConstraints audioConstraints = new MediaConstraints();

        // Create an AudioSource instance
        mAudioSource = mPeerConnectionFactory.createAudioSource(audioConstraints);
        mLocalAudioTrack = mPeerConnectionFactory.createAudioTrack("101", mAudioSource);

        // Negotiate a video track even in audio calls so the user can enable video later.
        // Do not open or enumerate the camera until video is requested and authorized.
        mVideoSource = mPeerConnectionFactory.createVideoSource(false);
        mLocalVideoTrack = mPeerConnectionFactory.createVideoTrack("100", mVideoSource);
        mLocalVideoTrack.addSink(mLocalSink);
        if (!mVideoOff) {
            startCamera();
        }
    }

    private void startCamera() {
        if (mVideoCapturerAndroid == null) {
            mVideoCapturerAndroid = createCameraCapturer(new Camera1Enumerator(false));
            if (mVideoCapturerAndroid == null) {
                mVideoOff = true;
                mService.promote(this, false);
                Toast.makeText(mContext, R.string.video_calls_unavailable, Toast.LENGTH_SHORT).show();
                return;
            }
            mCaptureThread = SurfaceTextureHelper.create("CaptureThread", mRootEglBase.getEglBaseContext());
            mVideoCapturerAndroid.initialize(mCaptureThread, mContext, mVideoSource.getCapturerObserver());
        }
        mVideoCapturerAndroid.startCapture(CAMERA_RESOLUTION_WIDTH, CAMERA_RESOLUTION_HEIGHT, CAMERA_FPS);
        mVideoOff = false;
    }

    private static VideoCapturer createCameraCapturer(CameraEnumerator enumerator) {
        final String[] deviceNames = enumerator.getDeviceNames();

        // First, try to find front facing camera
        for (String deviceName : deviceNames) {
            if (enumerator.isFrontFacing(deviceName)) {
                VideoCapturer videoCapturer = enumerator.createCapturer(deviceName, null);
                if (videoCapturer != null) {
                    return videoCapturer;
                } else {
                    Log.d(TAG, "Failed to create FF camera " + deviceName);
                }
            }
        }

        // Front facing camera not found, try something else
        for (String deviceName : deviceNames) {
            if (!enumerator.isFrontFacing(deviceName)) {
                VideoCapturer videoCapturer = enumerator.createCapturer(deviceName, null);

                if (videoCapturer != null) {
                    return videoCapturer;
                }
            }
        }

        return null;
    }

    void toggleVideo() {
        if (mDisposed || !isReady()) {
            return;
        }
        try {
            if (mVideoOff) {
                if (!mService.promote(this, true)) {
                    Toast.makeText(mContext, R.string.video_calls_unavailable, Toast.LENGTH_SHORT).show();
                    return;
                }
                startCamera();
            } else {
                mVideoCapturerAndroid.stopCapture();
                mVideoOff = true;
                mService.promote(this, false);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot change camera state", e);
            if (mVideoOff) {
                mService.promote(this, false);
            }
        }
        sendToPeer(mVideoOff ? VIDEO_MUTED_EVENT : VIDEO_UNMUTED_EVENT);
        refreshControls();
    }

    void toggleAudio() {
        if (mDisposed || !isReady()) {
            return;
        }
        mAudioOff = !mAudioOff;
        mLocalAudioTrack.setEnabled(!mAudioOff);
        TindroidApp.setMicrophoneMute(mAudioOff);
        for (RtpSender sender : mLocalPeer.getSenders()) {
            if (sender.track() instanceof AudioTrack audio) {
                audio.setEnabled(!mAudioOff);
            }
        }
        refreshControls();
    }

    void hangUp(String reason) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            post(() -> hangUp(reason));
            return;
        }
        if (mDisposed || call != Cache.getCallInProgress()) {
            return;
        }
        if (call.getSeq() > 0) {
            mTopic.videoCallHangUp(call.getSeq());
        }
        Cache.endCallInProgress(call, reason);
    }

    void dispose() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMain.post(this::dispose);
            return;
        }
        if (mDisposed) {
            return;
        }
        mDisposed = true;
        mTinode.removeListener(this);
        mTopic.remListener(mTopicListener);
        if (mUi != null) {
            CallFragment ui = mUi;
            detach(ui);
            ui.onSessionEnded();
        }
        try {
            stopSoundEffect();
            releaseMedia();
        } finally {
            if (mService != null) {
                mService.finishSession(this);
                mService = null;
            }
            CallInProgress current = Cache.getCallInProgress();
            if (current == null || !current.isTopicInCall(call.getTopic())) {
                mTopic.leave();
            }
            if (mAudioSettings != null && current == null) {
                TindroidApp.setMicrophoneMute(mAudioSettings.microphone);
                TindroidApp.setSpeakerphoneOn(mAudioSettings.speakerphone);
                TindroidApp.setAudioMode(mAudioSettings.audioMode);
                TindroidApp.abandonAudioFocus();
            }
        }
    }

    private void releaseMedia() {
        if (mVideoCapturerAndroid != null) {
            try {
                mVideoCapturerAndroid.stopCapture();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            mVideoCapturerAndroid.dispose();
        }
        if (mDataChannel != null) {
            mDataChannel.unregisterObserver();
            mDataChannel.dispose();
        }
        if (mLocalPeer != null) {
            mLocalPeer.dispose();
        }
        if (mLocalVideoTrack != null) {
            mLocalVideoTrack.removeSink(mLocalSink);
            mLocalVideoTrack.dispose();
        }
        if (mLocalAudioTrack != null) {
            mLocalAudioTrack.dispose();
        }
        if (mVideoSource != null) {
            mVideoSource.dispose();
        }
        if (mAudioSource != null) {
            mAudioSource.dispose();
        }
        if (mCaptureThread != null) {
            mCaptureThread.dispose();
        }
        if (mPeerConnectionFactory != null) {
            mPeerConnectionFactory.dispose();
        }
        if (mRootEglBase != null) {
            mRootEglBase.release();
        }
    }

    private boolean initIceServers() {
        mIceServers = new ArrayList<>();
        try {
            //noinspection unchecked
            List<Map<String, Object>> iceServersConfig =
                    (List<Map<String, Object>>) mTinode.getServerParam("iceServers");
            if (iceServersConfig == null) {
                return false;
            }

            for (Map<String, Object> server : iceServersConfig) {
                //noinspection unchecked
                List<String> urls = (List<String>) server.get("urls");
                if (urls == null || urls.isEmpty()) {
                    Log.w(TAG, "Invalid ICE server config: no URLs");
                    continue;
                }
                PeerConnection.IceServer.Builder builder = PeerConnection.IceServer.builder(urls);
                String username = (String) server.get("username");
                if (username != null) {
                    builder.setUsername(username);
                }
                String credential = (String) server.get("credential");
                if (credential != null) {
                    builder.setPassword(credential);
                }
                mIceServers.add(builder.createIceServer());
            }
        } catch (ClassCastException | NullPointerException ex) {
            Log.w(TAG, "Unexpected format of server-provided ICE config", ex);
            return false;
        }
        return !mIceServers.isEmpty();
    }

    private void addRemoteIceCandidateToCache(IceCandidate candidate) {
        mRemoteIceCandidatesCache.add(candidate);
    }

    private void drainRemoteIceCandidatesCache() {
        Log.d(TAG, "Draining remote ICE candidate cache: " + mRemoteIceCandidatesCache.size() + " elements.");
        for (IceCandidate candidate: mRemoteIceCandidatesCache) {
            mLocalPeer.addIceCandidate(candidate);
        }
        mRemoteIceCandidatesCache.clear();
    }

    // Peers have exchanged their local and remote SDPs.
    private void initialSetupComplete() {
        mCallInitialSetupComplete = true;
        drainRemoteIceCandidatesCache();

        refreshControls();
    }

    private void handleCallStart() {
        if (!mTopic.isAttached() || mCallStarted) {
            return;
        }
        mCallStarted = true;
        if (!call.isOutgoingCall()) {
            mTopic.videoCallAccept(call.getSeq());
            call.setCallConnected();
            return;
        }
        Map<String, Object> head = new HashMap<>();
        head.put("webrtc", "started");
        head.put(Tinode.CALL_AUDIO_ONLY, mAudioOnly);
        mTopic.publish(Drafty.videoCall(), head).thenApply(new PromisedReply.SuccessListener<>() {
            @Override
            public PromisedReply<ServerMessage> onSuccess(ServerMessage result) {
                int seq = result.ctrl != null && result.ctrl.code < 300
                        ? result.ctrl.getIntParam("seq", -1) : -1;
                mMain.post(() -> {
                    if (seq <= 0) {
                        hangUp("invalid invitation");
                    } else if (call != Cache.getCallInProgress()) {
                        // The notification's hang-up action can win the race with publication.
                        mTopic.videoCallHangUp(seq);
                    } else {
                        call.setCallActive(call.getTopic(), seq);
                    }
                });
                return null;
            }
        }, new PromisedReply.FailureListener<>() {
            @Override
            public PromisedReply<ServerMessage> onFailure(Exception err) {
                post(() -> {
                    Log.w(TAG, "Invitation failed", err);
                    Toast.makeText(mContext, R.string.action_failed, Toast.LENGTH_SHORT).show();
                    hangUp("invitation failed");
                });
                return null;
            }
        });
    }

    // Sends an SDP offer to the peer.
    private void handleSendOffer(SessionDescription sd) {
        mTopic.videoCallOffer(call.getSeq(), new SDPAux(sd.type.canonicalForm(), sd.description));
    }

    // Sends an SDP answer to the peer.
    private void handleSendAnswer(SessionDescription sd) {
        mTopic.videoCallAnswer(call.getSeq(), new SDPAux(sd.type.canonicalForm(), sd.description));
    }

    private void sendToPeer(String msg) {
        if (mDataChannel != null) {
            mDataChannel.send(new DataChannel.Buffer(
                    ByteBuffer.wrap(msg.getBytes(StandardCharsets.UTF_8)), false));
        } else {
            Log.w(TAG, "Data channel is null. Peer will not receive the message: '" + msg + "'");
        }
    }

    // Data channel observer for receiving video mute/unmute events.
    private class DCObserver implements DataChannel.Observer {
        private final DataChannel mChannel;
        public DCObserver(DataChannel chan) {
            super();
            mChannel = chan;
        }
        @Override
        public void onBufferedAmountChange(long l) {
        }

        @Override
        public void onStateChange() {
            if (mChannel.state() == DataChannel.State.OPEN) {
                post(() -> sendToPeer(mVideoOff ? VIDEO_MUTED_EVENT : VIDEO_UNMUTED_EVENT));
            }
        }

        @Override
        public void onMessage(DataChannel.Buffer buffer) {
            byte[] data = new byte[buffer.data.remaining()];
            buffer.data.get(data);
            String event = new String(data, StandardCharsets.UTF_8);
            if (VIDEO_MUTED_EVENT.equals(event) || VIDEO_UNMUTED_EVENT.equals(event)) {
                post(() -> {
                    mRemoteVideoLive = VIDEO_UNMUTED_EVENT.equals(event);
                    refreshControls();
                });
            }
        }
    }

    // Creates and initializes a peer connection.
    private void createPeerConnection(boolean withDataChannel) {
        PeerConnection.RTCConfiguration rtcConfig =
                new PeerConnection.RTCConfiguration(mIceServers);
        // TCP candidates are only useful when connecting to a server that supports
        // ICE-TCP.
        rtcConfig.tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED;
        rtcConfig.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        rtcConfig.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE;
        rtcConfig.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
        // Use ECDSA encryption.
        rtcConfig.keyType = PeerConnection.KeyType.ECDSA;

        // Use UNIFIED_PLAN (replaces deprecated PLAN_B).
        rtcConfig.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;

        mLocalPeer = mPeerConnectionFactory.createPeerConnection(rtcConfig, new PeerConnection.Observer() {

            @Override
            public void onIceCandidate(IceCandidate candidate) {
                post(() -> handleIceCandidateEvent(candidate));
            }

            @Override
            public void onAddStream(MediaStream stream) {
                // Plan B peers.
                if (stream != null && !stream.videoTracks.isEmpty()) {
                    stream.videoTracks.get(0).addSink(mRemoteSink);
                }
            }

            @Override
            public void onAddTrack(RtpReceiver receiver, MediaStream[] streams) {
                if (receiver.track() instanceof VideoTrack video) {
                    video.addSink(mRemoteSink);
                } else if (receiver.track() instanceof AudioTrack audio) {
                    audio.setEnabled(true);
                }
            }

            @Override
            public void onTrack(RtpTransceiver transceiver) {
                if (transceiver.getReceiver().track() instanceof VideoTrack video) {
                    video.addSink(mRemoteSink);
                }
            }

            @Override
            public void onSignalingChange(PeerConnection.SignalingState state) {
                if (state == PeerConnection.SignalingState.CLOSED) {
                    post(() -> hangUp("signaling closed"));
                }
            }

            @Override
            public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
                Log.d(TAG, "ICE state=" + state);
                if (state == PeerConnection.IceConnectionState.FAILED ||
                        state == PeerConnection.IceConnectionState.CLOSED) {
                    post(() -> {
                        playSoundEffect(R.raw.call_ended);
                        mMain.postDelayed(() -> hangUp("ICE " + state), 700);
                    });
                }
            }

            @Override
            public void onIceConnectionReceivingChange(boolean b) {
                Log.d(TAG, "onIceConnectionReceivingChange() called with: b = [" + b + "]");
            }

            @Override
            public void onIceGatheringChange(PeerConnection.IceGatheringState iceGatheringState) {
                Log.d(TAG, "onIceGatheringChange() called with: iceGatheringState = [" + iceGatheringState + "]");
            }

            @Override
            public void onIceCandidatesRemoved(IceCandidate[] iceCandidates) {
                Log.d(TAG, "onIceCandidatesRemoved() called with: iceCandidates = [" +
                        Arrays.toString(iceCandidates) + "]");
            }

            @Override
            public void onRemoveStream(MediaStream mediaStream) {
                Log.d(TAG, "onRemoveStream() called with: mediaStream = [" + mediaStream + "]");
            }

            @Override
            public void onDataChannel(DataChannel channel) {
                post(() -> {
                    mDataChannel = channel;
                    DCObserver observer = new DCObserver(channel);
                    channel.registerObserver(observer);
                    observer.onStateChange();
                });
            }

            @Override
            public void onRenegotiationNeeded() {
                post(() -> {
                    // Initial negotiation is explicit once both tracks have been added.
                    if (mCallInitialSetupComplete && !mLocalPeer.getSenders().isEmpty()) {
                        createOffer();
                    }
                });
            }
        });

        if (mLocalPeer == null) {
            Toast.makeText(mContext, R.string.action_failed, Toast.LENGTH_LONG).show();
            hangUp("failed to create peer connection");
            return;
        }

        if (withDataChannel) {
            DataChannel.Init i = new DataChannel.Init();
            i.ordered = true;
            mDataChannel = mLocalPeer.createDataChannel("events", i);
            mDataChannel.registerObserver(new DCObserver(mDataChannel));
        }

        // In Unified Plan attach local tracks via addTrack(...) instead of addStream(...)
        java.util.List<String> streamIds = java.util.Collections.singletonList("102");
        if (mLocalAudioTrack != null) {
            mLocalPeer.addTrack(mLocalAudioTrack, streamIds);
        }
        if (mLocalVideoTrack != null) {
            mLocalPeer.addTrack(mLocalVideoTrack, streamIds);
        }

        if (call.isOutgoingCall()) {
            createOffer();
        }
    }

    private void createOffer() {
        MediaConstraints constraints = new MediaConstraints();
        constraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"));
        if (!mAudioOnly) {
            constraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"));
        }
        mLocalPeer.createOffer(new CustomSdpObserver("localCreateOffer") {
            @Override
            public void onCreateSuccess(SessionDescription description) {
                post(() -> {
                    mLocalPeer.setLocalDescription(new CustomSdpObserver("localSetLocalDesc"), description);
                    handleSendOffer(description);
                });
            }
        }, constraints);
    }

    private void handleVideoCallAccepted() {
        if (call.isOutgoingCall() && mLocalPeer == null) {
            stopSoundEffect();
            call.setCallConnected();
            createPeerConnection(true);
        }
    }

    // Handles remote SDP offer received from the peer,
    // creates a local peer connection and sends an answer to the peer.
    private void handleVideoOfferMsg(@NonNull MsgServerInfo info) {
        // Incoming call.
        if (info.payload == null) {
            Log.e(TAG, "Received RTC offer with an empty payload. Quitting");
            hangUp("empty offer");
            return;
        }

        // Data channel should be created by the peer. Not creating one.
        if (mLocalPeer == null) {
            createPeerConnection(false);
            if (mLocalPeer == null) {
                return;
            }
        }
        //noinspection unchecked
        Map<String, Object> m = (Map<String, Object>) info.payload;
        String type = (String) m.getOrDefault("type", "");
        String sdp = (String) m.getOrDefault("sdp", "");

        //noinspection ConstantConditions
        mLocalPeer.setRemoteDescription(new CustomSdpObserver("localSetRemote"),
                new SessionDescription(SessionDescription.Type.fromCanonicalForm(type.toLowerCase(Locale.ROOT)), sdp));

        mLocalPeer.createAnswer(new CustomSdpObserver("localCreateAns") {
            @Override
            public void onCreateSuccess(SessionDescription description) {
                post(() -> {
                    mLocalPeer.setLocalDescription(new CustomSdpObserver("localSetLocal"), description);
                    handleSendAnswer(description);
                    initialSetupComplete();
                });
            }
        }, new MediaConstraints());
    }

    // Passes remote SDP received from the peer to the peer connection.
    private void handleVideoAnswerMsg(@NonNull MsgServerInfo info) {
        if (info.payload == null || mLocalPeer == null) {
            Log.e(TAG, "Received RTC answer with an empty payload. Quitting. ");
            hangUp("empty answer");
            return;
        }
        //noinspection unchecked
        Map<String, Object> m = (Map<String, Object>) info.payload;
        String type = (String) m.getOrDefault("type", "");
        String sdp = (String) m.getOrDefault("sdp", "");

        //noinspection ConstantConditions
        mLocalPeer.setRemoteDescription(new CustomSdpObserver("localSetRemote"),
                new SessionDescription(SessionDescription.Type.fromCanonicalForm(type.toLowerCase(Locale.ROOT)), sdp));
        initialSetupComplete();
    }

    // Adds remote ICE candidate data received from the peer to the peer connection.
    private void handleNewICECandidateMsg(@NonNull MsgServerInfo info) {
        if (info.payload == null) {
            // Skip.
            Log.e(TAG, "Received ICE candidate message an empty payload. Skipping.");
            return;
        }
        //noinspection unchecked
        Map<String, Object> m = (Map<String, Object>) info.payload;
        String sdpMid = (String) m.getOrDefault("sdpMid", "");
        //noinspection ConstantConditions
        int sdpMLineIndex = (int) m.getOrDefault("sdpMLineIndex", 0);
        String sdp = (String) m.getOrDefault("candidate", "");
        if (sdp == null || sdp.isEmpty()) {
            // Skip.
            Log.e(TAG, "Invalid ICE candidate with an empty candidate SDP" + info);
            return;
        }

        IceCandidate candidate = new IceCandidate(sdpMid, sdpMLineIndex, sdp);
        if (mCallInitialSetupComplete) {
            mLocalPeer.addIceCandidate(candidate);
        } else {
            addRemoteIceCandidateToCache(candidate);
        }
    }

    // Sends a local ICE candidate to the other party.
    private void handleIceCandidateEvent(IceCandidate candidate) {
        mTopic.videoCallICECandidate(call.getSeq(),
                new IceCandidateAux("candidate", candidate.sdpMLineIndex, candidate.sdpMid, candidate.sdp));
    }

    private void playSoundEffect(@RawRes int effectId) {
        if (mMediaPlayer == null) {
            mMediaPlayer = MediaPlayer.create(mContext, effectId);
            if (mMediaPlayer == null) {
                return;
            }
            mMediaPlayer.setLooping(true);
            mMediaPlayer.start();
        }
    }

    private synchronized void stopSoundEffect() {
        if (mMediaPlayer != null) {
            mMediaPlayer.stop();
            mMediaPlayer.release();
            mMediaPlayer = null;
        }
    }

    // Auxiliary class to facilitate serialization of SDP data.
    // Don't convert to record is it's not serialized properly.
    static class SDPAux implements Serializable {
        public final String type;
        public final String sdp;

        SDPAux(String type, String sdp) {
            this.type = type;
            this.sdp = sdp;
        }
    }

    // Auxiliary class to facilitate serialization of the ICE candidate data.
    // Don't convert to record is it's not serialized properly.
    static class IceCandidateAux implements Serializable {
        public final String type;
        public final int sdpMLineIndex;
        public final String sdpMid;
        public final String candidate;

        IceCandidateAux(String type, int sdpMLineIndex, String sdpMid, String candidate) {
            this.type = type;
            this.sdpMLineIndex = sdpMLineIndex;
            this.sdpMid = sdpMid;
            this.candidate = candidate;
        }
    }

    @Override
    public void onDisconnect(boolean byServer, int code, String reason) {
        // Tinode ends a call when either signaling session goes away.
        post(() -> Cache.endCallInProgress(call, "signaling disconnected"));
    }

    @Override
    public void onInfoMessage(MsgServerInfo info) {
        if (MsgServerInfo.parseWhat(info.what) != MsgServerInfo.What.CALL) {
            return;
        }
        post(() -> {
            if (!call.matches(info)) {
                return;
            }
            switch (MsgServerInfo.parseEvent(info.event)) {
                case ACCEPT -> handleVideoCallAccepted();
                case ANSWER -> handleVideoAnswerMsg(info);
                case ICE_CANDIDATE -> handleNewICECandidateMsg(info);
                case HANG_UP -> Cache.endCallInProgress(call, "remote hang-up");
                case OFFER -> handleVideoOfferMsg(info);
                case RINGING -> playSoundEffect(R.raw.call_out);
                default -> { }
            }
        });
    }

    private static class CustomSdpObserver implements SdpObserver {
        private String tag;

        CustomSdpObserver(String logTag) {
            tag = getClass().getCanonicalName();
            this.tag = this.tag + " " + logTag;
        }

        @Override
        public void onCreateSuccess(SessionDescription sessionDescription) {
            Log.d(tag, "onCreateSuccess() called with: sessionDescription = [" + sessionDescription + "]");
        }

        @Override
        public void onSetSuccess() {
            Log.d(tag, "onSetSuccess() called");
        }

        @Override
        public void onCreateFailure(String s) {
            Log.d(tag, "onCreateFailure() called with: s = [" + s + "]");
        }

        @Override
        public void onSetFailure(String s) {
            Log.d(tag, "onSetFailure() called with: s = [" + s + "]");
        }
    }

    private static class AudioSettings {
        boolean speakerphone;
        boolean microphone;
        int audioMode;
    }
}
