package co.tinode.tindroid;

import android.telecom.CallAudioState;
import android.telecom.Connection;
import android.telecom.DisconnectCause;

import java.util.UUID;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import co.tinode.tindroid.services.CallConnection;
import co.tinode.tinodesdk.Tinode;
import co.tinode.tinodesdk.model.MsgServerInfo;

/**
 * Struct to hold video call metadata.
 */
public class CallInProgress {
    // Call topic.
    private final String mTopic;
    // Outgoing calls don't have a server sequence until the invitation is published.
    final String id = UUID.randomUUID().toString();
    private volatile CallSession mSession;
    private boolean mEnded;
    // Telephony connection.
    private CallConnection mConnection;
    // Call seq id.
    private volatile int mSeq;
    // True if this call is established and connected between this client and the peer.
    private volatile boolean mConnected = false;
    // True if the call is outgoing.
    private final boolean mIsOutgoing;

    public CallInProgress(@NonNull String topic, int seq, @Nullable CallConnection conn) {
        mTopic = topic;
        mSeq = seq;
        // Incoming calls will have a seq id.
        mIsOutgoing = seq == 0;
        mConnection = conn;
    }

    public boolean isOutgoingCall() {
        return mIsOutgoing;
    }

    int getSeq() {
        return mSeq;
    }

    String getTopic() {
        return mTopic;
    }

    @Nullable
    CallSession getSession() {
        return mSession;
    }

    synchronized boolean installSession(@NonNull CallSession session) {
        if (mEnded || mSession != null) {
            return false;
        }
        mSession = session;
        return true;
    }

    synchronized boolean ownsConnection(CallConnection connection) {
        return mConnection != null && mConnection == connection;
    }

    /**
     * Associates the Telecom connection with this call when it was initially created without one.
     * A second connection must not replace the connection already owned by the call.
     */
    public synchronized boolean attachConnection(@Nullable CallConnection connection) {
        if (connection == null || mConnection == connection) {
            return true;
        }
        if (mConnection == null) {
            mConnection = connection;
            return true;
        }
        return false;
    }

    public synchronized void setCallActive(@NonNull String topic, int seqId) {
        if (mTopic.equals(topic) && (mSeq == 0 || mSeq == seqId)) {
            mSeq = seqId;
            if (mConnection != null) {
                mConnection.setActive();
            }
        } else {
            // Keep this fatal as an invariant violation, but include actionable context.
            final int connState = mConnection != null ? mConnection.getState() : -1;
            throw new IllegalArgumentException("Call seq is already assigned (inconsistent activate)" +
                    " existing={topic='" + mTopic + "', seq=" + mSeq +
                    ", outgoing=" + mIsOutgoing + ", connected=" + mConnected +
                    ", connState=" + connState + "}" +
                    " new={topic='" + topic + "', seq=" + seqId + "}" +
                    " thread='" + Thread.currentThread().getName() + "'");
        }
    }

    public synchronized void setCallConnected() {
        if (mEnded) {
            return;
        }
        mConnected = true;
        if (mConnection != null && mConnection.getState() == Connection.STATE_INITIALIZING) {
            mConnection.setInitialized();
        }
    }

    public synchronized void endCall() {
        mEnded = true;
        mConnected = false;
        if (mConnection != null) {
            if (mConnection.getState() != Connection.STATE_DISCONNECTED) {
                mConnection.setDisconnected(new DisconnectCause(DisconnectCause.LOCAL));
            }
            mConnection.destroy();
            mConnection = null;
        }
    }

    public boolean isConnectionUseful() {
        return mConnection != null && mConnection.getState() != Connection.STATE_DISCONNECTED;
    }

    public boolean setAudioRoute(int route) {
        if (mConnection != null) {
            mConnection.setAudioRoute(route);
            return true;
        }
        return false;
    }

    public int getAudioRoute() {
        CallAudioState state = mConnection != null ? mConnection.getCallAudioState() : null;
        return state != null ? state.getRoute() : CallAudioState.ROUTE_EARPIECE;
    }

    public boolean equals(String topic, int seq) {
        return mTopic.equals(topic) && mSeq == seq;
    }

    boolean matches(MsgServerInfo info) {
        return info.seq != null && equals(Tinode.TOPIC_ME.equals(info.topic) ? info.src : info.topic, info.seq);
    }

    public boolean isConnected() {
        return mConnected;
    }

    public boolean isTopicInCall(@NonNull String topic) {
        return mTopic.equals(topic);
    }

    @Override
    @NonNull
    public String toString() {
        return mTopic + ":" + mSeq + "@" + mConnection;
    }
}
