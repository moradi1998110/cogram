package org.telegram.cogram;

import android.content.Context;
import android.media.AudioManager;
import android.os.Build;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.voip.VideoCapturerDevice;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_phone;
import org.telegram.tgnet.tl.TL_update;
import org.webrtc.VideoSink;

import java.lang.ref.WeakReference;
import java.util.EnumSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.Set;

import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Contact;
import eu.siacs.conversations.services.CallIntegration;
import eu.siacs.conversations.services.ExternalCallUi;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.jingle.JingleRtpConnection;
import eu.siacs.conversations.xmpp.jingle.Media;
import eu.siacs.conversations.xmpp.jingle.RtpCapability;
import eu.siacs.conversations.xmpp.jingle.RtpEndUserState;
import eu.siacs.conversations.xmpp.manager.JingleManager;

/**
 * Carries one-to-one calls between Telegram's call service and the engine's Jingle calls. Telegram's
 * phone requests become Jingle actions, and Jingle states come back as Telegram call updates, so
 * Telegram's call screen, ringing and notifications work unchanged.
 */
final class XmppCalls implements XmppConnectionService.OnJingleRtpConnectionUpdate {

    interface Peers {
        long peerId(Jid address);

        String address(long peerId);

        void push(TLRPC.Updates updates, long peerId);

        /** A call ended on this phone; the reason tells a declined call from a missed or cancelled one. */
        void callEnded(String sessionId, String reason);
    }

    static final String REASON_BUSY = "busy";
    static final String REASON_MISSED = "missed";
    static final String REASON_DISCONNECT = "disconnect";
    static final String REASON_HANGUP = "hangup";

    private static final class Call {
        final long id;
        // The engine keys a session by the full address of the device on the other end, which an
        // outgoing call learns only when that device answers, so this follows the engine's updates.
        volatile Jid with;
        final long peerId;
        final boolean outgoing;
        final boolean video;
        volatile String sessionId;
        volatile boolean started;
        volatile boolean finished;
        volatile XmppCallInstance instance;

        Call(long id, Jid with, long peerId, boolean outgoing, boolean video) {
            this.id = id;
            this.with = with;
            this.peerId = peerId;
            this.outgoing = outgoing;
            this.video = video;
        }
    }

    private final XmppConnectionService service;
    private final Account account;
    private final long selfId;
    private final Peers peers;
    // Engine threads report call states while holding the engine's locks, and this class calls back into the
    // engine. A lock of its own taken on both paths deadlocks, so calls live in a concurrent map instead.
    private final Map<Long, Call> calls = new ConcurrentHashMap<>();

    XmppCalls(XmppConnectionService service, Account account, long selfId, Peers peers) {
        this.service = service;
        this.account = account;
        this.selfId = selfId;
        this.peers = peers;
        ExternalCallUi.enable(VideoCapturerDevice.getEglBase().getEglBaseContext());
        service.setOnRtpConnectionUpdateListener(this);
    }

    /** Whether the contact's client answers audio or video calls, which decides Telegram's call buttons. */
    static RtpCapability.Capability capability(Contact contact) {
        return RtpCapability.checkWithFallback(contact);
    }

    /**
     * Whether a phone call or another app's call is going on, which the audio mode and the microphone tell
     * without a permission. Only a call in progress counts: the system may set the ringtone mode for our own
     * incoming call. The communication mode alone is not enough, since our last call keeps it for a moment
     * after it ends, our live stream player sets it, and some apps leave it set after their calls; another
     * app's call also records the microphone.
     */
    static boolean otherCallActive() {
        AudioManager audio = (AudioManager) ApplicationLoader.applicationContext.getSystemService(Context.AUDIO_SERVICE);
        int mode = audio == null ? AudioManager.MODE_NORMAL : audio.getMode();
        if (mode == AudioManager.MODE_IN_CALL) {
            return true;
        }
        if (mode != AudioManager.MODE_IN_COMMUNICATION) {
            return false;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return true;
        }
        try {
            return !audio.getActiveRecordingConfigurations().isEmpty();
        } catch (RuntimeException e) {
            FileLog.e(e);
            return false;
        }
    }

