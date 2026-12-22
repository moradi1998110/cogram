package org.telegram.cogram;

import android.content.Context;
import android.media.AudioManager;
import android.os.Build;
import android.telephony.PhoneStateListener;
import android.telephony.TelephonyManager;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.voip.Instance;
import org.telegram.messenger.voip.NativeInstance;
import org.webrtc.VideoSink;
import org.webrtc.VideoTrack;

import java.nio.charset.StandardCharsets;
import java.util.List;

import eu.siacs.conversations.xmpp.jingle.ContentAddition;
import eu.siacs.conversations.xmpp.jingle.JingleRtpConnection;
import eu.siacs.conversations.xmpp.jingle.Media;

/**
 * Stands in for Telegram's native call engine during an XMPP call. Telegram's call service and
 * screen talk to it exactly as to their own engine, and it drives the engine's Jingle connection.
 */
final class XmppCallInstance extends NativeInstance {

    private static final int SIGNAL_BARS_CONNECTED = 4;
    private static final int AUTH_KEY_LENGTH = 256;
    private static final int MAX_VIDEO_RETRIES = 10;
    private static final long VIDEO_RETRY_DELAY_MS = 500;

    private final JingleRtpConnection connection;
    private final VideoSink remoteSink;
    private VideoSink localSink;
    private VideoTrack attachedLocalTrack;
    private VideoTrack attachedRemoteTrack;
    private boolean established;
    private volatile boolean stopped;
    // Watches for a phone call answered during ours; used on the UI thread only.
    private Object phoneWatch;
    private boolean videoRequested;
    private int videoRetries;
    private volatile boolean microphoneMuted;
    private volatile Boolean videoWanted;

    XmppCallInstance(JingleRtpConnection connection, VideoSink remoteSink) {
        this.connection = connection;
        this.remoteSink = remoteSink;
        // A phone state listener needs a looper thread, and the UI thread keeps watching and unwatching in order.
        AndroidUtilities.runOnUIThread(this::watchPhoneCalls);
    }

    /** Whether the chat's encryption vouches for the call's keys; otherwise the emoji are the only check, and a weak one. */
    boolean isVerified() {
        return connection.isOmemoVerified();
    }

    /** A key both users derive the same way from the call's DTLS fingerprints, for Telegram's emoji. */
    byte[] encryptionKey() {
        List<String> fingerprints = connection.getDtlsFingerprints();
        byte[] text = String.join("\n", fingerprints).getBytes(StandardCharsets.UTF_8);
        byte[] key = new byte[AUTH_KEY_LENGTH];
        for (int block = 0; block * 32 < AUTH_KEY_LENGTH; block++) {
            byte[] input = new byte[text.length + 1];
            System.arraycopy(text, 0, input, 0, text.length);
            input[text.length] = (byte) block;
            byte[] hash = Utilities.computeSHA256(input, 0, input.length);
            System.arraycopy(hash, 0, key, block * 32, 32);
        }
        return key;
    }

    /** Runs on every update of a connected call, since media can be added or changed while it lasts. */
    void onConnected() {
        AndroidUtilities.runOnUIThread(() -> {
            acceptRemoteVideo();
            applyMedia();
            attachVideo();
            if (!established) {
                established = true;
                onSignalBarsUpdated(SIGNAL_BARS_CONNECTED);
                onStateUpdated(Instance.STATE_ESTABLISHED);
            }
        });
    }

    /**
     * Telegram shows the other side's video as soon as they turn their camera on, without asking,
     * so their request to add video is accepted at once. Our own camera stays off until turned on.
     */
    private void acceptRemoteVideo() {
        ContentAddition addition = connection.getPendingContentAddition();
        if (addition == null || addition.direction != ContentAddition.Direction.INCOMING) {
            return;
        }
        if (videoWanted == null) {
            videoWanted = false;
        }
        try {
            connection.acceptContentAdd(addition.summary);
        } catch (IllegalStateException e) {
            FileLog.e(e);
        }
    }

