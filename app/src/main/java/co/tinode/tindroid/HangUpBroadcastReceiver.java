package co.tinode.tindroid;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import co.tinode.tinodesdk.Tinode;
import co.tinode.tinodesdk.Topic;

/**
 * Receives broadcasts to hang up or decline video/audio call.
 */
public class HangUpBroadcastReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Const.INTENT_ACTION_CALL_CLOSE.equals(intent.getAction())) {
            String topicName = intent.getStringExtra(Const.INTENT_EXTRA_TOPIC);
            topicName = Tinode.parseTinodeUrl(topicName);
            int seq = intent.getIntExtra(Const.INTENT_EXTRA_SEQ, -1);
            CallInProgress call = Cache.getCallInProgress();
            if (call != null && !call.equals(topicName, seq)) {
                return;
            }
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            nm.cancel(CallManager.NOTIFICATION_TAG_INCOMING_CALL, 0);
            if (call == null) {
                return;
            }
            Topic topic = Cache.getTinode().getTopic(topicName);
            if (topic != null && seq > 0) {
                // Send message to server that the call is declined.
                topic.videoCallHangUp(seq);
            }
            Cache.endCallInProgress(call, "close broadcast");
        }
    }
}
