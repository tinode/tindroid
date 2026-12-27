package co.tinode.tindroid;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.PowerManager;
import android.util.Log;
import android.view.WindowManager;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentTransaction;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;
import co.tinode.tindroid.media.VxCard;
import co.tinode.tinodesdk.AlreadySubscribedException;
import co.tinode.tinodesdk.ComTopic;
import co.tinode.tinodesdk.PromisedReply;
import co.tinode.tinodesdk.Tinode;
import co.tinode.tinodesdk.Topic;
import co.tinode.tinodesdk.model.ServerMessage;

public class CallActivity extends BaseActivity  {
    private static final String TAG = "CallActivity";

    static final String FRAGMENT_ACTIVE = "active_call";
    static final String FRAGMENT_INCOMING = "incoming_call";

    public static final String INTENT_ACTION_CALL_INCOMING = "tindroidx.intent.action.call.INCOMING";
    public static final String INTENT_ACTION_CALL_START = "tindroidx.intent.action.call.START";
    static final String INTENT_ACTION_CALL_RESUME = "tindroidx.intent.action.call.RESUME";

    private boolean mTurnScreenOffWhenDone;

    private Tinode mTinode;

    private String mTopicName;
    private int mSeq;
    private CallInProgress mCall;
    private ComTopic<VxCard> mTopic;
    private EventListener mLoginListener;

    private final BroadcastReceiver mFinishCallBroadcastReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (mCall != null && mCall.equals(intent.getStringExtra(Const.INTENT_EXTRA_TOPIC),
                    intent.getIntExtra(Const.INTENT_EXTRA_SEQ, -1))) {
                finishCall();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        UiUtils.setupSystemToolbar(this);

        LocalBroadcastManager lbm = LocalBroadcastManager.getInstance(this);
        lbm.registerReceiver(mFinishCallBroadcastReceiver, new IntentFilter(Const.INTENT_ACTION_CALL_CLOSE));

        final Intent intent = getIntent();
        final String action = intent != null ? intent.getAction() : null;
        if (action == null) {
            Log.w(TAG, "No intent or no valid action, unable to proceed");
            finish();
            return;
        }

        mCall = Cache.getCallInProgress();
        String id = savedInstanceState == null ? intent.getStringExtra(Const.INTENT_EXTRA_CALL_ID)
                : savedInstanceState.getString(Const.INTENT_EXTRA_CALL_ID);
        boolean resume = INTENT_ACTION_CALL_RESUME.equals(action) ||
                (savedInstanceState != null && mCall != null && mCall.getSession() != null);
        if ((savedInstanceState != null || resume) &&
                (mCall == null || !mCall.id.equals(id) || (resume && mCall.getSession() == null))) {
            // A restored activity or an old notification must never start another call.
            mCall = null;
            finish();
            return;
        }
        mTopicName = resume ? mCall.getTopic() :
                Tinode.parseTinodeUrl(intent.getStringExtra(Const.INTENT_EXTRA_TOPIC));
        mSeq = resume ? mCall.getSeq() : intent.getIntExtra(Const.INTENT_EXTRA_SEQ, -1);
        if (mCall == null && INTENT_ACTION_CALL_INCOMING.equals(action) && mSeq > 0 && mTopicName != null) {
            // A notification can outlive the process that posted it.
            Cache.prepareNewCall(mTopicName, mSeq, null);
            mCall = Cache.getCallInProgress();
        }
        int expectedSeq = !resume && INTENT_ACTION_CALL_START.equals(action) ? 0 : mSeq;
        if (mCall == null || !mCall.equals(mTopicName, expectedSeq)) {
            // A stale notification must not take over a different call.
            mCall = null;
            finish();
            return;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.cancel(CallManager.NOTIFICATION_TAG_INCOMING_CALL, 0);
        mTinode = Cache.getTinode();
        // noinspection unchecked
        mTopic = (ComTopic<VxCard>) mTinode.getTopic(mTopicName);
        if (mTopic == null) {
            Log.e(TAG, "Invalid topic '" + mTopicName + "'");
            declineCall();
            return;
        }

        Cache.setSelectedTopicName(mTopicName);
        if (!resume) {
            mLoginListener = new EventListener();
            mTinode.addListener(mLoginListener);
        }

        Bundle args = new Bundle();
        args.putBoolean(Const.INTENT_EXTRA_CALL_AUDIO_ONLY,
                intent.getBooleanExtra(Const.INTENT_EXTRA_CALL_AUDIO_ONLY, false));
        String fragmentToShow;
        switch (resume ? INTENT_ACTION_CALL_RESUME : action) {
            case INTENT_ACTION_CALL_START:
            case INTENT_ACTION_CALL_RESUME:
                fragmentToShow = FRAGMENT_ACTIVE;
                break;
            case INTENT_ACTION_CALL_INCOMING:
                boolean accepted = intent.getBooleanExtra(Const.INTENT_EXTRA_CALL_ACCEPTED, false);
                fragmentToShow = accepted ? FRAGMENT_ACTIVE : FRAGMENT_INCOMING;
                break;

            default:
                Log.e(TAG, "Unknown call action '" + action + "'");
                finish();
                return;
        }
        setContentView(R.layout.activity_call);
        applyEdgeToEdgeInsets(findViewById(android.R.id.content));

        // Add back press handler
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                FragmentManager fm = getSupportFragmentManager();
                Fragment fragment = fm.findFragmentByTag(FRAGMENT_ACTIVE);

                if (fragment instanceof CallFragment callFragment) {
                    // Active call - enter PiP mode instead of closing
                    callFragment.enterPictureInPictureMode();
                } else {
                    // For incoming call fragment, use default behavior
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED |
                        WindowManager.LayoutParams.FLAG_ALLOW_LOCK_WHILE_SCREEN_ON |
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON |
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON |
                        WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);

        // Turn screen on and unlock.
        setShowWhenLocked(true);
        setTurnScreenOn(true);

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        mTurnScreenOffWhenDone = !pm.isInteractive();
        // Try to reconnect and subscribe.
        if (!resume) {
            topicAttach();
        }
        showFragment(fragmentToShow, args);
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        if (mCall != null) {
            outState.putString(Const.INTENT_EXTRA_CALL_ID, mCall.id);
        }
        super.onSaveInstanceState(outState);
    }

    @Override
    public void onDestroy() {
        if (mLoginListener != null) {
            mTinode.removeListener(mLoginListener);
        }
        mLoginListener = null;

        LocalBroadcastManager lbm = LocalBroadcastManager.getInstance(this);
        lbm.unregisterReceiver(mFinishCallBroadcastReceiver);

        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED |
                WindowManager.LayoutParams.FLAG_ALLOW_LOCK_WHILE_SCREEN_ON |
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON |
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON |
                WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);

        if (mTurnScreenOffWhenDone) {
            setShowWhenLocked(false);
            setTurnScreenOn(false);
        }

        super.onDestroy();
        if (isChangingConfigurations() || (mCall != null && mCall.getSession() != null)) {
            // The session keeps the topic attached and leaves it during final teardown.
            return;
        }
        Cache.endCallInProgress(mCall, "activity destroyed");
        CallInProgress current = Cache.getCallInProgress();
        if (mTopic != null && (current == null || !current.isTopicInCall(mTopicName))) {
            mTopic.leave();
        }
    }

