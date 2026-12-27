package co.tinode.tindroid;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.KeyguardManager;
import android.app.PictureInPictureParams;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.os.Bundle;
import android.os.PowerManager;
import android.text.TextUtils;
import android.util.Log;
import android.util.Rational;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;

import com.google.android.material.floatingactionbutton.FloatingActionButton;

import org.webrtc.EglBase;
import org.webrtc.RendererCommon;
import org.webrtc.SurfaceViewRenderer;

import java.util.LinkedList;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.constraintlayout.widget.ConstraintSet;
import androidx.fragment.app.Fragment;
import co.tinode.tindroid.media.VxCard;
import co.tinode.tinodesdk.ComTopic;

/** Call controls and video renderers. CallSession owns media and signaling. */
public class CallFragment extends Fragment {
    private static final String TAG = "CallFragment";
    private CallInProgress mCall;
    private CallSession mSession;
    private boolean mAudioOnly;
    private boolean mRenderersReady;
    private boolean mArrangementVideoOn;
    private String mName;
    private SurfaceViewRenderer mLocalVideoView;
    private SurfaceViewRenderer mRemoteVideoView;

    // Control buttons: speakerphone, mic, camera.
    private FloatingActionButton mToggleSpeakerphoneBtn;
    private FloatingActionButton mToggleCameraBtn;
    private FloatingActionButton mToggleMicBtn;
    private FloatingActionButton mHangupBtn;

    private ImageButton mExitFullscreenBtn;

    private ConstraintLayout mLayout;
    private TextView mPeerName;
    private ImageView mPeerAvatar;

