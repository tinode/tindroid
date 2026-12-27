package co.tinode.tindroid;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;

import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.filters.SdkSuppress;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import co.tinode.tindroid.media.VxCard;
import co.tinode.tinodesdk.ComTopic;
import co.tinode.tinodesdk.PromisedReply;
import co.tinode.tinodesdk.Tinode;
import co.tinode.tinodesdk.model.Description;
import co.tinode.tinodesdk.model.Drafty;
import co.tinode.tinodesdk.model.MsgServerCtrl;
import co.tinode.tinodesdk.model.MsgServerInfo;
import co.tinode.tinodesdk.model.ServerMessage;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Real Android service, notification, activity and WebRTC initialization with local signaling. */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 28)
public class OngoingCallServiceTest {
    private static final String TOPIC = "usrTestCall";
    private final Context context = ApplicationProvider.getApplicationContext();

    private Notification ongoingCall() {
        for (StatusBarNotification item : context.getSystemService(NotificationManager.class).getActiveNotifications()) {
            Notification n = item.getNotification();
            if ((n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0 &&
                    Notification.CATEGORY_CALL.equals(n.category)) {
                return n;
            }
        }
        return null;
    }

    private static void await(BooleanSupplier condition) {
        long deadline = SystemClock.elapsedRealtime() + 10000;
        while (!condition.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(50);
        }
        assertTrue(condition.getAsBoolean());
    }

    @Test
    public void outgoingAudioCallSurvivesRecreationAndEndsFromNotificationWithoutActivity() throws Exception {
        runCall(true, false, null);
    }

    @Test
    public void videoCallReopensAndEndsOnRemoteHangUp() throws Exception {
        runCall(false, true, null);
    }

    // Opt in on an unlocked emulator with -e screenOff true. Use -e screenOffSeconds 150
    // to cover the original reported duration, checking packet flow every five seconds.
    @Test
    public void speakerphoneAudioFlowsWithScreenOffAndAfterActivityDestruction() throws Exception {
        assumeTrue("ranchu".equals(Build.HARDWARE));
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("screenOff")));
        try (LoopbackPeer peer = new LoopbackPeer()) {
            runCall(false, false, peer);
        }
    }

    private void checkScreenOff(UiAutomation automation, LoopbackPeer peer) throws Exception {
        PowerManager power = context.getSystemService(PowerManager.class);
        assertTrue(power.isInteractive());
        try {
            automation.executeShellCommand("input keyevent KEYCODE_SLEEP").close();
            await(() -> !power.isInteractive());
            SystemClock.sleep(2000);
            int seconds = Integer.parseInt(InstrumentationRegistry.getArguments()
                    .getString("screenOffSeconds", "5"));
            for (int elapsed = 0; elapsed < Math.max(5, seconds); elapsed += 5) {
                peer.assertReceivingAudio(5000);
                assertFalse(power.isInteractive());
                assertNotNull(ongoingCall());
            }
        } finally {
            automation.executeShellCommand("input keyevent KEYCODE_WAKEUP").close();
            await(power::isInteractive);
            automation.executeShellCommand("wm dismiss-keyguard").close();
        }
    }

    private void runCall(boolean outgoing, boolean video, LoopbackPeer peer) throws Exception {
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        automation.grantRuntimePermission(context.getPackageName(), Manifest.permission.RECORD_AUDIO);
        if (video) {
            automation.grantRuntimePermission(context.getPackageName(), Manifest.permission.CAMERA);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            automation.grantRuntimePermission(context.getPackageName(), Manifest.permission.POST_NOTIFICATIONS);
        }
        Tinode local = new Tinode("test", "test") {
            @Override
            public boolean isAuthenticated() {
                return true;
            }

            @Override
            public Object getServerParam(String key) {
                if ("iceServers".equals(key)) {
                    return Collections.singletonList(Collections.singletonMap("urls",
                            Collections.singletonList("stun:127.0.0.1:3478")));
                }
                return super.getServerParam(key);
            }
        };
        AtomicInteger accepts = new AtomicInteger();
        AtomicInteger invitations = new AtomicInteger();
        AtomicInteger offers = new AtomicInteger();
        AtomicInteger hangUps = new AtomicInteger();
        new ComTopic<VxCard>(local, TOPIC, new Description<>()) {
            { mAttached = 1; }

            @Override
            public PromisedReply<ServerMessage> publish(Drafty content, Map<String, Object> headers) {
                invitations.incrementAndGet();
                MsgServerCtrl ctrl = new MsgServerCtrl();
                ctrl.code = 200;
                ctrl.params = Collections.singletonMap("seq", 185);
                return new PromisedReply<>(new ServerMessage(ctrl));
            }

            @Override
            public void videoCallOffer(int seq, Object payload) {
                offers.incrementAndGet();
            }

            @Override
            public void videoCallAccept(int seq) {
                accepts.incrementAndGet();
            }

            @Override
            public void videoCallAnswer(int seq, Object payload) {
                peer.answer((CallSession.SDPAux) payload);
            }

            @Override
            public void videoCallICECandidate(int seq, Object payload) {
                if (peer != null) {
                    peer.addCandidate((CallSession.IceCandidateAux) payload);
                }
            }

            @Override
            public void videoCallHangUp(int seq) {
                hangUps.incrementAndGet();
            }
        };

        // Substitute only the SDK connection for the duration of this test.
        Field instance = Cache.class.getDeclaredField("sInstance");
        instance.setAccessible(true);
        Cache cache = (Cache) instance.get(null);
        Field connection = Cache.class.getDeclaredField("mTinode");
        connection.setAccessible(true);
        Object previous = connection.get(cache);
        assertNull(Cache.getCallInProgress());
        assertTrue(Cache.prepareNewCall(TOPIC, outgoing ? 0 : 185, null));
        CallInProgress call = Cache.getCallInProgress();
        try {
            connection.set(cache, local);
            Intent intent = outgoing ? new Intent(context, CallActivity.class)
                    .setAction(CallActivity.INTENT_ACTION_CALL_START)
                    .putExtra(Const.INTENT_EXTRA_TOPIC, TOPIC)
                    .putExtra(Const.INTENT_EXTRA_CALL_AUDIO_ONLY, !video)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    : CallManager.answerCallIntent(context, TOPIC, 185, !video);
            try (ActivityScenario<CallActivity> scenario = ActivityScenario.launch(intent)) {
                if (outgoing) {
                    await(() -> call.getSeq() == 185);
                    MsgServerInfo accept = new MsgServerInfo();
                    accept.what = "call";
                    accept.event = "accept";
                    accept.topic = TOPIC;
                    accept.seq = 185;
                    call.getSession().onInfoMessage(accept);
                    await(() -> offers.get() > 0);
                }
                await(() -> call.isConnected() && ongoingCall() != null);
                CallSession session = call.getSession();
                assertNotNull(session);
                assertEquals(!video, session.isVideoOff());
                if (peer != null) {
                    peer.connect(session);
                    scenario.onActivity(activity ->
                            assertTrue(activity.findViewById(R.id.toggleSpeakerphoneBtn).performClick()));
                    peer.assertReceivingAudio(1000);
                    checkScreenOff(automation, peer);
                    await(() -> scenario.getState() == Lifecycle.State.RESUMED);
                }
                scenario.recreate();
                scenario.onActivity(activity -> assertSame(session, activity.getCall().getSession()));
                // Finish directly. ActivityScenario.close() launches another activity, triggering PiP.
                scenario.onActivity(CallActivity::finish);
                await(() -> scenario.getState() == Lifecycle.State.DESTROYED);
            }

            SystemClock.sleep(1000); // Allow ProcessLifecycleOwner to deliver ON_STOP.
            if (peer != null) {
                peer.assertReceivingAudio(1500);
            }
            assertSame(call, Cache.getCallInProgress());
            assertEquals(outgoing ? 1 : 0, invitations.get());
            assertEquals(outgoing ? 0 : 1, accepts.get());
            assertEquals(0, hangUps.get());
            Notification n = ongoingCall();
            assertNotNull(n);
            assertNotNull(n.contentIntent);
            assertEquals(1, n.actions.length);
            if (video) {
                Intent resume = new Intent(context, CallActivity.class)
                        .setAction(CallActivity.INTENT_ACTION_CALL_RESUME)
                        .putExtra(Const.INTENT_EXTRA_CALL_ID, call.id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try (ActivityScenario<CallActivity> reopened = ActivityScenario.launch(resume)) {
                    reopened.onActivity(activity -> assertSame(call, activity.getCall()));
                    assertEquals(1, accepts.get());
                    MsgServerInfo end = new MsgServerInfo();
                    end.what = "call";
                    end.event = "hang-up";
                    end.topic = TOPIC;
                    end.seq = 185;
                    call.getSession().onInfoMessage(end);
                    await(() -> reopened.getState() == Lifecycle.State.DESTROYED);
                }
            } else {
                n.actions[0].actionIntent.send();
            }
            await(() -> Cache.getCallInProgress() == null && ongoingCall() == null);
            assertEquals(video ? 0 : 1, hangUps.get());
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> Cache.releaseCall(call));
            connection.set(cache, previous);
        }
    }
}