    /** An audio call gains video through a Jingle content addition, which the other side accepts. */
    private void addVideo() {
        // Telegram turns the camera on through two calls in a row, and the first one already asked.
        if (videoRequested || connection.getMedia().contains(Media.VIDEO) || !connection.isSwitchToVideoAvailable()) {
            applyMedia();
            return;
        }
        try {
            videoRequested = true;
            if (!connection.addMedia(Media.VIDEO)) {
                FileLog.e("cogram: could not add video to the call");
            }
        } catch (IllegalStateException e) {
            FileLog.e(e);
        }
    }

    void onReconnecting() {
        AndroidUtilities.runOnUIThread(() -> onStateUpdated(Instance.STATE_RECONNECTING));
    }

    /** Tracks appear once the peer connection exists, so sinks attach whenever they become available. */
    private void attachVideo() {
        if (stopped) {
            return;
        }
        VideoTrack remote = connection.getRemoteVideoTrack().orNull();
        if (remote != null && remote != attachedRemoteTrack) {
            remote.addSink(remoteSink);
            attachedRemoteTrack = remote;
        }
        VideoTrack local = connection.getLocalVideoTrack().orNull();
        if (localSink != null && local != null && local != attachedLocalTrack) {
            local.addSink(localSink);
            attachedLocalTrack = local;
        }
        boolean videoNegotiated = connection.getMedia().contains(Media.VIDEO);
        boolean remoteVideo = remote != null && videoNegotiated;
        onRemoteMediaStateUpdated(Instance.AUDIO_STATE_ACTIVE, remoteVideo ? Instance.VIDEO_STATE_ACTIVE : Instance.VIDEO_STATE_INACTIVE);
        if (videoNegotiated && (remote == null || localSink != null && local == null) && !stopped && videoRetries < MAX_VIDEO_RETRIES) {
            // A track can arrive after the last state update that announced it.
            videoRetries++;
            AndroidUtilities.runOnUIThread(this::attachVideo, VIDEO_RETRY_DELAY_MS);
        } else {
            videoRetries = 0;
        }
    }

    private void detachVideo() {
        try {
            if (attachedRemoteTrack != null) {
                attachedRemoteTrack.removeSink(remoteSink);
            }
            if (attachedLocalTrack != null && localSink != null) {
                attachedLocalTrack.removeSink(localSink);
            }
        } catch (RuntimeException e) {
            // The engine may already have disposed of the tracks when the call ended.
            FileLog.e(e);
        }
        attachedRemoteTrack = null;
        attachedLocalTrack = null;
    }

