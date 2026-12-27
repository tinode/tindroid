package co.tinode.tindroid;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.Person;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

/** Foreground lifetime for one live WebRTC session. Incoming ringing uses CallManager instead. */
public final class OngoingCallService extends Service {
    private static final String TAG = "OngoingCallService";
    private static final String CHANNEL = "ongoing_calls";
    private static final int NOTIFICATION_ID = 104;

    private CallSession mSession;
    private int mStartId;

    static void start(Context context, CallSession session) {
        Intent intent = new Intent(context, OngoingCallService.class)
                .putExtra(Const.INTENT_EXTRA_CALL_ID, session.call.id);
        try {
            ContextCompat.startForegroundService(context, intent);
        } catch (IllegalStateException | SecurityException e) {
            Log.e(TAG, "Cannot start call service", e);
            Toast.makeText(context, R.string.unable_to_place_call, Toast.LENGTH_LONG).show();
            session.hangUp("foreground service start denied");
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                getString(R.string.ongoing_calls), NotificationManager.IMPORTANCE_LOW);
        channel.setSound(null, null);
        channel.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        mStartId = startId;
        CallInProgress call = Cache.getCallInProgress();
        String id = intent == null ? null : intent.getStringExtra(Const.INTENT_EXTRA_CALL_ID);
        if (call == null || !call.id.equals(id) || call.getSession() == null) {
            // The user may have hung up before Android delivered the start request.
            if (mSession == null) {
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (mSession != call.getSession()) {
            mSession = call.getSession();
            if (promote(mSession, !mSession.isVideoOff())) {
                mSession.start(this);
            } else {
                Toast.makeText(this, R.string.unable_to_place_call, Toast.LENGTH_LONG).show();
                CallSession failed = mSession;
                finishSession(failed);
                failed.hangUp("foreground promotion denied");
            }
        }
        return START_NOT_STICKY;
    }

    // The SDK level is passed explicitly so all platform combinations can be unit tested.
    @SuppressLint("InlinedApi")
    static int serviceTypes(int sdk, boolean telecom, boolean video) {
        int types = 0;
        if (sdk >= Build.VERSION_CODES.Q && telecom) {
            types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL;
        }
        if (sdk >= Build.VERSION_CODES.R) {
            types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            if (video) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
            }
        }
        return types;
    }

    boolean promote(CallSession session, boolean video) {
        if (session != mSession) {
            return false;
        }
        try {
            int types = serviceTypes(Build.VERSION.SDK_INT, session.call.isConnectionUseful(), video);
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(session, video), types);
            return true;
        } catch (SecurityException | IllegalStateException | IllegalArgumentException e) {
            Log.e(TAG, "Cannot promote call service", e);
            return false;
        }
    }

    private Notification notification(CallSession session, boolean video) {
        // Keep actions valid while toggling video, but never reuse one for a later call.
        Uri identity = Uri.fromParts("tindroid-call", session.call.id, null);
        int flags = PendingIntent.FLAG_IMMUTABLE;
        Intent open = new Intent(this, CallActivity.class)
                .setData(identity)
                .setAction(CallActivity.INTENT_ACTION_CALL_RESUME)
                .putExtra(Const.INTENT_EXTRA_CALL_ID, session.call.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Intent end = new Intent(this, HangUpBroadcastReceiver.class)
                .setData(identity)
                .setAction(Const.INTENT_ACTION_CALL_CLOSE)
                .putExtra(Const.INTENT_EXTRA_CALL_ID, session.call.id);
        PendingIntent hangUp = PendingIntent.getBroadcast(this, NOTIFICATION_ID, end, flags);
        Person peer = new Person.Builder().setName(session.peerName).build();
        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_call_white)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setContentIntent(PendingIntent.getActivity(this, NOTIFICATION_ID, open, flags))
                .setContentText(getString(video ? R.string.tinode_video_call : R.string.tinode_audio_call))
                .setStyle(NotificationCompat.CallStyle.forOngoingCall(peer, hangUp).setIsVideo(video))
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build();
    }

    void finishSession(CallSession session) {
        if (mSession == session) {
            mSession = null;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(mStartId);
        }
    }

    @Override
    public void onDestroy() {
        CallSession session = mSession;
        mSession = null;
        if (session != null) {
            session.hangUp("call service destroyed");
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