    /** Whether a phone call is going on, during which our own call sounds would play into it. */
    static boolean phoneCallActive() {
        AudioManager audio = (AudioManager) ApplicationLoader.applicationContext.getSystemService(Context.AUDIO_SERVICE);
        return audio != null && audio.getMode() == AudioManager.MODE_IN_CALL;
    }

    private JingleManager jingle() {
        return account.getXmppConnection().getManager(JingleManager.class);
    }

    private static int now() {
        return (int) (System.currentTimeMillis() / 1000);
    }

    private static long callId(String sessionId) {
        return (sessionId.hashCode() & 0x7fffffffL) | 0x100000000L;
    }

    private Call findBySession(String sessionId) {
        for (Call call : calls.values()) {
            if (sessionId.equals(call.sessionId)) {
                return call;
            }
        }
        return null;
    }

    private JingleRtpConnection connection(Call call) {
        if (call.sessionId == null) {
            return null;
        }
        WeakReference<JingleRtpConnection> reference = jingle().findJingleRtpConnection(call.with, call.sessionId);
        JingleRtpConnection connection = reference == null ? null : reference.get();
        if (connection == null) {
            // Only one call runs at a time, so the ongoing one is ours when its session matches.
            JingleRtpConnection ongoing = jingle().getOngoingRtpConnection();
            if (ongoing != null && call.sessionId.equals(ongoing.getId().sessionId)) {
                connection = ongoing;
            }
        }
        return connection;
    }

    TL_phone.TL_phone_phoneCall requestCall(long peerId, boolean video) {
        String address = peers.address(peerId);
        if (address == null) {
            return null;
        }
        Jid with = Jid.of(address);
        Set<Media> media = video ? EnumSet.of(Media.AUDIO, Media.VIDEO) : EnumSet.of(Media.AUDIO);
        JingleManager.RtpSessionProposal proposal = jingle().proposeJingleRtpSession(with, media);
        if (proposal == null) {
            return null;
        }
        Call call = new Call(callId(proposal.getSessionId()), with.asBareJid(), peerId, true, video);
        call.sessionId = proposal.getSessionId();
        calls.put(call.id, call);
        return phoneCall(waiting(call, 0));
    }

    TL_phone.TL_phone_phoneCall acceptCall(long callId) {
        Call call = calls.get(callId);
        JingleRtpConnection connection = call == null ? null : connection(call);
        if (connection == null) {
            return null;
        }
        connection.acceptCall();
        return phoneCall(waiting(call, now()));
    }

    boolean receivedCall(long callId) {
        return calls.containsKey(callId);
    }

    /**
     * Ends the call in whatever stage it is: retracts our ringing, declines theirs or hangs up.
     * Returns the ended call, which Telegram must get back: declining from the incoming call
     * notification leaves Telegram holding the call until it learns that it ended, and until then
     * it answers every other call as busy and starts none.
     */
    TL_phone.PhoneCall discardCall(long callId, TLRPC.PhoneCallDiscardReason reason) {
        Call call = calls.get(callId);
        if (call == null) {
            TL_phone.TL_phoneCallDiscarded gone = new TL_phone.TL_phoneCallDiscarded();
            gone.id = callId;
            gone.access_hash = callId;
            gone.reason = reason;
            return gone;
        }
        call.finished = true;
        JingleRtpConnection connection = connection(call);
        try {
            if (connection != null && !call.outgoing && !call.started) {
                connection.rejectCall();
            } else if (connection != null) {
                connection.endCall();
            } else if (call.outgoing) {
                jingle().retractSessionProposal(call.with);
            }
        } catch (IllegalStateException e) {
            // The call may have ended on the other side at the same moment.
            FileLog.e(e);
        }
        // Declined here, whichever reason Telegram's decline button gives; Telegram itself still gets its
        // own reason back, as a busy one would play the busy tone to whoever declined.
        boolean declined = !call.outgoing && !call.started && !(reason instanceof TLRPC.TL_phoneCallDiscardReasonDisconnect);
        return discarded(call, reason, declined ? REASON_BUSY : reasonName(call, reason));
    }