    private final ActivityResultLauncher<String[]> mMediaPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                if (result.isEmpty() || result.containsValue(false)) {
                    close("permission denied");
                } else if (isResumed()) {
                    startSession();
                }
            });

    private final ActivityResultLauncher<String> mCameraPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted && mSession != null && mSession.isVideoOff()) {
                    mSession.toggleVideo();
                }
            });

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container,
                             Bundle savedInstanceState) {
        View v = inflater.inflate(R.layout.fragment_call, container, false);
        mLocalVideoView = v.findViewById(R.id.localView);
        mRemoteVideoView = v.findViewById(R.id.remoteView);

        mToggleSpeakerphoneBtn = v.findViewById(R.id.toggleSpeakerphoneBtn);
        mToggleCameraBtn = v.findViewById(R.id.toggleCameraBtn);
        mToggleMicBtn = v.findViewById(R.id.toggleMicBtn);
        mHangupBtn = v.findViewById(R.id.hangupBtn);

        mExitFullscreenBtn = v.findViewById(R.id.buttonExitFullscreen);

        mLayout = v.findViewById(R.id.callMainLayout);

        mToggleSpeakerphoneBtn.setOnClickListener(v0 -> toggleSpeakerphone(mToggleSpeakerphoneBtn));
        mHangupBtn.setOnClickListener(v1 -> close("hang-up button"));
        mToggleCameraBtn.setOnClickListener(v2 -> {
            if (mSession.isVideoOff() && !UiUtils.isPermissionGranted(requireContext(), Manifest.permission.CAMERA)) {
                mCameraPermissionLauncher.launch(Manifest.permission.CAMERA);
            } else {
                mSession.toggleVideo();
            }
        });
        mToggleMicBtn.setOnClickListener(v3 -> mSession.toggleAudio());
        mExitFullscreenBtn.setOnClickListener(v4 -> enterPictureInPictureMode());
        return v;
    }

    @Override
    public void onViewCreated(@NonNull View view, Bundle savedInstance) {
        mCall = ((CallActivity) requireActivity()).getCall();
        if (mCall == null || mCall != Cache.getCallInProgress()) {
            requireActivity().finish();
            return;
        }
        mAudioOnly = requireArguments().getBoolean(Const.INTENT_EXTRA_CALL_AUDIO_ONLY);
        //noinspection unchecked
        ComTopic<VxCard> topic = (ComTopic<VxCard>) Cache.getTinode().getTopic(mCall.getTopic());
        VxCard pub = topic.getPub();
        mPeerAvatar = view.findViewById(R.id.imageAvatar);
        UiUtils.setAvatar(mPeerAvatar, pub, mCall.getTopic(), false);
        mName = pub == null || TextUtils.isEmpty(pub.fn) ? getString(R.string.unknown) : pub.fn;
        mPeerName = view.findViewById(R.id.peerName);
        mPeerName.setText(mName);
        mSession = mCall.getSession();
        if (mSession != null) {
            mSession.attach(this);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (mCall == null || mSession != null || requireActivity().isFinishing()) {
            return;
        }
        String[] permissions = mAudioOnly ? new String[]{Manifest.permission.RECORD_AUDIO}
                : new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA};
        LinkedList<String> missing = UiUtils.getMissingPermissions(requireContext(), permissions);
        if (missing.isEmpty()) {
            startSession();
        } else {
            mMediaPermissionLauncher.launch(missing.toArray(new String[0]));
        }
    }

    private void startSession() {
        if (mSession != null || mCall != Cache.getCallInProgress() || requireActivity().isFinishing()) {
            return;
        }
        CallSession session = new CallSession(mCall, mAudioOnly, mName);
        if (!mCall.installSession(session)) {
            return;
        }
        mSession = session;
        session.attach(this);
        // Request microphone/camera access while the call UI is visible.
        OngoingCallService.start(requireContext(), session);
    }

    private void close(String reason) {
        if (mSession != null) {
            mSession.hangUp(reason);
        } else if (getActivity() instanceof CallActivity activity) {
            activity.declineCall();
        }
    }

    void onSessionEnded() {
        if (getActivity() instanceof CallActivity activity) {
            activity.finishCall();
        }
    }

    @Override
    public void onDestroyView() {
        if (mSession != null) {
            mSession.detach(this);
            mSession = null;
        }
        if (mRenderersReady) {
            mLocalVideoView.release();
            mRemoteVideoView.release();
            mRenderersReady = false;
        }
        super.onDestroyView();
    }

    void initVideos(EglBase.Context eglContext) {
        mRemoteVideoView.init(eglContext, null);
        mRemoteVideoView.setEnableHardwareScaler(true);
        mRemoteVideoView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_BALANCED);
        mRemoteVideoView.setZOrderMediaOverlay(false);
        mRemoteVideoView.setMirror(false);

        mLocalVideoView.init(eglContext, null);
        mLocalVideoView.setEnableHardwareScaler(true);
        mLocalVideoView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT);
        mLocalVideoView.setZOrderMediaOverlay(true);
        mLocalVideoView.setMirror(true);
        mRenderersReady = true;
        mSession.setRenderers(mLocalVideoView, mRemoteVideoView);
        refreshControls();
        mLayout.post(() -> {
            if (mSession != null && isAdded()) {
                rearrangePeerViews(requireActivity(), mSession.isRemoteVideoLive());
            }
        });
    }

    @SuppressLint("UnsafeOptInUsageError")
    void refreshControls() {
        boolean ready = mSession.isReady();
        mToggleSpeakerphoneBtn.setEnabled(ready);
        mToggleCameraBtn.setEnabled(ready);
        mToggleMicBtn.setEnabled(ready);
        mToggleSpeakerphoneBtn.setImageResource(TindroidApp.isSpeakerphoneOn()
                ? R.drawable.ic_volume_up : R.drawable.ic_volume_off);
        mToggleCameraBtn.setImageResource(mSession.isVideoOff()
                ? R.drawable.ic_videocam_off : R.drawable.ic_videocam);
        mToggleMicBtn.setImageResource(mSession.isAudioOff() ? R.drawable.ic_mic_off : R.drawable.ic_mic);
        if (!requireActivity().isInPictureInPictureMode()) {
            mLocalVideoView.setVisibility(mSession.isVideoOff() ? View.INVISIBLE : View.VISIBLE);
        }
        rearrangePeerViews(requireActivity(), mSession.isRemoteVideoLive());
    }

    @Override
    public void onStop() {
        super.onStop();
        Activity activity = requireActivity();
        boolean pip = activity.isInPictureInPictureMode();
        boolean interactive = activity.getSystemService(PowerManager.class).isInteractive();
        boolean locked = activity.getSystemService(KeyguardManager.class).isKeyguardLocked();
        Log.i(TAG, "onStop: seq=" + (mCall != null ? mCall.getSeq() : -1) + ", PiP=" + pip
                + ", interactive=" + interactive + ", locked=" + locked);
        if (shouldClosePip(pip, interactive, locked, activity.isChangingConfigurations())) {
            close("PiP dismissed");
        }
    }

    // Locking the phone also stops a visible PiP activity. Keep its media and signaling alive.
    static boolean shouldClosePip(boolean pip, boolean interactive, boolean locked, boolean changingConfig) {
        return pip && interactive && !locked && !changingConfig;
    }

    public void enterPictureInPictureMode() {
        Activity activity = requireActivity();
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }

        // Aspect ratio must be between 0.418410 and 2.390000 (Android requirement).
        View view = getView();
        int width = view != null ? view.getWidth() : 1;
        int height = view != null ? view.getHeight() : 1;

        // Ensure dimensions are valid
        if (width <= 0) width = 1;
        if (height <= 0) height = 1;

        // Clamp aspect ratio to Android requirements
        float aspectRatio = (float) width / height;
        aspectRatio = Math.max(0.42f, Math.min(aspectRatio, 2.35f));

        PictureInPictureParams params = new PictureInPictureParams.Builder()
                .setAspectRatio(new Rational(Math.round(aspectRatio * 100), 100))
                .build();
        if (!activity.enterPictureInPictureMode(params)) {
            Log.w(TAG, "Failed to enter PiP mode");
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode) {
        Activity activity = requireActivity();
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }

        activity.runOnUiThread(() -> {
            if (isInPictureInPictureMode) {
                // Hide controls and UI elements in PiP mode
                mToggleSpeakerphoneBtn.setVisibility(View.GONE);
                mToggleCameraBtn.setVisibility(View.GONE);
                mToggleMicBtn.setVisibility(View.GONE);
                mHangupBtn.setVisibility(View.GONE);
                mPeerName.setVisibility(View.GONE);
                mLocalVideoView.setVisibility(View.GONE);
                mExitFullscreenBtn.setVisibility(View.GONE);
            } else {
                // Show controls when exiting PiP mode
                mToggleSpeakerphoneBtn.setVisibility(View.VISIBLE);
                mToggleCameraBtn.setVisibility(View.VISIBLE);
                mToggleMicBtn.setVisibility(View.VISIBLE);
                mHangupBtn.setVisibility(View.VISIBLE);
                mPeerName.setVisibility(View.VISIBLE);
                if (mRemoteVideoView.getVisibility() != View.VISIBLE) {
                    mPeerAvatar.setVisibility(View.VISIBLE);
                }
                if (mSession != null && !mSession.isVideoOff()) {
                    mLocalVideoView.setVisibility(View.VISIBLE);
                }
                mExitFullscreenBtn.setVisibility(View.VISIBLE);
            }
        });
        rearrangePeerViews(activity, mArrangementVideoOn);
    }

    @SuppressLint("UnsafeOptInUsageError")
    private void toggleSpeakerphone(FloatingActionButton b) {
        boolean isEnabled = TindroidApp.isSpeakerphoneOn();
        if (TindroidApp.setSpeakerphoneOn(!isEnabled)) {
            b.setImageResource(!isEnabled ? R.drawable.ic_volume_up : R.drawable.ic_volume_off);
        }
    }

    private void rearrangePeerViews(final Activity activity, boolean remoteVideoLive) {
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) {
                return;
            }
            mArrangementVideoOn = remoteVideoLive;

            ConstraintSet cs = new ConstraintSet();
            cs.clone(mLayout);
            if (remoteVideoLive) {
                // Video feed from peer is active.
                cs.removeFromVerticalChain(R.id.peerName);
                cs.connect(R.id.peerName, ConstraintSet.BOTTOM, R.id.callControlsPanel, ConstraintSet.TOP, 0);
                cs.setHorizontalBias(R.id.peerName, 0.05f);
                cs.applyTo(mLayout);

                mPeerName.setElevation(8);
                mPeerAvatar.setVisibility(View.INVISIBLE);
                mRemoteVideoView.setVisibility(View.VISIBLE);
                mLayout.setBackgroundTintMode(PorterDuff.Mode.CLEAR);
            } else {
                // Peer video is not available. Show avatar instead.
                int avatarSize = (int) (Math.min(mLayout.getWidth(), mLayout.getHeight()) * 0.33f);
                ConstraintLayout.LayoutParams lp =
                        (ConstraintLayout.LayoutParams) mPeerAvatar.getLayoutParams();
                lp.width = avatarSize;
                lp.height = avatarSize;
                mPeerAvatar.setLayoutParams(lp);

                if (activity.isInPictureInPictureMode()) {
                    mLayout.setBackgroundColor(Color.DKGRAY);
                    // Move guideline to the middle.
                    cs.setGuidelinePercent(R.id.guidelineOneThird, 0.5f);
                } else {
                    mLayout.setBackgroundResource(R.drawable.message_view_bkg);
                    cs.setGuidelinePercent(R.id.guidelineOneThird, 0.33f);
                    cs.removeFromVerticalChain(R.id.peerName);
                    cs.connect(R.id.peerName, ConstraintSet.TOP, R.id.imageAvatar, ConstraintSet.BOTTOM, 6);
                    cs.setHorizontalBias(R.id.peerName, 0.5f);
                    cs.applyTo(mLayout);
                }
                cs.applyTo(mLayout);

                mPeerName.setElevation(0);
                mPeerAvatar.setVisibility(View.VISIBLE);
                if (mRemoteVideoView != null) {
                    mRemoteVideoView.setVisibility(View.INVISIBLE);
                }
            }
        });
    }

}