    CallInProgress getCall() {
        return mCall;
    }

    void acceptCall() {
        Bundle args = new Bundle();
        args.putBoolean(Const.INTENT_EXTRA_CALL_AUDIO_ONLY,
                getIntent().getBooleanExtra(Const.INTENT_EXTRA_CALL_AUDIO_ONLY, false));
        showFragment(FRAGMENT_ACTIVE, args);
    }

    void declineCall() {
        // Send message to server that the call is declined.
        if (mTopic != null && mSeq > 0 && mCall == Cache.getCallInProgress()) {
            mTopic.videoCallHangUp(mSeq);
        }
        Cache.endCallInProgress(mCall, "declined");
        finish();
    }

    void finishCall() {
        finish();
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode,
                                              @NonNull Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);

        FragmentManager fm = getSupportFragmentManager();
        CallFragment fragment = (CallFragment) fm.findFragmentByTag(FRAGMENT_ACTIVE);
        if (fragment != null) {
            fragment.onPictureInPictureModeChanged(isInPictureInPictureMode);
        }
    }

    @Override
    public void onUserLeaveHint() {
        super.onUserLeaveHint();
        FragmentManager fm = getSupportFragmentManager();
        Fragment fragment = fm.findFragmentByTag(FRAGMENT_ACTIVE);
        if (fragment instanceof CallFragment callFragment) {
            callFragment.enterPictureInPictureMode();
        }
    }

    void showFragment(String tag, Bundle args) {
        if (isFinishing() || isDestroyed()) {
            return;
        }

        FragmentManager fm = getSupportFragmentManager();

        Fragment fragment = fm.findFragmentByTag(tag);
        if (fragment == null) {
            fragment = switch (tag) {
                case FRAGMENT_INCOMING -> new IncomingCallFragment();
                case FRAGMENT_ACTIVE -> new CallFragment();
                default -> throw new IllegalArgumentException("Failed to create fragment: unknown tag " + tag);
            };
        } else if (args == null) {
            // Retain old arguments.
            args = fragment.getArguments();
        }

        args = args != null ? args : new Bundle();
        args.putString(Const.INTENT_EXTRA_TOPIC, mTopicName);
        args.putInt(Const.INTENT_EXTRA_SEQ, mSeq);

        if (fragment.getArguments() != null) {
            fragment.getArguments().putAll(args);
        } else {
            fragment.setArguments(args);
        }

        FragmentTransaction trx = fm.beginTransaction();
        if (!fragment.isAdded()) {
            trx = trx.replace(R.id.contentFragment, fragment, tag)
                    .setTransition(FragmentTransaction.TRANSIT_FRAGMENT_OPEN);
        } else if (!fragment.isVisible()) {
            trx = trx.show(fragment);
        }

        if (!trx.isEmpty()) {
            trx.commit();
        }
    }

    private void topicAttach() {
        if (!mTinode.isAuthenticated()) {
            // If connection is not ready, wait for completion. This method will be called again
            // from the onLogin callback;
            Cache.getTinode().reconnectNow(true, false, false);
            return;
        }

        Topic.MetaGetBuilder builder = mTopic.getMetaGetBuilder()
                .withDesc()
                .withLaterData()
                .withDel();

        mTopic.subscribe(null, builder.build())
                .thenApply(new PromisedReply.SuccessListener<>() {
                    @Override
                    public PromisedReply<ServerMessage> onSuccess(ServerMessage result) {
                        mTopic.videoCallRinging(mSeq);
                        return null;
                    }
                })
                .thenCatch(new PromisedReply.FailureListener<>() {
                    @Override
                    public PromisedReply<ServerMessage> onFailure(Exception err) {
                        if (err instanceof AlreadySubscribedException) {
                            mTopic.videoCallRinging(mSeq);
                        } else {
                            Log.w(TAG, "Subscribe failed", err);
                            declineCall();
                        }
                        return null;
                    }
                });
    }

    private class EventListener implements Tinode.EventListener {
        @Override
        public void onLogin(int code, String txt) {
            if (code < ServerMessage.STATUS_MULTIPLE_CHOICES) {
                topicAttach();
            } else {
                declineCall();
            }
        }
    }
}