    XmppCallInstance createInstance(long callId, VideoSink remoteSink) {
        Call call = calls.get(callId);
        JingleRtpConnection connection = call == null ? null : connection(call);
        if (connection == null) {
            return null;
        }
        call.instance = new XmppCallInstance(connection, remoteSink);
        RtpEndUserState state = connection.getEndUserState();
        if (state == RtpEndUserState.CONNECTED || state == RtpEndUserState.INCOMING_CONTENT_ADD) {
            call.instance.onConnected();
        }
        return call.instance;
    }

    @Override
    public void onJingleRtpConnectionUpdate(Account account, Jid with, String sessionId, RtpEndUserState state) {
        if (account != this.account) {
            return;
        }
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("cogram: call " + sessionId + " with " + with + " is " + state);
        }
        TL_phone.PhoneCall update = null;
        long peerId;
        Call call = findBySession(sessionId);
        if (call == null) {
            if (state != RtpEndUserState.INCOMING_CALL) {
                return;
            }
            call = incomingCall(with, sessionId);
            if (call == null) {
                return;
            }
            update = requested(call);
        } else if (call.finished) {
            return;
        } else {
            if (with.getResource() != null) {
                call.with = with;
            }
            update = onState(call, state);
        }
        peerId = call.peerId;
        if (update != null) {
            TL_update.TL_updatePhoneCall phoneCallUpdate = new TL_update.TL_updatePhoneCall();
            phoneCallUpdate.phone_call = update;
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            updates.updates.add(phoneCallUpdate);
            updates.date = now();
            peers.push(updates, peerId);
        }
    }

    @Override
    public void onAudioDeviceChanged(CallIntegration.AudioDevice selectedAudioDevice, Set<CallIntegration.AudioDevice> availableAudioDevices) {
    }

    private Call incomingCall(Jid with, String sessionId) {
        WeakReference<JingleRtpConnection> reference = jingle().findJingleRtpConnection(with, sessionId);
        JingleRtpConnection connection = reference == null ? null : reference.get();
        if (connection == null) {
            return null;
        }
        if (otherCallActive()) {
            // Ringing would cut into a phone call or another app's call. The caller hears busy, and the
            // chat shows the call as missed so it is not lost.
            Utilities.globalQueue.postRunnable(() -> {
                try {
                    connection.rejectCall();
                } catch (IllegalStateException e) {
                    FileLog.e(e);
                }
            });
            peers.callEnded(sessionId, REASON_MISSED);
            return null;
        }
        boolean video = connection.getMedia().contains(Media.VIDEO);
        Call call = new Call(callId(sessionId), with, peers.peerId(with.asBareJid()), false, video);
        call.sessionId = sessionId;
        calls.put(call.id, call);
        return call;
    }

    /** Turns a Jingle state into the Telegram call update that moves Telegram's call service along. */
    private TL_phone.PhoneCall onState(Call call, RtpEndUserState state) {
        switch (state) {
            case RINGING:
                return call.outgoing ? waiting(call, now()) : null;
            case CONNECTING:
            case ACCEPTING_CALL:
                return start(call);
            case CONNECTED:
                TL_phone.PhoneCall started = start(call);
                if (call.instance != null) {
                    call.instance.onConnected();
                }
                return started;
            case INCOMING_CONTENT_ADD:
                // The other side turned its camera on in a voice call. Until the request is answered no
                // video flows either way, and Telegram shows the other side's video without asking.
                if (call.instance != null) {
                    call.instance.onConnected();
                }
                return null;
            case RECONNECTING:
                if (call.instance != null) {
                    call.instance.onReconnecting();
                }
                return null;
            case DECLINED_OR_BUSY:
                return discarded(call, new TLRPC.TL_phoneCallDiscardReasonBusy());
            case RETRACTED:
                return discarded(call, new TLRPC.TL_phoneCallDiscardReasonMissed());
            case ENDED:
            case ENDING_CALL:
                return discarded(call, new TLRPC.TL_phoneCallDiscardReasonHangup());
            case CONTACT_OFFLINE:
            case CONNECTIVITY_ERROR:
            case CONNECTIVITY_LOST_ERROR:
            case NO_INTERNET:
            case APPLICATION_ERROR:
                return discarded(call, new TLRPC.TL_phoneCallDiscardReasonDisconnect());
            case SECURITY_ERROR:
                AndroidUtilities.runOnUIThread(() -> Toast.makeText(ApplicationLoader.applicationContext,
                        LocaleController.getString(R.string.PhogramCallNotVerified), Toast.LENGTH_LONG).show());
                return discarded(call, new TLRPC.TL_phoneCallDiscardReasonDisconnect());
            default:
                return null;
        }
    }

    /** The first sign that media is being negotiated tells Telegram to create its call engine. */
    private TL_phone.PhoneCall start(Call call) {
        if (call.started || connection(call) == null) {
            return null;
        }
        call.started = true;
        TL_phone.TL_phoneCall phoneCall = new TL_phone.TL_phoneCall();
        fill(call, phoneCall);
        phoneCall.start_date = now();
        phoneCall.protocol = protocol();
        return phoneCall;
    }

    private TL_phone.PhoneCall discarded(Call call, TLRPC.PhoneCallDiscardReason reason) {
        return discarded(call, reason, reasonName(call, reason));
    }

    private TL_phone.PhoneCall discarded(Call call, TLRPC.PhoneCallDiscardReason reason, String recorded) {
        call.finished = true;
        if (calls.remove(call.id) != null && call.sessionId != null) {
            peers.callEnded(call.sessionId, recorded);
        }
        TL_phone.TL_phoneCallDiscarded phoneCall = new TL_phone.TL_phoneCallDiscarded();
        fill(call, phoneCall);
        phoneCall.reason = reason;
        return phoneCall;
    }

    /**
     * What the call's entry in the chat says. An incoming call declined here reads "Declined call" and
     * rings no notification; one the caller gave up on reads "Missed call"; our own call that nobody
     * answered reads "Cancelled call".
     */
    private static String reasonName(Call call, TLRPC.PhoneCallDiscardReason reason) {
        if (reason instanceof TLRPC.TL_phoneCallDiscardReasonBusy) {
            return REASON_BUSY;
        }
        if (reason instanceof TLRPC.TL_phoneCallDiscardReasonDisconnect) {
            return REASON_DISCONNECT;
        }
        if (reason instanceof TLRPC.TL_phoneCallDiscardReasonHangup && call.started) {
            return REASON_HANGUP;
        }
        return REASON_MISSED;
    }

    private TL_phone.PhoneCall requested(Call call) {
        TL_phone.phoneCallRequested phoneCall = new TL_phone.phoneCallRequested();
        fill(call, phoneCall);
        phoneCall.g_a_hash = new byte[32];
        phoneCall.protocol = protocol();
        return phoneCall;
    }

    private TL_phone.PhoneCall waiting(Call call, int receiveDate) {
        TL_phone.TL_phoneCallWaiting phoneCall = new TL_phone.TL_phoneCallWaiting();
        fill(call, phoneCall);
        phoneCall.receive_date = receiveDate;
        phoneCall.protocol = protocol();
        return phoneCall;
    }

    private void fill(Call call, TL_phone.PhoneCall phoneCall) {
        phoneCall.id = call.id;
        phoneCall.access_hash = call.id;
        phoneCall.date = now();
        phoneCall.admin_id = call.outgoing ? selfId : call.peerId;
        phoneCall.participant_id = call.outgoing ? call.peerId : selfId;
        phoneCall.video = call.video;
    }

    private static TL_phone.TL_phoneCallProtocol protocol() {
        TL_phone.TL_phoneCallProtocol protocol = new TL_phone.TL_phoneCallProtocol();
        protocol.udp_p2p = true;
        protocol.library_versions.add("xmpp");
        return protocol;
    }

    private static TL_phone.TL_phone_phoneCall phoneCall(TL_phone.PhoneCall call) {
        TL_phone.TL_phone_phoneCall result = new TL_phone.TL_phone_phoneCall();
        result.phone_call = call;
        return result;
    }
}