    /**
     * Answering a phone call takes the microphone and speaker from ours, so ours ends then rather than
     * going on in silence. Neither way of seeing it needs a permission.
     */
    private void watchPhoneCalls() {
        if (stopped) {
            return;
        }
        Context context = ApplicationLoader.applicationContext;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
                AudioManager.OnModeChangedListener listener = mode -> {
                    if (mode == AudioManager.MODE_IN_CALL) {
                        endConnection();
                    }
                };
                audio.addOnModeChangedListener(context.getMainExecutor(), listener);
                phoneWatch = listener;
            } else {
                TelephonyManager telephony = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
                PhoneStateListener listener = new PhoneStateListener() {
                    @Override
                    public void onCallStateChanged(int state, String number) {
                        if (state == TelephonyManager.CALL_STATE_OFFHOOK) {
                            endConnection();
                        }
                    }
                };
                telephony.listen(listener, PhoneStateListener.LISTEN_CALL_STATE);
                phoneWatch = listener;
            }
        } catch (RuntimeException e) {
            FileLog.e(e);
        }
    }

    private void unwatchPhoneCalls() {
        Context context = ApplicationLoader.applicationContext;
        try {
            if (phoneWatch instanceof PhoneStateListener) {
                ((TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE)).listen((PhoneStateListener) phoneWatch, PhoneStateListener.LISTEN_NONE);
            } else if (phoneWatch != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ((AudioManager) context.getSystemService(Context.AUDIO_SERVICE)).removeOnModeChangedListener((AudioManager.OnModeChangedListener) phoneWatch);
            }
        } catch (RuntimeException e) {
            FileLog.e(e);
        }
        phoneWatch = null;
    }

    /**
     * Ends the engine's call unless it already ended. Telegram can stop its side without asking the
     * engine to end the call, which would leave our microphone streaming to the other side.
     */
    private void endConnection() {
        Utilities.globalQueue.postRunnable(() -> {
            if (connection.isTerminated()) {
                return;
            }
            try {
                connection.endCall();
            } catch (IllegalStateException e) {
                FileLog.e(e);
            }
        });
    }

    @Override
    public Instance.FinalState stop() {
        stopped = true;
        AndroidUtilities.runOnUIThread(this::unwatchPhoneCalls);
        detachVideo();
        endConnection();
        return new Instance.FinalState(null, "", new Instance.TrafficStats(0, 0, 0, 0), false);
    }

    /**
     * Telegram sets the microphone and camera as soon as the call starts, before the engine has
     * created the tracks, so the wanted state is kept and applied again once the call connects.
     */
    private void applyMedia() {
        try {
            connection.setMicrophoneEnabled(!microphoneMuted);
        } catch (IllegalStateException e) {
            // No audio track yet; applied again on connect.
        }
        if (videoWanted != null) {
            try {
                connection.setVideoEnabled(videoWanted);
            } catch (IllegalStateException e) {
                // No video track yet; applied again on connect.
            }
        }
    }

    @Override
    public void setMuteMicrophone(boolean muteMicrophone) {
        microphoneMuted = muteMicrophone;
        applyMedia();
    }

    @Override
    public void setupOutgoingVideo(VideoSink localSink, int type) {
        this.localSink = localSink;
        videoWanted = true;
        if (established) {
            addVideo();
        } else {
            applyMedia();
        }
        if (established) {
            attachVideo();
        }
    }

    @Override
    public void setupOutgoingVideoCreated(long videoCapturer) {
    }

    @Override
    public void setVideoState(int videoState) {
        videoWanted = videoState == Instance.VIDEO_STATE_ACTIVE;
        if (videoWanted && established) {
            addVideo();
            return;
        }
        applyMedia();
    }

    @Override
    public void switchCamera(boolean front) {
        try {
            if (connection.isCameraSwitchable() && connection.isFrontCamera() != front) {
                connection.switchCamera();
            }
        } catch (IllegalStateException e) {
            FileLog.e(e);
        }
    }

    @Override
    public boolean hasVideoCapturer() {
        return connection.getLocalVideoTrack().isPresent();
    }

    @Override
    public void setNetworkType(int networkType) {
    }

    @Override
    public void setAudioOutputGainControlEnabled(boolean enabled) {
    }

    @Override
    public void setEchoCancellationStrength(int strength) {
    }

    @Override
    public void setNoiseSuppressionEnabled(boolean value) {
    }

    @Override
    public void setVolume(int ssrc, double volume) {
    }

    @Override
    public void setBufferSize(int size) {
    }

    @Override
    public void setGlobalServerConfig(String serverConfigJson) {
    }

    @Override
    public void activateVideoCapturer(long videoCapturer) {
    }

    @Override
    public void clearVideoCapturer() {
    }

    @Override
    public void onSignalingDataReceive(byte[] data) {
    }

    @Override
    public String getLastError() {
        return "";
    }

    @Override
    public String getDebugInfo() {
        return "";
    }

    @Override
    public long getPreferredRelayId() {
        return 0;
    }

    @Override
    public Instance.TrafficStats getTrafficStats() {
        return new Instance.TrafficStats(0, 0, 0, 0);
    }

    @Override
    public byte[] getPersistentState() {
        return null;
    }
}
