package co.tinode.tindroid;

import android.content.pm.ServiceInfo;

import androidx.lifecycle.Lifecycle;

import org.junit.After;
import org.junit.Test;

import co.tinode.tinodesdk.model.MsgServerInfo;

import static org.junit.Assert.*;

public class CallLifecycleTest {
    private static final Lifecycle.State STOPPED = Lifecycle.State.CREATED;

    @After
    public void clearCall() {
        Cache.releaseCall(Cache.getCallInProgress());
    }

    @Test
    public void backgroundDisconnectWaitsForIncomingCallEvenWithoutTelecom() {
        assertTrue(Cache.shouldDisconnect(STOPPED));
        assertTrue(Cache.prepareNewCall("usrPeer", 185, null));
        CallInProgress call = Cache.getCallInProgress();
        assertFalse(Cache.shouldDisconnect(STOPPED)); // Ringing.
        Cache.setCallConnected();
        assertFalse(Cache.shouldDisconnect(STOPPED));
        assertTrue(Cache.releaseCall(call));
        assertTrue(Cache.shouldDisconnect(STOPPED));
        assertFalse(Cache.releaseCall(call));
    }

    @Test
    public void returningToForegroundCancelsDeferredDisconnect() {
        assertTrue(Cache.prepareNewCall("usrPeer", 0, null));
        assertFalse(Cache.shouldDisconnect(STOPPED)); // Waiting for invitation sequence.
        Cache.setCallActive("usrPeer", 185);
        Cache.setCallConnected();
        assertFalse(Cache.shouldDisconnect(STOPPED));
        assertTrue(Cache.releaseCall(Cache.getCallInProgress()));
        assertFalse(Cache.shouldDisconnect(Lifecycle.State.STARTED));
        assertFalse(Cache.shouldDisconnect(Lifecycle.State.RESUMED));
        assertTrue(Cache.shouldDisconnect(STOPPED));
    }

    @Test
    public void delayedCleanupCannotReleaseNextCallOnSameTopic() {
        assertTrue(Cache.prepareNewCall("usrPeer", 185, null));
        CallInProgress previous = Cache.getCallInProgress();
        assertTrue(Cache.releaseCall(previous));
        assertTrue(Cache.prepareNewCall("usrPeer", 186, null));
        CallInProgress current = Cache.getCallInProgress();
        assertFalse(Cache.releaseCall(previous));
        assertSame(current, Cache.getCallInProgress());
        assertFalse(Cache.shouldDisconnect(STOPPED));
    }

    @Test
    public void ringingCallMatchesDirectAndForwardedHangupsOnlyForItsOwnSequence() {
        assertTrue(Cache.prepareNewCall("usrPeer", 185, null));
        CallInProgress call = Cache.getCallInProgress();
        MsgServerInfo info = new MsgServerInfo();
        info.topic = "usrPeer";
        info.seq = 185;
        assertTrue(call.matches(info));
        info.topic = "me";
        info.src = "usrPeer";
        assertTrue(call.matches(info));
        info.src = "usrOther";
        assertFalse(call.matches(info));
        info.src = "usrPeer";
        info.seq = 184;
        assertFalse(call.matches(info));
    }

    @Test
    public void foregroundTypesFollowAndroidVersionAndActiveMedia() {
        int phone = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL;
        int mic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        int camera = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
        assertEquals(0, OngoingCallService.serviceTypes(28, true, true));
        assertEquals(phone, OngoingCallService.serviceTypes(29, true, true));
        assertEquals(mic, OngoingCallService.serviceTypes(30, false, false));
        assertEquals(mic | phone, OngoingCallService.serviceTypes(33, true, false));
        assertEquals(mic | camera, OngoingCallService.serviceTypes(36, false, true));
        assertEquals(mic | camera | phone, OngoingCallService.serviceTypes(36, true, true));
    }

    @Test
    public void notificationIdSurvivesInvitationButIsUniqueForEachCall() {
        CallInProgress call = new CallInProgress("usrPeer", 0, null);
        String id = call.id;
        call.setCallActive("usrPeer", 185);
        assertEquals(id, call.id);
        assertNotEquals(id, new CallInProgress("usrPeer", 0, null).id);
    }

    @Test
    public void screenOffOrKeyguardDoesNotDismissPip() {
        assertFalse(CallFragment.shouldClosePip(true, false, false, false));
        assertFalse(CallFragment.shouldClosePip(true, false, true, false));
        assertFalse(CallFragment.shouldClosePip(true, true, true, false));
    }

    @Test
    public void closeOnlyOnInteractivePipDismissal() {
        assertTrue(CallFragment.shouldClosePip(true, true, false, false));
        assertFalse(CallFragment.shouldClosePip(false, true, false, false));
        assertFalse(CallFragment.shouldClosePip(true, true, false, true));
    }
}
