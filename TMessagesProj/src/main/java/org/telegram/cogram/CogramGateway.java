package org.telegram.cogram;

import android.app.Activity;
import android.content.SharedPreferences;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.messenger.voip.NativeInstance;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_phone;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.tgnet.tl.TL_update;
import org.webrtc.VideoSink;

import eu.siacs.conversations.AppSettings;
import eu.siacs.conversations.services.ExternalCallUi;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Answers TL requests inside the app, in place of Telegram's native network layer.
 * Requests without a handler fail with {@link #ERROR_UNSUPPORTED} and are logged, which shows
 * what each screen still needs.
 */
public final class CogramGateway {

    public static final boolean ENABLED = true;
    public static final String ERROR_UNSUPPORTED = "COGRAM_UNSUPPORTED";
    // A contact publishes no OMEMO keys and the user has not agreed to write to them unencrypted.
    static final String ERROR_NO_ENCRYPTION = "COGRAM_NO_ENCRYPTION";
    // The same, for a contact who had keys before, which their server may now be hiding.
    static final String ERROR_ENCRYPTION_GONE = "COGRAM_ENCRYPTION_GONE";
    /** The contact's verified devices are gone, and the one they have now was not verified. */
    static final String ERROR_DEVICE_UNVERIFIED = "COGRAM_DEVICE_UNVERIFIED";
    /** The contact has a device they did not have before, and the user has not agreed to send to it yet. */
    static final String ERROR_DEVICE_NEW = "COGRAM_DEVICE_NEW";
    private static final String ERROR_SCHEDULE_TEXT_ONLY = "COGRAM_SCHEDULE_TEXT_ONLY";
    // A file to be seen once, for a contact not on Phogram on every device, or without encryption.
    static final String ERROR_TIMED_MEDIA_UNAVAILABLE = "COGRAM_TIMED_MEDIA_UNAVAILABLE";
    // A story Phogram does not post: to everyone, a repost, with music, or to no one who takes stories.
    static final String ERROR_STORY_UNAVAILABLE = "COGRAM_STORY_UNAVAILABLE";
    // A post Phogram does not publish: no picture or video, more than ten, too long a video, too large a file.
    static final String ERROR_POST_UNAVAILABLE = "COGRAM_POST_UNAVAILABLE";
    // A poll with what XMPP cannot carry, or in a chat where votes cannot be told apart.
    private static final String ERROR_POLL_UNAVAILABLE = "COGRAM_POLL_UNAVAILABLE";

    /** The server keeps a copy of the profile photo that anyone may read, so it cannot be hidden. */
    public static final String ERROR_PHOTO_PUBLIC = "COGRAM_PHOTO_PUBLIC";
    /** The server did not take a privacy setting, which stays as it was. */
    public static final String ERROR_PRIVACY_NOT_APPLIED = "COGRAM_PRIVACY_NOT_APPLIED";

    public interface Reply {
        void run(TLObject response, TLRPC.TL_error error);
    }

    private static final String PREFERENCES = "cogram_gateway";
    private static final String KEY_DEMO = "demo";
    private static final long SLOW_REQUEST_MS = 300;
    private static final long UPDATE_TICK_MS = 1000;

    private static final CogramGateway[] instances = new CogramGateway[UserConfig.MAX_ACCOUNT_COUNT];

    public static synchronized CogramGateway getInstance(int account) {
        if (instances[account] == null) {
            instances[account] = new CogramGateway(account);
        }
        return instances[account];
    }

    private static SharedPreferences preferences() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFERENCES, Activity.MODE_PRIVATE);
    }

    /** The emulator check turns the demo on by writing this preference, so the app needs no server. */
    private static boolean isDemoSelected() {
        return preferences().getBoolean(KEY_DEMO, false);
    }

    /** Packages whose pages and sheets are about Premium, Stars, Gram (TON), gifts, boosts or Business. */
    private static final String[] PAID_PACKAGES = {
            "org.telegram.ui.Stars.",
            "org.telegram.ui.TON.",
            "org.telegram.ui.Gifts.",
            "org.telegram.ui.Wallet.",
            "org.telegram.ui.Business.",
            "org.telegram.ui.Components.Premium.",
    };
    private static final String[] PAID_CLASSES = {
            "org.telegram.ui.PremiumPreviewFragment",
            "org.telegram.ui.BoostsActivity",
            "org.telegram.ui.RevenueSharingAdsInfoBottomSheet",
    };
    /** Kept: it also tells about limits that have nothing to do with Premium, such as too many channels. */
    private static final String LIMIT_SHEET = "org.telegram.ui.Components.Premium.LimitReachedBottomSheet";

    /**
     * Whether a page or sheet about Premium, Stars, Gram (TON), gifts, boosts or Business is about to
     * open. Phogram has no Telegram servers to pay or be paid through, so none of them opens, from
     * whichever button or link asked; its own class and the classes it extends are checked, as callers
     * often open such a sheet as an anonymous subclass.
     */
    public static boolean isPaidSurface(Object surface) {
        if (!ENABLED || surface == null) {
            return false;
        }
        for (Class<?> type = surface.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            String name = type.getName();
            if (name.startsWith(LIMIT_SHEET)) {
                return false;
            }
            for (String paid : PAID_CLASSES) {
                if (name.equals(paid) || name.startsWith(paid + "$")) {
                    return true;
                }
            }
            for (String paid : PAID_PACKAGES) {
                if (name.startsWith(paid)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The XMPP engine keeps every chat's file in the app's private storage (files/attachments), out of
     * reach of other apps, a computer on USB and backups. Telegram shows that copy itself instead of
     * keeping a second one, so only the engine may delete it.
     */
    public static boolean isEngineFile(java.io.File file) {
        if (!ENABLED || file == null) {
            return false;
        }
        String engineDir = new java.io.File(ApplicationLoader.applicationContext.getFilesDir(), "attachments").getAbsolutePath() + java.io.File.separator;
        return file.getAbsolutePath().startsWith(engineDir);
    }

    public static boolean needsLogin() {
        return ENABLED && !isDemoSelected() && !XmppBackend.hasAccount(ApplicationLoader.applicationContext);
    }

    private final int account;
    private final DispatchQueue queue = new DispatchQueue("cogramGateway");
    // Chats' files, on a few threads, so that one slow to read does not hold up the rest.
    private static final java.util.concurrent.ExecutorService CHAT_MEDIA = mediaThreads(3);
    // A post's file is served as it downloads, each part waiting for its bytes on a thread of its own. Telegram may ask
    // for many parts at once, so only this many wait and the rest queue: a thread for each used up the process.
    private static final java.util.concurrent.ExecutorService POST_MEDIA = mediaThreads(32);
    private final UploadParts uploads = new UploadParts();
    private volatile GatewayBackend backend;

    private final NotifySettingsStore notifySettings;
    private final ChatListStore chatList;
    // Only the first account has a backend, so only it keeps scheduled messages.
    private final ScheduledMessages scheduled;

    private static java.util.concurrent.ExecutorService mediaThreads(int count) {
        java.util.concurrent.ThreadPoolExecutor threads = new java.util.concurrent.ThreadPoolExecutor(count, count,
                60, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        threads.allowCoreThreadTimeOut(true);
        return threads;
    }

    /** The name of the settings an account's archived, pinned and unread chats are kept in. */
    static String chatListName(int account) {
        return account == 0 ? "cogram_chatlist" : "cogram_chatlist_" + account;
    }

    private CogramGateway(int account) {
        this.account = account;
        this.notifySettings = new NotifySettingsStore(account);
        this.chatList = new ChatListStore(EncryptedPreferences.of(ApplicationLoader.applicationContext, chatListName(account)));
        this.scheduled = account == 0 ? new ScheduledMessages(account) : null;
        selectBackend();
    }

    private void selectBackend() {
        if (account != 0 || backend != null || needsLogin()) {
            return;
        }
        GatewayBackend selected = isDemoSelected() ? new DemoBackend(account) : new XmppBackend();
        selected.setUpdatesListener(updates -> Utilities.stageQueue.postRunnable(() -> {
            AccountInstance instance = AccountInstance.getInstance(this.account);
            ArrayList<TLRPC.User> users = new ArrayList<>(selected.users());
            instance.getMessagesController().putUsers(users, false);
            instance.getMessagesController().processUpdates(updates, false);
        }));
        applyPrivacy();
        backend = selected;
        assistant = new AssistantBot(new AssistantBot.Host() {
            @Override
            public long selfId() {
                return selected.selfUser().id;
            }

            @Override
            public int pts() {
                return selected.pts();
            }

            @Override
            public int nextPts() {
                return selected.nextPts();
            }

            @Override
            public int reserveMessageId(String key, long timeMillis) {
                return selected.reserveMessageId(key, timeMillis);
            }

            @Override
            public void push(TLRPC.Updates updates) {
                Utilities.stageQueue.postRunnable(() -> {
                    AccountInstance instance = AccountInstance.getInstance(account);
                    instance.getMessagesController().putUsers(new ArrayList<>(updates.users), false);
                    for (TLRPC.Update update : updates.updates) {
                        startPostsPts(instance.getMessagesController(), update);
                    }
                    instance.getMessagesController().processUpdates(updates, false);
                });
            }
        }, account);
        startUpdateTimer();
    }

    /** Whether a dialog is the assistant's chat, which the chat list leaves out since it has its own tab. */
    /**
     * Whether Telegram's "Seen by" must stay hidden for a group: XMPP rooms that hide their members'
     * addresses never tell who read a message, and an empty list would wrongly say nobody did.
     */
    public static boolean hidesReaders(int account, long chatId) {
        if (!ENABLED) {
            return false;
        }
        GatewayBackend current = getInstance(account).backend;
        return current != null && current.roomReadersUnknown(chatId);
    }

    /**
     * A message that was not sent because its contact has no encryption keys, or its room cannot be
     * encrypted: asks whether to write there unencrypted, which is never done without that answer. True
     * when the error was this one.
     */
    public static boolean handlesSendError(int account, TLRPC.TL_error error, TLObject request) {
        if (!ENABLED || error == null) {
            return false;
        }
        if (ERROR_SCHEDULE_TEXT_ONLY.equals(error.text) || ERROR_TIMED_MEDIA_UNAVAILABLE.equals(error.text) || ERROR_POLL_UNAVAILABLE.equals(error.text)) {
            org.telegram.ui.Components.AlertsCreator.showSimpleAlert(null, org.telegram.messenger.LocaleController.getString(
                    ERROR_SCHEDULE_TEXT_ONLY.equals(error.text) ? org.telegram.messenger.R.string.PhogramScheduleTextOnly
                            : ERROR_POLL_UNAVAILABLE.equals(error.text) ? org.telegram.messenger.R.string.PhogramPollUnavailable
                            : org.telegram.messenger.R.string.PhogramTimedMediaUnavailable));
            return true;
        }
        boolean keysGone = ERROR_ENCRYPTION_GONE.equals(error.text);
        boolean newDevice = ERROR_DEVICE_NEW.equals(error.text);
        boolean unverified = newDevice || ERROR_DEVICE_UNVERIFIED.equals(error.text);
        if (!keysGone && !unverified && !ERROR_NO_ENCRYPTION.equals(error.text)) {
            return false;
        }
        TLRPC.InputPeer peer = request instanceof TLRPC.TL_messages_sendMessage ? ((TLRPC.TL_messages_sendMessage) request).peer
                : request instanceof TLRPC.TL_messages_sendMedia ? ((TLRPC.TL_messages_sendMedia) request).peer
                : request instanceof TLRPC.TL_messages_sendMultiMedia ? ((TLRPC.TL_messages_sendMultiMedia) request).peer
                : request instanceof TLRPC.TL_messages_forwardMessages ? ((TLRPC.TL_messages_forwardMessages) request).to_peer
                : request instanceof TLRPC.TL_messages_toggleTodoCompleted ? ((TLRPC.TL_messages_toggleTodoCompleted) request).peer
                : request instanceof TLRPC.TL_messages_appendTodoList ? ((TLRPC.TL_messages_appendTodoList) request).peer
                : request instanceof TLRPC.TL_messages_editMessage ? ((TLRPC.TL_messages_editMessage) request).peer
                : request instanceof TLRPC.TL_messages_sendVote ? ((TLRPC.TL_messages_sendVote) request).peer
                : null;
        long dialogId = org.telegram.messenger.DialogObject.getPeerDialogId(peer);
        if (unverified) {
            if (dialogId > 0) {
                DeviceKeysActivity.askToVerify(account, dialogId, newDevice);
            }
        } else if (dialogId != 0) {
            UnencryptedSendDialog.show(account, dialogId, keysGone);
        }
        return true;
    }

    private static boolean schedulesFile(TLObject request) {
        return request instanceof TLRPC.TL_messages_sendMedia && ((TLRPC.TL_messages_sendMedia) request).schedule_date != 0
                || request instanceof TLRPC.TL_messages_sendMultiMedia && ((TLRPC.TL_messages_sendMultiMedia) request).schedule_date != 0
                || request instanceof TLRPC.TL_messages_forwardMessages && ((TLRPC.TL_messages_forwardMessages) request).schedule_date != 0;
    }

    /**
     * Timed files that cannot go as such: in an album, or a file sent before, which Telegram names
     * instead of uploading. A single new one goes through {@link GatewayBackend#sendTimedFile}.
     */
    private static boolean sendsTimedMedia(TLObject request) {
        if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.InputMedia media = ((TLRPC.TL_messages_sendMedia) request).media;
            return media != null && media.ttl_seconds != 0 && mediaRef(media) != 0;
        }
        if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            for (TLRPC.TL_inputSingleMedia single : ((TLRPC.TL_messages_sendMultiMedia) request).multi_media) {
                if (single.media != null && single.media.ttl_seconds != 0) {
                    return true;
                }
            }
        }
        return false;
    }

    void acceptNewDevices(long userId) {
        GatewayBackend current = backend;
        if (current != null) {
            current.acceptNewDevices(userId);
        }
    }

    void allowUnencrypted(long dialogId) {
        GatewayBackend current = backend;
        if (current != null) {
            current.allowUnencrypted(dialogId);
        }
    }

    List<GatewayBackend.DeviceKey> deviceKeys(long userId) {
        GatewayBackend current = backend;
        return current == null ? java.util.Collections.emptyList() : current.deviceKeys(userId);
    }

    void trustDevice(String fingerprint, int trust) {
        GatewayBackend current = backend;
        if (current != null) {
            current.trustDevice(fingerprint, trust);
        }
    }

    String ownDevicesCode() {
        GatewayBackend current = backend;
        return current == null ? null : current.ownDevicesCode();
    }

    int verifyDevices(long userId, String code) {
        GatewayBackend current = backend;
        return current == null ? GatewayBackend.DeviceKey.SCAN_NOT_CODE : current.verifyDevices(userId, code);
    }

    public static boolean isAssistantDialog(long dialogId) {
        return ENABLED && AssistantBot.isAssistant(dialogId);
    }

    /** The feed, a person's posts or the posts' comments: chats the Posts tab shows, not the chat list. */
    public static boolean isPostsDialog(long dialogId) {
        return ENABLED && dialogId < 0 && (Posts.ownerOf(-dialogId) >= 0 || -dialogId == Posts.DISCUSSION_ID);
    }

    /** Someone's posts channel (see Posts), which their profile shows even before we follow them. */
    public static boolean isPostsChannel(long chatId) {
        return ENABLED && Posts.ownerOf(chatId) > 0;
    }

    /**
     * Telegram learns a channel's pts from loadMessages, which the Posts tab and the comments do not go through, and
     * drops the updates of a channel whose pts it does not know: their first live update starts it.
     */
    private static void startPostsPts(org.telegram.messenger.MessagesController controller, TLRPC.Update update) {
        long channelId = 0;
        int before = 0;
        if (update instanceof TL_update.TL_updateNewChannelMessage) {
            TL_update.TL_updateNewChannelMessage added = (TL_update.TL_updateNewChannelMessage) update;
            channelId = added.message == null || added.message.peer_id == null ? 0 : added.message.peer_id.channel_id;
            before = added.pts - added.pts_count;
        } else if (update instanceof TL_update.TL_updateDeleteChannelMessages) {
            TL_update.TL_updateDeleteChannelMessages gone = (TL_update.TL_updateDeleteChannelMessages) update;
            channelId = gone.channel_id;
            before = gone.pts - gone.pts_count;
        }
        if (channelId != 0 && before > 0 && (channelId == Posts.DISCUSSION_ID || isPostsFeedOrChannel(channelId))) {
            controller.startChannelPts(channelId, before);
        }
    }

    private static boolean isPostsFeedOrChannel(long chatId) {
        return Posts.ownerOf(chatId) >= 0;
    }

    /** Phogram's AI assistant, a bot inside the gateway; null until an account is connected. */
    private volatile AssistantBot assistant;

    AssistantBot assistant() {
        return assistant;
    }

    private java.util.concurrent.ScheduledExecutorService updateTimer;

    /**
     * Telegram's native network layer calls {@link ConnectionsManager#onUpdate} every second, and
     * that tick is what fetches the difference when an update arrives after a gap, ends typing and
     * online states, and runs other timed work. The native layer is off here, so the gateway ticks.
     */
    private synchronized void startUpdateTimer() {
        if (updateTimer != null) {
            return;
        }
        updateTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "cogramUpdateTimer");
            thread.setDaemon(true);
            return thread;
        });
        updateTimer.scheduleWithFixedDelay(() -> {
            if (backend != null) {
                ConnectionsManager.onUpdate(account);
                tickScheduled();
            }
        }, UPDATE_TICK_MS, UPDATE_TICK_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** Sends the scheduled messages that are due; also run by their alarm when the app was closed. */
    void tickScheduled() {
        GatewayBackend current = backend;
        if (scheduled != null && current != null) {
            try {
                scheduled.tick(current);
            } catch (RuntimeException e) {
                // The timer would stop for good on an exception, and with it every later tick.
                FileLog.e(e);
            }
        }
    }

    /** Signs the first account in locally, so the app opens on the chat list. */
    public void ensureSignedIn(UserConfig userConfig) {
        if (backend != null && userConfig.getCurrentUser() == null) {
            userConfig.setCurrentUser(backend.selfUser());
            userConfig.saveConfig(false);
        }
    }

    /** Connects the account just signed in to, and returns it as the authorization Telegram's login screen expects. */
    TLRPC.TL_auth_authorization completeSignIn() {
        selectBackend();
        TLRPC.TL_auth_authorization authorization = new TLRPC.TL_auth_authorization();
        authorization.user = backend.selfUser();
        return authorization;
    }

    private TLObject signOut() {
        GatewayBackend current = backend;
        backend = null;
        assistant = null;
        current.signOut();
        preferences().edit().remove(KEY_DEMO).apply();
        if (scheduled != null) {
            scheduled.clear();
        }
        SignOutCleanup.run(ApplicationLoader.applicationContext, account);
        return new TLRPC.TL_auth_loggedOut();
    }

    public void dispatch(TLObject request, Reply answer) {
        // Chats' notification settings and their place in the list live on the phone, and every answer carrying chats
        // gets them here.
        Reply reply = (response, error) -> {
            if (response != null) {
                notifySettings.fill(response);
                chatList.fill(response);
            }
            if (error != null && ERROR_DEVICE_NEW.equals(error.text) && (request instanceof TLRPC.TL_messages_sendVote
                    || request instanceof TLRPC.TL_messages_toggleTodoCompleted || request instanceof TLRPC.TL_messages_appendTodoList)) {
                // Telegram's screens show no error of these.
                org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> handlesSendError(account, error, request));
            }
            answer.run(response, error);
        };
        GatewayBackend current = backend;
        if (current == null) {
            replyUnsupported(request, reply);
            return;
        }
        // A file may first have to be fetched, which must not hold up every other request.
        final boolean postMedia = isPostMediaRequest(request);
        final boolean chatMedia = !postMedia && isMediaRequest(request);
        java.util.function.Consumer<Runnable> target = postMedia ? POST_MEDIA::execute
                : chatMedia ? CHAT_MEDIA::execute : queue::postRunnable;
        if (chatMedia) {
            UnlockTimings.partAsked();
        }
        final long received = System.currentTimeMillis();
        // A call rings while the app is locked: Telegram rings only once the call is acknowledged, and calls read no
        // stored text. Nor does signing out, which another of our devices may ask of a lost phone that stays locked.
        // Everything else waits for the passcode.
        java.util.function.Consumer<Runnable> when = isCallRequest(request) || request instanceof TLRPC.TL_auth_logOut
                ? current::whenConnected : current::whenReady;
        if ((request instanceof TL_phone.receivedCall || request instanceof TL_phone.acceptCall)
                && ContentKey.of(ApplicationLoader.applicationContext).isShut()) {
            LockLog.event("call " + (request instanceof TL_phone.receivedCall ? "ringing" : "answered") + " while locked");
        }
        when.accept(() -> {
            final long ready = System.currentTimeMillis();
            target.accept(() -> {
            final long started = System.currentTimeMillis();
            if (backend != current) {
                // Signed out while the request waited its turn.
                replyUnsupported(request, reply);
                return;
            }
            TLObject response;
            try {
                response = handle(request);
            } catch (GatewayError e) {
                logTiming(request, received, ready, started, "error " + e.getMessage());
                TLRPC.TL_error error = new TLRPC.TL_error();
                error.code = 400;
                error.text = e.getMessage();
                reply.run(null, error);
                return;
            } catch (RuntimeException e) {
                if (backend == current) {
                    throw e;
                }
                // Signed out on another queue in the middle of it.
                FileLog.e(e);
                replyUnsupported(request, reply);
                return;
            }
            if (chatMedia) {
                UnlockTimings.partAnswered(started - ready, System.currentTimeMillis() - started,
                        response instanceof DeferredReply, response == null);
            }
            logTiming(request, received, ready, started, response instanceof DeferredReply ? "deferred" : response != null ? "done" : "unsupported");
            if (response instanceof DeferredReply) {
                ((DeferredReply) response).attach(reply);
            } else if (response != null) {
                reply.run(response, null);
            } else {
                replyUnsupported(request, reply);
            }
            });
        });
    }

    /**
     * Diagnostics for chats that keep loading: how long a request waited for the engine, then in
     * the queue behind other requests, then inside the backend, which includes waiting for its lock.
     * Requests a chat needs to open are always logged, others only when slow.
     */
    private static void logTiming(TLObject request, long received, long ready, long started, String outcome) {
        if (!BuildVars.LOGS_ENABLED) {
            return;
        }
        long finished = System.currentTimeMillis();
        boolean important = request instanceof TLRPC.TL_messages_getHistory
                || request instanceof TLRPC.TL_updates_getDifference
                || request instanceof TLRPC.TL_updates_getState
                || request instanceof TLRPC.TL_messages_getDialogs
                || request instanceof TLRPC.TL_messages_getPeerDialogs
                || request instanceof TLRPC.TL_channels_getMessages
                || request instanceof TLRPC.TL_messages_getMessages;
        if (!important && finished - received < SLOW_REQUEST_MS) {
            return;
        }
        FileLog.d("cogram: timing " + request.getClass().getSimpleName()
                + " engineWait=" + (ready - received)
                + " queueWait=" + (started - ready)
                + " handle=" + (finished - started)
                + " " + outcome);
    }

    /** A request Telegram should see fail with one of its own error codes, which its screens explain to the user. */
    static final class GatewayError extends RuntimeException {
        GatewayError(String text) {
            super(text);
        }
    }

    private static void replyUnsupported(TLObject request, Reply reply) {
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("cogram: unsupported request " + request.getClass().getSimpleName());
        }
        TLRPC.TL_error error = new TLRPC.TL_error();
        error.code = 400;
        error.text = ERROR_UNSUPPORTED;
        reply.run(null, error);
    }

    private TLObject handle(TLObject request) {
        // Before the assistant, so a message scheduled for its chat waits too.
        TLObject scheduledResponse = scheduled == null ? null : scheduled.handle(request, backend);
        if (scheduledResponse != null) {
            return scheduledResponse;
        }
        if (schedulesFile(request)) {
            // Sending it now would go against what the user asked for.
            throw new GatewayError(ERROR_SCHEDULE_TEXT_ONLY);
        }
        if (sendsTimedMedia(request)) {
            // Sent as ordinary files, they would stay with the receiver for good.
            throw new GatewayError(ERROR_TIMED_MEDIA_UNAVAILABLE);
        }
        // Archiving, pinning and marking unread are kept here, the assistant's chat's too.
        TLObject chatListAnswer = chatList.handle(request);
        if (chatListAnswer != null) {
            return chatListAnswer;
        }
        // The assistant's chat is answered by the assistant, before the engine sees the request.
        AssistantBot bot = assistant;
        if (bot != null) {
            TLObject answer = bot.handle(request);
            if (answer != null) {
                return answer;
            }
        }
        TLObject stickers = noStickers(request);
        if (stickers != null) {
            return stickers;
        }
        TLObject story = backend.stories(request);
        if (story != null) {
            return story;
        }
        TLObject post = backend.posts(request);
        if (post != null) {
            return post;
        }
        TLObject devices = backend.devices(request);
        if (devices != null) {
            return devices;
        }
        if (request instanceof TL_stories.TL_stories_sendStory) {
            return sendStory((TL_stories.TL_stories_sendStory) request);
        }
        if (request instanceof TLRPC.TL_help_getAppConfig) {
            return appConfig();
        }
        if (request instanceof TL_account.updateNotifySettings) {
            TL_account.updateNotifySettings update = (TL_account.updateNotifySettings) request;
            String key = NotifySettingsStore.key(update.peer);
            if (key != null && update.settings != null) {
                notifySettings.put(key, update.settings);
            }
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TL_account.getNotifySettings) {
            return notifySettings.get(NotifySettingsStore.key(((TL_account.getNotifySettings) request).peer));
        } else if (request instanceof TL_account.resetNotifySettings) {
            notifySettings.reset();
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TLRPC.TL_messages_getAvailableReactions) {
            return ReactionCatalog.availableReactions(((TLRPC.TL_messages_getAvailableReactions) request).hash);
        } else if (request instanceof TLRPC.TL_messages_getMessageReactionsList) {
            TLRPC.TL_messages_getMessageReactionsList get = (TLRPC.TL_messages_getMessageReactionsList) request;
            String only = get.reaction instanceof TLRPC.TL_reactionEmoji ? ((TLRPC.TL_reactionEmoji) get.reaction).emoticon : null;
            return backend.reactionsList(peerId(get.peer), get.id, only);
        }
        TLObject roomResponse = room(request);
        if (roomResponse != null) {
            return roomResponse;
        }
        if (request instanceof TLRPC.TL_updates_getState) {
            return state();
        } else if (request instanceof TLRPC.TL_updates_getDifference) {
            return difference((TLRPC.TL_updates_getDifference) request);
        } else if (request instanceof TLRPC.TL_messages_getDialogs) {
            return dialogs((TLRPC.TL_messages_getDialogs) request);
        } else if (request instanceof TLRPC.TL_messages_getPinnedDialogs) {
            return pinnedDialogs((TLRPC.TL_messages_getPinnedDialogs) request);
        } else if (request instanceof TLRPC.TL_messages_getPeerDialogs) {
            return peerDialogs((TLRPC.TL_messages_getPeerDialogs) request);
        } else if (request instanceof TLRPC.TL_messages_getHistory) {
            return history((TLRPC.TL_messages_getHistory) request);
        } else if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage send = (TLRPC.TL_messages_sendMessage) request;
            if (send.peer instanceof TLRPC.TL_inputPeerChannel && send.peer.channel_id == Posts.DISCUSSION_ID) {
                // A comment: an answer in a post's thread, whose id Telegram gives as the thread's top.
                TLRPC.InputReplyTo replyTo = send.reply_to;
                int thread = replyTo == null ? 0 : replyTo.top_msg_id != 0 ? replyTo.top_msg_id : replyTo.reply_to_msg_id;
                return backend.sendComment(thread, send.message, send.random_id);
            }
            if (isPostsPeer(send.peer)) {
                // A post of text alone.
                TLObject sent = send.message == null || send.message.trim().isEmpty() ? null
                        : backend.publishPost(new ArrayList<>(), send.message, send.entities, send.random_id);
                if (sent == null) {
                    showPostUnavailable();
                    throw new GatewayError(ERROR_POST_UNAVAILABLE);
                }
                return sent;
            }
            if (send.reply_to instanceof TLRPC.TL_inputReplyToStory && send.reply_to.peer != null
                    && peerId(send.reply_to.peer) == peerId(send.peer)) {
                return backend.sendStoryReply(peerId(send.peer), send.message, send.reply_to.story_id, send.random_id);
            }
            int replyTo = send.reply_to instanceof TLRPC.TL_inputReplyToMessage ? ((TLRPC.TL_inputReplyToMessage) send.reply_to).reply_to_msg_id : 0;
            return backend.sendText(peerId(send.peer), send.message, replyTo, send.random_id);
        } else if (request instanceof TLRPC.TL_messages_readMessageContents) {
            return backend.readContents(((TLRPC.TL_messages_readMessageContents) request).id);
        } else if (request instanceof TLRPC.TL_messages_toggleTodoCompleted) {
            TLRPC.TL_messages_toggleTodoCompleted toggle = (TLRPC.TL_messages_toggleTodoCompleted) request;
            return backend.toggleTodo(toggle.msg_id, toggle.completed, toggle.incompleted);
        } else if (request instanceof TLRPC.TL_messages_appendTodoList) {
            TLRPC.TL_messages_appendTodoList append = (TLRPC.TL_messages_appendTodoList) request;
            return backend.appendTodo(append.msg_id, append.list);
        } else if (request instanceof TLRPC.TL_messages_editMessage
                && ((TLRPC.TL_messages_editMessage) request).media instanceof TLRPC.TL_inputMediaTodo) {
            // A checklist is a text message, so editing it corrects that text.
            TLRPC.TL_messages_editMessage edit = (TLRPC.TL_messages_editMessage) request;
            TLRPC.Updates updates = backend.editText(peerId(edit.peer), edit.id, TodoLists.listBody(((TLRPC.TL_inputMediaTodo) edit.media).todo));
            if (updates == null) {
                throw new GatewayError("MESSAGE_EDIT_TIME_EXPIRED");
            }
            return updates;
        } else if (request instanceof TLRPC.TL_messages_editMessage
                && ((TLRPC.TL_messages_editMessage) request).media instanceof TLRPC.TL_inputMediaPoll) {
            // Telegram edits a poll only to stop it.
            TLRPC.TL_messages_editMessage edit = (TLRPC.TL_messages_editMessage) request;
            TLRPC.Poll poll = ((TLRPC.TL_inputMediaPoll) edit.media).poll;
            TLObject closed = poll != null && poll.closed ? backend.closePoll(edit.id) : null;
            if (closed == null) {
                throw new GatewayError("MESSAGE_EDIT_TIME_EXPIRED");
            }
            return closed;
        } else if (request instanceof TLRPC.TL_messages_sendVote) {
            TLRPC.TL_messages_sendVote vote = (TLRPC.TL_messages_sendVote) request;
            return backend.votePoll(vote.msg_id, vote.options);
        } else if (request instanceof TLRPC.TL_messages_getPollResults) {
            return backend.pollResults(((TLRPC.TL_messages_getPollResults) request).msg_id);
        } else if (request instanceof TLRPC.TL_messages_getPollVotes) {
            TLRPC.TL_messages_getPollVotes get = (TLRPC.TL_messages_getPollVotes) request;
            return backend.pollVotes(get.id, get.option, get.offset, get.limit);
        } else if (request instanceof TLRPC.TL_messages_editMessage) {
            TLRPC.TL_messages_editMessage edit = (TLRPC.TL_messages_editMessage) request;
            if (edit.message == null || edit.media != null) {
                throw new GatewayError("MESSAGE_EDIT_TIME_EXPIRED");
            }
            TLRPC.Updates updates = backend.editText(peerId(edit.peer), edit.id, edit.message);
            if (updates == null) {
                throw new GatewayError("MESSAGE_EDIT_TIME_EXPIRED");
            }
            return updates;
        } else if (request instanceof TLRPC.TL_messages_sendReaction) {
            TLRPC.TL_messages_sendReaction reaction = (TLRPC.TL_messages_sendReaction) request;
            ArrayList<String> emojis = new ArrayList<>();
            for (TLRPC.Reaction chosen : reaction.reaction) {
                if (chosen instanceof TLRPC.TL_reactionEmoji) {
                    emojis.add(((TLRPC.TL_reactionEmoji) chosen).emoticon);
                }
            }
            return backend.react(peerId(reaction.peer), reaction.msg_id, emojis);
        } else if (request instanceof TLRPC.TL_messages_deleteMessages) {
            TLRPC.TL_messages_deleteMessages delete = (TLRPC.TL_messages_deleteMessages) request;
            return backend.deleteMessages(delete.id, delete.revoke);
        } else if (request instanceof TLRPC.TL_messages_forwardMessages) {
            TLRPC.TL_messages_forwardMessages forward = (TLRPC.TL_messages_forwardMessages) request;
            return backend.forward(forward.id, forward.random_id, peerId(forward.to_peer));
        } else if (request instanceof TLRPC.TL_messages_getMessageReadParticipants) {
            TLRPC.TL_messages_getMessageReadParticipants get = (TLRPC.TL_messages_getMessageReadParticipants) request;
            Vector<TLRPC.TL_readParticipantDate> result = new Vector<>(TLRPC.TL_readParticipantDate::TLdeserialize);
            result.objects.addAll(backend.roomReaders(peerId(get.peer), get.msg_id));
            return result;
        } else if (request instanceof TLRPC.TL_messages_getOutboxReadDate) {
            TLRPC.TL_messages_getOutboxReadDate read = (TLRPC.TL_messages_getOutboxReadDate) request;
            int date = backend.readDate(peerId(read.peer), read.msg_id);
            if (date == 0) {
                // Telegram then shows the message as read without a time.
                throw new GatewayError("MESSAGE_TOO_OLD");
            }
            TLRPC.TL_outboxReadDate result = new TLRPC.TL_outboxReadDate();
            result.date = date;
            return result;
        } else if (request instanceof TLRPC.TL_messages_getMessages) {
            TLRPC.TL_messages_messages result = new TLRPC.TL_messages_messages();
            result.messages.addAll(backend.messages(((TLRPC.TL_messages_getMessages) request).id));
            result.users.addAll(backend.users());
            result.chats.addAll(backend.roomChats());
            return result;
        } else if (request instanceof TLRPC.TL_messages_sendMedia) {
            return sendMedia((TLRPC.TL_messages_sendMedia) request);
        } else if (request instanceof TLRPC.TL_messages_uploadMedia) {
            return uploadMedia((TLRPC.TL_messages_uploadMedia) request);
        } else if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            return sendMultiMedia((TLRPC.TL_messages_sendMultiMedia) request);
        } else if (request instanceof TL_account.updateStatus) {
            // The engine keeps our presence itself, from whether the app is in the foreground.
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TLRPC.TL_messages_getMessagesViews) {
            return new TLRPC.TL_messages_messageViews();
        } else if (request instanceof TLRPC.TL_messages_readHistory) {
            TLRPC.TL_messages_readHistory read = (TLRPC.TL_messages_readHistory) request;
            return backend.markRead(peerId(read.peer), read.max_id);
        } else if (request instanceof TLRPC.TL_messages_setTyping) {
            TLRPC.TL_messages_setTyping typing = (TLRPC.TL_messages_setTyping) request;
            if (typing.peer instanceof TLRPC.TL_inputPeerUser) {
                backend.setTyping(typing.peer.user_id, typing.action);
            } else if (typing.peer instanceof TLRPC.TL_inputPeerChannel) {
                backend.writingInRoom(typing.peer.channel_id);
            }
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TLRPC.TL_auth_logOut) {
            return signOut();
        } else if (request instanceof TLRPC.TL_users_getUsers) {
            return users((TLRPC.TL_users_getUsers) request);
        } else if (request instanceof TLRPC.TL_users_getFullUser) {
            return fullUser(userId(((TLRPC.TL_users_getFullUser) request).id));
        } else if (request instanceof TLRPC.TL_photos_getUserPhotos) {
            return userPhotos((TLRPC.TL_photos_getUserPhotos) request);
        } else if (request instanceof TLRPC.TL_upload_getFile) {
            return file((TLRPC.TL_upload_getFile) request);
        } else if (request instanceof TL_account.getPrivacy) {
            return privacyRules(((TL_account.getPrivacy) request).key);
        } else if (request instanceof TL_account.setPrivacy) {
            return setPrivacy((TL_account.setPrivacy) request);
        } else if (request instanceof TL_account.updateProfile) {
            TL_account.updateProfile update = (TL_account.updateProfile) request;
            TLRPC.User self = backend.selfUser();
            String firstName = update.first_name != null ? update.first_name : self.first_name;
            String lastName = update.last_name != null ? update.last_name : self.last_name;
            return backend.updateName(firstName, lastName);
        } else if (request instanceof TLRPC.TL_upload_saveFilePart) {
            TLRPC.TL_upload_saveFilePart part = (TLRPC.TL_upload_saveFilePart) request;
            uploads.savePart(part.file_id, part.file_part, part.bytes);
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TLRPC.TL_upload_saveBigFilePart) {
            TLRPC.TL_upload_saveBigFilePart part = (TLRPC.TL_upload_saveBigFilePart) request;
            uploads.savePart(part.file_id, part.file_part, part.bytes);
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TLRPC.TL_photos_uploadProfilePhoto) {
            return uploadProfilePhoto((TLRPC.TL_photos_uploadProfilePhoto) request);
        } else if (request instanceof TL_phone.requestCall || request instanceof TL_phone.acceptCall
                || request instanceof TL_phone.receivedCall || request instanceof TL_phone.discardCall) {
            return call(request);
        } else if (request instanceof TLRPC.TL_messages_search
                && ((TLRPC.TL_messages_search) request).filter instanceof TLRPC.TL_inputMessagesFilterPhoneCalls) {
            TLRPC.TL_messages_search search = (TLRPC.TL_messages_search) request;
            TLRPC.TL_messages_messages result = new TLRPC.TL_messages_messages();
            result.messages.addAll(backend.callHistory(search.offset_id, search.limit));
            result.users.addAll(backend.users());
            result.chats.addAll(backend.roomChats());
            return result;
        } else if (request instanceof TLRPC.TL_contacts_getContacts) {
            TLRPC.TL_contacts_contacts result = new TLRPC.TL_contacts_contacts();
            result.contacts.addAll(backend.contacts());
            result.users.addAll(backend.users());
            return result;
        } else if (request instanceof TLRPC.TL_contacts_getStatuses) {
            Vector<TLRPC.TL_contactStatus> result = new Vector<>(TLRPC.TL_contactStatus::TLdeserialize);
            for (TLRPC.TL_contact contact : backend.contacts()) {
                TLRPC.User user = backend.user(contact.user_id);
                if (user != null && user.status != null) {
                    TLRPC.TL_contactStatus status = new TLRPC.TL_contactStatus();
                    status.user_id = user.id;
                    status.status = user.status;
                    result.objects.add(status);
                }
            }
            return result;
        } else if (request instanceof TLRPC.TL_contacts_importContacts) {
            // XMPP has no phone numbers, so the address book never matches anyone.
            return new TLRPC.TL_contacts_importedContacts();
        } else if (request instanceof TLRPC.TL_contacts_resetSaved) {
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TLRPC.TL_contacts_search) {
            TLRPC.TL_contacts_found result = new TLRPC.TL_contacts_found();
            for (TLRPC.User user : backend.search(((TLRPC.TL_contacts_search) request).q)) {
                TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
                peer.user_id = user.id;
                (user.contact ? result.my_results : result.results).add(peer);
                result.users.add(user);
            }
            return result;
        } else if (request instanceof TLRPC.TL_contacts_resolveUsername) {
            TLRPC.User user = backend.resolve(((TLRPC.TL_contacts_resolveUsername) request).username);
            if (user == null) {
                throw new GatewayError("USERNAME_NOT_OCCUPIED");
            }
            TLRPC.TL_contacts_resolvedPeer result = new TLRPC.TL_contacts_resolvedPeer();
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = user.id;
            result.peer = peer;
            result.users.add(user);
            return result;
        } else if (request instanceof TLRPC.TL_contacts_addContact) {
            TLRPC.TL_contacts_addContact add = (TLRPC.TL_contacts_addContact) request;
            TLRPC.User user = backend.addContact(userId(add.id), add.first_name, add.last_name);
            if (user == null) {
                return null;
            }
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            updates.users.add(user);
            updates.date = now();
            return updates;
        } else if (request instanceof TLRPC.TL_contacts_deleteContacts) {
            for (TLRPC.InputUser inputUser : ((TLRPC.TL_contacts_deleteContacts) request).id) {
                backend.deleteContact(userId(inputUser));
            }
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            updates.date = now();
            return updates;
        } else if (request instanceof TLRPC.TL_contacts_block || request instanceof TLRPC.TL_contacts_unblock) {
            boolean block = request instanceof TLRPC.TL_contacts_block;
            TLRPC.InputPeer peer = block ? ((TLRPC.TL_contacts_block) request).id : ((TLRPC.TL_contacts_unblock) request).id;
            backend.setBlocked(peer.user_id, block);
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TLRPC.TL_messages_getPeerSettings) {
            TLRPC.TL_messages_peerSettings result = new TLRPC.TL_messages_peerSettings();
            result.settings = backend.peerSettings(((TLRPC.TL_messages_getPeerSettings) request).peer.user_id);
            return result;
        } else if (request instanceof TLRPC.TL_messages_hidePeerSettingsBar || request instanceof TLRPC.TL_messages_reportSpam) {
            // Telegram remembers a closed bar itself, and XMPP has no spam reports, so blocking is all there is.
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TL_phone.setCallRating) {
            return new TLRPC.TL_updates();
        } else if (request instanceof TL_phone.saveCallDebug || request instanceof TL_phone.sendSignalingData) {
            return new TLRPC.TL_boolTrue();
        }
        return null;
    }

    private static boolean isCallRequest(TLObject request) {
        return request instanceof TL_phone.requestCall || request instanceof TL_phone.acceptCall
                || request instanceof TL_phone.receivedCall || request instanceof TL_phone.discardCall
                || request instanceof TL_phone.setCallRating || request instanceof TL_phone.saveCallDebug
                || request instanceof TL_phone.sendSignalingData;
    }

    private TLObject call(TLObject request) {
        XmppCalls calls = backend.calls();
        if (calls == null) {
            return null;
        }
        if (request instanceof TL_phone.requestCall) {
            TL_phone.requestCall requestCall = (TL_phone.requestCall) request;
            return calls.requestCall(userId(requestCall.user_id), requestCall.video);
        } else if (request instanceof TL_phone.acceptCall) {
            return calls.acceptCall(((TL_phone.acceptCall) request).peer.id);
        } else if (request instanceof TL_phone.receivedCall) {
            return calls.receivedCall(((TL_phone.receivedCall) request).peer.id) ? new TLRPC.TL_boolTrue() : null;
        }
        TL_phone.discardCall discard = (TL_phone.discardCall) request;
        TL_update.TL_updatePhoneCall ended = new TL_update.TL_updatePhoneCall();
        ended.phone_call = calls.discardCall(discard.peer.id, discard.reason);
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(ended);
        updates.date = now();
        return updates;
    }

    /** The user's full XMPP address, which Telegram's screens show only without the server. */
    public String addressOf(long userId) {
        GatewayBackend current = backend;
        return current == null ? null : current.address(userId);
    }

    /**
     * Stops a call of ours from starting over a phone call or another app's call, which would take its
     * microphone. True when it was stopped and the user told why.
     */
    public static boolean refusesCallDuringOtherCall(android.app.Activity activity) {
        if (!ENABLED || org.telegram.messenger.voip.VoIPService.getSharedInstance() != null || !XmppCalls.otherCallActive()) {
            return false;
        }
        new org.telegram.ui.ActionBar.AlertDialog.Builder(activity)
                .setMessage(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.PhogramOtherCallActive))
                .setPositiveButton(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.OK), null)
                .show();
        return true;
    }

    /** Whether a phone call is going on, so that our call's end tone does not play into it. */
    public static boolean phoneCallActive() {
        return ENABLED && XmppCalls.phoneCallActive();
    }

    /** Creates the engine for a call Telegram's call service is starting, or null when the call is gone. */
    public NativeInstance createCallInstance(long callId, VideoSink remoteSink) {
        GatewayBackend current = backend;
        XmppCalls calls = current == null ? null : current.calls();
        return calls == null ? null : calls.createInstance(callId, remoteSink);
    }

    /** The key behind the emoji Telegram shows, so both users can compare their calls' encryption. */
    public static byte[] callEncryptionKey(NativeInstance instance) {
        return instance instanceof XmppCallInstance ? ((XmppCallInstance) instance).encryptionKey() : null;
    }

    /** Whether the chat's encryption vouches for the call's keys. */
    public static boolean isCallVerified(NativeInstance instance) {
        return instance instanceof XmppCallInstance && ((XmppCallInstance) instance).isVerified();
    }

    private long userId(TLRPC.InputUser inputUser) {
        if (inputUser instanceof TLRPC.TL_inputUser) {
            return inputUser.user_id;
        }
        return backend.selfUser().id;
    }

    private TLObject users(TLRPC.TL_users_getUsers request) {
        Vector<TLRPC.User> result = new Vector<>(TLRPC.User::TLdeserialize);
        for (TLRPC.InputUser inputUser : request.id) {
            if (assistant != null && AssistantBot.isAssistant(userId(inputUser))) {
                result.objects.add(assistant.user());
                continue;
            }
            TLRPC.User user = backend.user(userId(inputUser));
            if (user != null) {
                result.objects.add(user);
            }
        }
        return result;
    }

    private TLObject fullUser(long userId) {
        if (assistant != null && AssistantBot.isAssistant(userId)) {
            TLRPC.TL_users_userFull result = new TLRPC.TL_users_userFull();
            result.full_user = assistant.fullUser();
            result.users.add(assistant.user());
            return result;
        }
        TLRPC.User user = backend.user(userId);
        if (user == null) {
            return null;
        }
        TLRPC.TL_users_userFull result = new TLRPC.TL_users_userFull();
        result.full_user = backend.fullUser(userId);
        result.users.add(user);
        // A person's posts, shown on their profile as their channel.
        TLRPC.Chat posts = result.full_user == null || result.full_user.personal_channel_id == 0 ? null
                : backend.postsChannel(result.full_user.personal_channel_id);
        if (posts != null) {
            result.chats.add(posts);
        }
        return result;
    }

    private TLObject userPhotos(TLRPC.TL_photos_getUserPhotos request) {
        TLRPC.TL_photos_photos result = new TLRPC.TL_photos_photos();
        if (request.offset == 0 && request.max_id == 0) {
            result.photos.addAll(backend.userPhotos(userId(request.user_id)));
        }
        return result;
    }

    /**
     * XMPP has no stickers, and Telegram retries a failed sticker request every second for as long
     * as the app runs, so these get empty answers that count as loaded instead of an error.
     */
    private static TLObject noStickers(TLObject request) {
        if (request instanceof TLRPC.TL_messages_getFeaturedStickers || request instanceof TLRPC.TL_messages_getFeaturedEmojiStickers) {
            return new TLRPC.TL_messages_featuredStickers();
        } else if (request instanceof TLRPC.TL_messages_getArchivedStickers) {
            return new TLRPC.TL_messages_archivedStickers();
        } else if (request instanceof TLRPC.TL_messages_getAllStickers || request instanceof TLRPC.TL_messages_getEmojiStickers
                || request instanceof TLRPC.TL_messages_getMaskStickers) {
            return new TLRPC.TL_messages_allStickers();
        } else if (request instanceof TLRPC.TL_messages_getStickerSet) {
            TLRPC.InputStickerSet input = ((TLRPC.TL_messages_getStickerSet) request).stickerset;
            TLRPC.TL_stickerSet set = new TLRPC.TL_stickerSet();
            set.title = "";
            if (input instanceof TLRPC.TL_inputStickerSetShortName) {
                set.short_name = ((TLRPC.TL_inputStickerSetShortName) input).short_name;
                set.id = set.short_name.hashCode();
            } else {
                set.short_name = "";
                set.id = input == null ? 0 : input.id;
                set.access_hash = input == null ? 0 : input.access_hash;
            }
            TLRPC.TL_messages_stickerSet result = new TLRPC.TL_messages_stickerSet();
            result.set = set;
            return result;
        }
        return null;
    }

    /** A user or a room, whose numbers are drawn from one sequence and so never collide. */
    private static long peerId(TLRPC.InputPeer peer) {
        return peer.channel_id != 0 ? peer.channel_id : peer.user_id;
    }

    private List<Long> userIds(List<TLRPC.InputUser> users) {
        ArrayList<Long> ids = new ArrayList<>();
        for (TLRPC.InputUser user : users) {
            ids.add(userId(user));
        }
        return ids;
    }

    /** The requests of Telegram's supergroup screens, answered from the XMPP room behind each one. */
    private TLObject room(TLObject request) {
        if (request instanceof TLRPC.TL_messages_createChat) {
            TLRPC.TL_messages_createChat create = (TLRPC.TL_messages_createChat) request;
            return backend.createRoom(create.title, userIds(create.users));
        } else if (request instanceof TLRPC.TL_channels_getFullChannel) {
            return backend.fullRoom(((TLRPC.TL_channels_getFullChannel) request).channel.channel_id);
        } else if (request instanceof TLRPC.TL_channels_getChannels) {
            TLRPC.TL_messages_chats chats = new TLRPC.TL_messages_chats();
            chats.chats.addAll(backend.roomChats());
            return chats;
        } else if (request instanceof TLRPC.TL_channels_getParticipants) {
            TLRPC.TL_channels_getParticipants get = (TLRPC.TL_channels_getParticipants) request;
            if (get.filter instanceof TLRPC.TL_channelParticipantsKicked || get.filter instanceof TLRPC.TL_channelParticipantsBanned) {
                return backend.roomBanned(get.channel.channel_id, get.offset, get.limit);
            }
            return backend.roomParticipants(get.channel.channel_id, get.filter, get.offset, get.limit);
        } else if (request instanceof TLRPC.TL_channels_getParticipant) {
            TLRPC.TL_channels_getParticipant get = (TLRPC.TL_channels_getParticipant) request;
            return backend.roomParticipant(get.channel.channel_id, peerId(get.participant));
        } else if (request instanceof TLRPC.TL_channels_getMessages) {
            TLRPC.TL_messages_messages result = new TLRPC.TL_messages_messages();
            result.messages.addAll(backend.messages(((TLRPC.TL_channels_getMessages) request).id));
            result.users.addAll(backend.users());
            result.chats.addAll(backend.roomChats());
            return result;
        } else if (request instanceof TLRPC.TL_channels_readHistory) {
            TLRPC.TL_channels_readHistory read = (TLRPC.TL_channels_readHistory) request;
            backend.markRead(read.channel.channel_id, read.max_id);
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TLRPC.TL_channels_deleteMessages) {
            TLRPC.TL_channels_deleteMessages delete = (TLRPC.TL_channels_deleteMessages) request;
            return backend.deleteRoomMessages(delete.channel.channel_id, delete.id);
        } else if (request instanceof TLRPC.TL_updates_getChannelDifference) {
            TLRPC.TL_updates_getChannelDifference difference = (TLRPC.TL_updates_getChannelDifference) request;
            return backend.roomDifference(difference.channel.channel_id, difference.pts);
        } else if (request instanceof TLRPC.TL_channels_inviteToChannel) {
            TLRPC.TL_channels_inviteToChannel invite = (TLRPC.TL_channels_inviteToChannel) request;
            return backend.inviteToRoom(invite.channel.channel_id, userIds(invite.users));
        } else if (request instanceof TLRPC.TL_channels_editBanned) {
            TLRPC.TL_channels_editBanned ban = (TLRPC.TL_channels_editBanned) request;
            // XMPP has no partial restriction. Clearing every right is how Telegram unbans someone
            // from the removed users, and the backend only lifts a ban for someone not a member.
            TLRPC.TL_chatBannedRights rights = ban.banned_rights;
            if (rights.view_messages) {
                return backend.banFromRoom(ban.channel.channel_id, peerId(ban.participant), true);
            }
            boolean cleared = !(rights.send_messages || rights.send_media || rights.send_stickers || rights.send_gifs
                    || rights.send_games || rights.send_inline || rights.embed_links || rights.send_polls
                    || rights.change_info || rights.invite_users || rights.pin_messages);
            return cleared ? backend.banFromRoom(ban.channel.channel_id, peerId(ban.participant), false) : null;
        } else if (request instanceof TLRPC.TL_channels_editAdmin) {
            TLRPC.TL_channels_editAdmin admin = (TLRPC.TL_channels_editAdmin) request;
            TLRPC.TL_chatAdminRights rights = admin.admin_rights;
            boolean any = rights.change_info || rights.delete_messages || rights.ban_users || rights.invite_users
                    || rights.pin_messages || rights.add_admins || rights.other;
            return backend.setRoomAdmin(admin.channel.channel_id, userId(admin.user_id), any);
        } else if (request instanceof TLRPC.TL_channels_leaveChannel) {
            return backend.leaveRoom(((TLRPC.TL_channels_leaveChannel) request).channel.channel_id);
        } else if (request instanceof TLRPC.TL_channels_deleteChannel) {
            return backend.destroyRoom(((TLRPC.TL_channels_deleteChannel) request).channel.channel_id);
        } else if (request instanceof TLRPC.TL_channels_editTitle) {
            TLRPC.TL_channels_editTitle edit = (TLRPC.TL_channels_editTitle) request;
            return backend.renameRoom(edit.channel.channel_id, edit.title);
        } else if (request instanceof TLRPC.TL_messages_editChatAbout) {
            TLRPC.TL_messages_editChatAbout edit = (TLRPC.TL_messages_editChatAbout) request;
            return backend.describeRoom(peerId(edit.peer), edit.about);
        } else if (request instanceof TLRPC.TL_channels_editPhoto) {
            TLRPC.TL_channels_editPhoto edit = (TLRPC.TL_channels_editPhoto) request;
            File image = edit.photo instanceof TLRPC.TL_inputChatUploadedPhoto ? uploads.takeFile(((TLRPC.TL_inputChatUploadedPhoto) edit.photo).file.id) : null;
            return image == null ? null : backend.setRoomPhoto(edit.channel.channel_id, image);
        }
        return null;
    }

    private static final String PRIVACY_PREFIX = "privacy_";
    static final int PRIVACY_EVERYBODY = 0;
    static final int PRIVACY_CONTACTS = 1;
    static final int PRIVACY_NOBODY = 2;

    /** Being added to groups and being rung reach us from strangers, so both start at contacts only. */
    private static int privacyMode(TLRPC.InputPrivacyKey key) {
        boolean guarded = key instanceof TLRPC.TL_inputPrivacyKeyChatInvite || key instanceof TLRPC.TL_inputPrivacyKeyPhoneCall;
        return preferences().getInt(PRIVACY_PREFIX + key.getClass().getSimpleName(), guarded ? PRIVACY_CONTACTS : PRIVACY_EVERYBODY);
    }

    /** Telegram's privacy screens decide what the engine accepts. */
    private static void applyPrivacy() {
        AppSettings settings = new AppSettings(ApplicationLoader.applicationContext);
        int invites = privacyMode(new TLRPC.TL_inputPrivacyKeyChatInvite());
        settings.setAcceptInvitesFromStrangers(invites == PRIVACY_EVERYBODY);
        settings.setRefuseInvites(invites == PRIVACY_NOBODY);
        int direct = privacyMode(new TLRPC.TL_inputPrivacyKeyPhoneP2P());
        settings.setUseRelays(direct == PRIVACY_NOBODY);
        settings.setUseRelaysWithStrangers(direct != PRIVACY_EVERYBODY);
        int calls = privacyMode(new TLRPC.TL_inputPrivacyKeyPhoneCall());
        ExternalCallUi.setCallPolicy(calls == PRIVACY_EVERYBODY ? ExternalCallUi.CALLS_EVERYONE
                : calls == PRIVACY_CONTACTS ? ExternalCallUi.CALLS_CONTACTS : ExternalCallUi.CALLS_NOBODY);
    }

    /** The settings something enforces; the screens show no others (see PrivacySettingsActivity). */
    private static boolean isEnforced(TLRPC.InputPrivacyKey key) {
        return key instanceof TLRPC.TL_inputPrivacyKeyChatInvite || key instanceof TLRPC.TL_inputPrivacyKeyPhoneP2P
                || key instanceof TLRPC.TL_inputPrivacyKeyPhoneCall || key instanceof TLRPC.TL_inputPrivacyKeyProfilePhoto;
    }

    static int photoPrivacy() {
        return privacyMode(new TLRPC.TL_inputPrivacyKeyProfilePhoto());
    }

    static void keepPhotoPrivacy(int mode) {
        keepPrivacy(new TLRPC.TL_inputPrivacyKeyProfilePhoto(), mode);
    }

    private static void keepPrivacy(TLRPC.InputPrivacyKey key, int mode) {
        preferences().edit().putInt(PRIVACY_PREFIX + key.getClass().getSimpleName(), mode).apply();
    }

    private static TL_account.privacyRules privacyRules(TLRPC.InputPrivacyKey key) {
        // What nothing enforces is said to be open, whatever was once chosen.
        int mode = isEnforced(key) ? privacyMode(key) : PRIVACY_EVERYBODY;
        TL_account.privacyRules rules = new TL_account.privacyRules();
        rules.rules.add(mode == PRIVACY_EVERYBODY ? new TLRPC.TL_privacyValueAllowAll()
                : mode == PRIVACY_CONTACTS ? new TLRPC.TL_privacyValueAllowContacts() : new TLRPC.TL_privacyValueDisallowAll());
        return rules;
    }

    private TLObject setPrivacy(TL_account.setPrivacy request) {
        if (!isEnforced(request.key)) {
            return privacyRules(request.key);
        }
        int mode = PRIVACY_NOBODY;
        for (TLRPC.InputPrivacyRule rule : request.rules) {
            if (rule instanceof TLRPC.TL_inputPrivacyValueAllowAll) {
                mode = PRIVACY_EVERYBODY;
            } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowContacts && mode != PRIVACY_EVERYBODY) {
                mode = PRIVACY_CONTACTS;
            }
        }
        if (request.key instanceof TLRPC.TL_inputPrivacyKeyProfilePhoto) {
            int chosen = mode;
            return backend.setPhotoPrivacy(chosen, () -> {
                keepPhotoPrivacy(chosen);
                return privacyRules(request.key);
            });
        }
        keepPrivacy(request.key, mode);
        applyPrivacy();
        return privacyRules(request.key);
    }

    private static boolean isPostMediaRequest(TLObject request) {
        return isMediaRequest(request) && XmppBackend.isPostMediaId(((TLRPC.TL_upload_getFile) request).location.id);
    }

    private static boolean isMediaRequest(TLObject request) {
        if (!(request instanceof TLRPC.TL_upload_getFile)) {
            return false;
        }
        TLRPC.InputFileLocation location = ((TLRPC.TL_upload_getFile) request).location;
        return (location instanceof TLRPC.TL_inputDocumentFileLocation || location instanceof TLRPC.TL_inputPhotoFileLocation)
                && XmppBackend.isMediaId(location.id);
    }

    private TLObject sendMedia(TLRPC.TL_messages_sendMedia request) {
        TLRPC.InputMedia media = request.media;
        if (isPostsPeer(request.peer)) {
            boolean uploaded = (media instanceof TLRPC.TL_inputMediaUploadedPhoto || media instanceof TLRPC.TL_inputMediaUploadedDocument)
                    && media.file != null;
            File file = uploaded ? uploads.takeFile(media.file.id) : null;
            ArrayList<Posts.Upload> files = new ArrayList<>();
            if (file != null) {
                boolean photo = media instanceof TLRPC.TL_inputMediaUploadedPhoto;
                files.add(new Posts.Upload(file, media.mime_type, photo, photo ? new ArrayList<>() : media.attributes, request.random_id));
            }
            return sendPost(files, request.message, request.entities);
        }
        if (media instanceof TLRPC.TL_inputMediaGeoPoint || media instanceof TLRPC.TL_inputMediaVenue) {
            // A location goes out as Conversations sends one: the message's whole body is a geo URI. A reply would
            // put a quote before it and turn it into plain text, so a location is sent on its own.
            String uri = geoUri(media);
            return uri == null ? null : backend.sendText(peerId(request.peer), uri, 0, request.random_id);
        }
        if (media instanceof TLRPC.TL_inputMediaTodo) {
            return backend.sendTodo(peerId(request.peer), ((TLRPC.TL_inputMediaTodo) media).todo, request.random_id);
        }
        if (media instanceof TLRPC.TL_inputMediaPoll) {
            TLRPC.TL_inputMediaPoll poll = (TLRPC.TL_inputMediaPoll) media;
            TLObject sent = carriesPoll(poll) ? backend.sendPoll(peerId(request.peer), poll.poll, poll.correct_answers,
                    poll.solution, request.message, request.random_id) : null;
            if (sent == null) {
                throw new GatewayError(ERROR_POLL_UNAVAILABLE);
            }
            return sent;
        }
        long sentBefore = mediaRef(media);
        if (sentBefore != 0) {
            // A picture sent before, which Telegram names instead of uploading it again.
            return XmppBackend.isMediaId(sentBefore) ? backend.resendMedia(peerId(request.peer), sentBefore, request.random_id, request.message, null) : null;
        }
        boolean photo = media instanceof TLRPC.TL_inputMediaUploadedPhoto;
        if (!photo && !(media instanceof TLRPC.TL_inputMediaUploadedDocument) || media.file == null) {
            return null;
        }
        File file = uploads.takeFile(media.file.id);
        if (file == null) {
            return null;
        }
        String mime = photo ? "image/jpeg" : media.mime_type;
        if (mime == null || mime.isEmpty()) {
            mime = "application/octet-stream";
        }
        ArrayList<TLRPC.DocumentAttribute> attributes = photo ? new ArrayList<>() : media.attributes;
        if (media.ttl_seconds != 0) {
            return backend.sendTimedFile(peerId(request.peer), file, mime, attributes, photo, request.random_id, request.message, media.ttl_seconds);
        }
        return backend.sendFile(peerId(request.peer), file, mime, attributes, photo, request.random_id, request.message, null);
    }

    /** Posts a new picture or video of our own as a story; Phogram posts no repost, music or album with it. */
    private TLObject sendStory(TL_stories.TL_stories_sendStory request) {
        TLRPC.InputMedia media = request.media;
        boolean photo = media instanceof TLRPC.TL_inputMediaUploadedPhoto;
        File file = (photo || media instanceof TLRPC.TL_inputMediaUploadedDocument) && media.file != null
                ? uploads.takeFile(media.file.id) : null;
        if (file == null || request.fwd_from_id != null || request.music != null
                || request.albums != null && !request.albums.isEmpty()) {
            if (file != null) {
                file.delete();
            }
            showStoryUnavailable();
            throw new GatewayError(ERROR_STORY_UNAVAILABLE);
        }
        String mime = photo ? "image/jpeg" : media.mime_type;
        if (mime == null || mime.isEmpty()) {
            mime = "video/mp4";
        }
        return backend.sendStory(file, mime, photo, photo ? new ArrayList<>() : media.attributes, request);
    }

    /** Whether a peer is our own posts channel, where Telegram's composer posts. */
    private boolean isPostsPeer(TLRPC.InputPeer peer) {
        return peer instanceof TLRPC.TL_inputPeerChannel && peer.channel_id == Posts.channelOf(backend.selfUser().id);
    }

    /** Publishes a post, or tells the user why it was not. */
    private TLObject sendPost(List<Posts.Upload> files, String caption, List<TLRPC.MessageEntity> entities) {
        TLObject sent = files.isEmpty() ? null : backend.publishPost(files, caption, entities, 0);
        if (sent == null) {
            showPostUnavailable();
            throw new GatewayError(ERROR_POST_UNAVAILABLE);
        }
        return sent;
    }

    /** Tells the user a post was not published, and what a post may hold. */
    static void showPostUnavailable() {
        showPostBulletin(org.telegram.messenger.R.string.PhogramPostUnavailable);
    }

    /** Tells the user a post could not be sent, which is sent again from our posts once the network is back. */
    static void showPostNotSent() {
        showPostBulletin(org.telegram.messenger.R.string.PhogramPostNotSent);
    }

    static void showPostBulletin(int text) {
        org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> org.telegram.ui.Components.BulletinFactory.global()
                .createSimpleBulletin(org.telegram.messenger.R.raw.info, org.telegram.messenger.LocaleController.getString(text))
                .show());
    }

    /** Tells the user a story was not posted, and why, since Telegram's story screens only show that it failed. */
    static void showStoryUnavailable() {
        org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> org.telegram.ui.Components.BulletinFactory.global()
                .createSimpleBulletin(org.telegram.messenger.R.raw.info,
                        org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.PhogramStoryUnavailable))
                .show());
    }

    /** Tells the user a reply went without the story it answers, which its owner's devices could not all read. */
    static void showStoryReplyPlain() {
        org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> org.telegram.ui.Components.BulletinFactory.global()
                .createSimpleBulletin(org.telegram.messenger.R.raw.info,
                        org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.PhogramStoryReplyPlain))
                .show());
    }

    /** Tells the user how many of the story's audience did not get it, not having Phogram on all their devices. */
    static void showStorySkipped(int count) {
        org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> org.telegram.ui.Components.BulletinFactory.global()
                .createSimpleBulletin(org.telegram.messenger.R.raw.info,
                        org.telegram.messenger.LocaleController.formatString(org.telegram.messenger.R.string.PhogramStorySkipped, count))
                .show());
    }

    /**
     * The few settings Telegram reads from its server that Phogram sets: stories with Telegram Premium's limits, since
     * there is no Premium here (a longer caption, formatting, more reaction stickers). Settings left out keep
     * Telegram's defaults.
     */
    private static TLRPC.TL_help_appConfig appConfig() {
        TLRPC.TL_jsonObject config = new TLRPC.TL_jsonObject();
        config.value.add(jsonValue("stories_entities", jsonString("enabled")));
        config.value.add(jsonValue("story_caption_length_limit_default", jsonNumber(2048)));
        config.value.add(jsonValue("stories_suggested_reactions_limit_default", jsonNumber(5)));
        TLRPC.TL_help_appConfig result = new TLRPC.TL_help_appConfig();
        result.hash = 1;
        result.config = config;
        return result;
    }

    private static TLRPC.TL_jsonObjectValue jsonValue(String key, TLRPC.JSONValue value) {
        TLRPC.TL_jsonObjectValue entry = new TLRPC.TL_jsonObjectValue();
        entry.key = key;
        entry.value = value;
        return entry;
    }

    private static TLRPC.TL_jsonString jsonString(String value) {
        TLRPC.TL_jsonString json = new TLRPC.TL_jsonString();
        json.value = value;
        return json;
    }

    private static TLRPC.TL_jsonNumber jsonNumber(double value) {
        TLRPC.TL_jsonNumber json = new TLRPC.TL_jsonNumber();
        json.value = value;
        return json;
    }

    /** Whether a poll is one XMPP can carry: without pictures, a limit by country, or answers others add. */
    private static boolean carriesPoll(TLRPC.TL_inputMediaPoll poll) {
        if (poll.poll == null || poll.attached_media != null || poll.solution_media != null || poll.poll.open_answers
                || poll.poll.countries_iso2 != null && !poll.poll.countries_iso2.isEmpty()) {
            return false;
        }
        for (TLRPC.PollAnswer answer : poll.poll.answers) {
            if (answer.media != null || answer.input_media != null) {
                return false;
            }
        }
        return true;
    }

    /** The id of a photo or file Telegram names instead of uploading, or 0. */
    private static long mediaRef(TLRPC.InputMedia media) {
        if (media instanceof TLRPC.TL_inputMediaPhoto && ((TLRPC.TL_inputMediaPhoto) media).id != null) {
            return ((TLRPC.TL_inputMediaPhoto) media).id.id;
        }
        if (media instanceof TLRPC.TL_inputMediaDocument && ((TLRPC.TL_inputMediaDocument) media).id != null) {
            return ((TLRPC.TL_inputMediaDocument) media).id.id;
        }
        return 0;
    }

    // Albums: Telegram first uploads each photo or file of the album (messages.uploadMedia), then sends them together
    // (messages.sendMultiMedia). An uploaded one waits here under an id of its own until the album is sent; each then
    // goes out as a file message of its own, as Conversations sends several files, with its caption.

    private static final class AlbumItem {
        final File file;
        final String mime;
        final ArrayList<TLRPC.DocumentAttribute> attributes;
        final boolean photo;

        AlbumItem(File file, String mime, ArrayList<TLRPC.DocumentAttribute> attributes, boolean photo) {
            this.file = file;
            this.mime = mime;
            this.attributes = attributes;
            this.photo = photo;
        }
    }

    private final java.util.Map<Long, AlbumItem> albumItems = new java.util.concurrent.ConcurrentHashMap<>();

    private TLObject uploadMedia(TLRPC.TL_messages_uploadMedia request) {
        TLRPC.InputMedia media = request.media;
        boolean photo = media instanceof TLRPC.TL_inputMediaUploadedPhoto;
        if (!photo && !(media instanceof TLRPC.TL_inputMediaUploadedDocument) || media.file == null) {
            return null;
        }
        File file = uploads.takeFile(media.file.id);
        if (file == null) {
            return null;
        }
        String mime = photo ? "image/jpeg" : media.mime_type;
        if (mime == null || mime.isEmpty()) {
            mime = "application/octet-stream";
        }
        // Kept clear of the engine's media ids and of the reaction documents, so it is never taken for either.
        long id = Utilities.random.nextLong() & ((1L << 61) - 1);
        ArrayList<TLRPC.DocumentAttribute> attributes = new ArrayList<>();
        if (!photo && media.attributes != null) attributes.addAll(media.attributes);
        albumItems.put(id, new AlbumItem(file, mime, attributes, photo));
        // Telegram reads only the id from this answer, to name the item in the album it sends next.
        if (photo) {
            TLRPC.TL_photo tlPhoto = new TLRPC.TL_photo();
            tlPhoto.id = id;
            tlPhoto.access_hash = id;
            tlPhoto.file_reference = new byte[0];
            tlPhoto.date = now();
            TLRPC.TL_messageMediaPhoto result = new TLRPC.TL_messageMediaPhoto();
            result.photo = tlPhoto;
            result.flags = TLObject.FLAG_0;
            return result;
        }
        TLRPC.TL_document document = new TLRPC.TL_document();
        document.id = id;
        document.access_hash = id;
        document.file_reference = new byte[0];
        document.date = now();
        document.mime_type = mime;
        document.size = file.length();
        document.attributes.addAll(attributes);
        TLRPC.TL_messageMediaDocument result = new TLRPC.TL_messageMediaDocument();
        result.document = document;
        result.flags = TLObject.FLAG_0;
        return result;
    }

    /**
     * Sends an album's files one after another, in the order they were chosen: the other side numbers its messages
     * as they come, and shows an album's files in that order. Each file is attached to the album, so it is one album
     * on both sides. One answer comes once every file is out, with all their updates, as Telegram's server gives it.
     */
    private TLObject sendMultiMedia(TLRPC.TL_messages_sendMultiMedia request) {
        long peer = peerId(request.peer);
        ArrayList<TLRPC.TL_inputSingleMedia> items = new ArrayList<>(request.multi_media);
        if (items.isEmpty()) {
            return null;
        }
        if (isPostsPeer(request.peer)) {
            // An album posted: its files, in order, with the caption Telegram put on one of them.
            ArrayList<Posts.Upload> files = new ArrayList<>();
            String caption = "";
            ArrayList<TLRPC.MessageEntity> entities = new ArrayList<>();
            for (TLRPC.TL_inputSingleMedia single : items) {
                AlbumItem item = albumItems.remove(mediaRef(single.media));
                if (item != null) {
                    files.add(new Posts.Upload(item.file, item.mime, item.photo, item.attributes, single.random_id));
                }
                if (caption.isEmpty() && single.message != null && !single.message.isEmpty()) {
                    caption = single.message;
                    entities.addAll(single.entities);
                }
            }
            if (files.size() != items.size()) {
                for (Posts.Upload file : files) {
                    file.file.delete();
                }
                files.clear();
            }
            return sendPost(files, caption, entities);
        }
        for (TLRPC.TL_inputSingleMedia single : items) {
            long id = mediaRef(single.media);
            if (!albumItems.containsKey(id) && !XmppBackend.isMediaId(id)) {
                discardAlbum(items, 0);
                return null;
            }
        }
        String album = items.size() > 1 ? java.util.UUID.randomUUID().toString() : null;
        TLRPC.TL_updates all = new TLRPC.TL_updates();
        all.date = now();
        DeferredReply reply = new DeferredReply();
        sendAlbumFrom(peer, items, 0, album, all, reply);
        return reply;
    }

    /** Sends the album's file at this index, and the next once it is out; a file that fails leaves the rest going. */
    private void sendAlbumFrom(long peer, List<TLRPC.TL_inputSingleMedia> items, int index, String album, TLRPC.TL_updates all, DeferredReply reply) {
        if (index == items.size()) {
            if (all.updates.isEmpty()) {
                TLRPC.TL_error fail = new TLRPC.TL_error();
                fail.code = 400;
                fail.text = "MEDIA_EMPTY";
                reply.complete(null, fail);
            } else {
                reply.complete(all, null);
            }
            return;
        }
        TLRPC.TL_inputSingleMedia single = items.get(index);
        long id = mediaRef(single.media);
        AlbumItem item = albumItems.remove(id);
        TLObject sent = item != null
                ? backend.sendFile(peer, item.file, item.mime, item.attributes, item.photo, single.random_id, single.message, album)
                // A picture of the album sent before, which Telegram names instead of uploading it again.
                : backend.resendMedia(peer, id, single.random_id, single.message, album);
        Reply next = (response, error) -> {
            if (response instanceof TLRPC.TL_updates) {
                TLRPC.TL_updates updates = (TLRPC.TL_updates) response;
                all.updates.addAll(updates.updates);
                all.users.addAll(updates.users);
                all.chats.addAll(updates.chats);
            }
            sendAlbumFrom(peer, items, index + 1, album, all, reply);
        };
        if (sent instanceof DeferredReply) {
            ((DeferredReply) sent).attach(next);
        } else {
            next.run(sent, null);
        }
    }

    /** Lets go of the files of an album, from this index on, that will not be sent. */
    private void discardAlbum(List<TLRPC.TL_inputSingleMedia> items, int from) {
        for (int i = from; i < items.size(); i++) {
            AlbumItem item = albumItems.remove(mediaRef(items.get(i).media));
            if (item != null) {
                item.file.delete();
            }
        }
    }

    /**
     * "geo:lat,lon", and for a named place Android's "?q=lat,lon(name)" after it, which Conversations reads as
     * the place's label.
     */
    static String geoUri(TLRPC.InputMedia media) {
        if (!(media.geo_point instanceof TLRPC.TL_inputGeoPoint)) {
            return null;
        }
        String point = String.format(java.util.Locale.US, "%.6f,%.6f", media.geo_point.lat, media.geo_point._long);
        String uri = "geo:" + point;
        if (media instanceof TLRPC.TL_inputMediaVenue && media.title != null && !media.title.trim().isEmpty()) {
            try {
                String label = java.net.URLEncoder.encode(media.title.trim(), "UTF-8").replace("+", "%20");
                uri += "?q=" + point + "(" + label + ")";
            } catch (java.io.UnsupportedEncodingException ignored) {
            }
        }
        return uri;
    }

    private TLObject file(TLRPC.TL_upload_getFile request) {
        if (isMediaRequest(request)) {
            return backend.mediaFile(request.location.id, request.offset, request.limit);
        }
        if (request.location instanceof TLRPC.TL_inputDocumentFileLocation && ReactionCatalog.isReactionDocument(request.location.id)) {
            return ReactionCatalog.file(request.location.id, request.offset, request.limit);
        }
        long photoId;
        if (request.location instanceof TLRPC.TL_inputPeerPhotoFileLocation) {
            photoId = ((TLRPC.TL_inputPeerPhotoFileLocation) request.location).photo_id;
        } else if (request.location instanceof TLRPC.TL_inputPhotoFileLocation) {
            photoId = request.location.id;
        } else {
            return null;
        }
        return backend.photoFile(photoId, request.offset, request.limit);
    }

    private TLObject uploadProfilePhoto(TLRPC.TL_photos_uploadProfilePhoto request) {
        if (request.file == null) {
            return null;
        }
        byte[] image = uploads.take(request.file.id);
        if (image == null) {
            return null;
        }
        TLRPC.Photo photo = backend.updatePhoto(image);
        if (photo == null) {
            return null;
        }
        TLRPC.TL_photos_photo result = new TLRPC.TL_photos_photo();
        result.photo = photo;
        result.users.add(backend.selfUser());
        return result;
    }

    private static int now() {
        return (int) (System.currentTimeMillis() / 1000);
    }

    private TLRPC.TL_updates_state state() {
        TLRPC.TL_updates_state state = new TLRPC.TL_updates_state();
        state.pts = backend.pts();
        state.date = now();
        return state;
    }

    /** An empty difference leaves the app's pts as it is, and a stale pts makes it drop every later update. */
    private TLObject difference(TLRPC.TL_updates_getDifference request) {
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("cogram: getDifference from pts=" + request.pts + " backend pts=" + backend.pts());
        }
        if (request.pts == backend.pts()) {
            TLRPC.TL_updates_differenceEmpty empty = new TLRPC.TL_updates_differenceEmpty();
            empty.date = now();
            return empty;
        }
        TLRPC.TL_updates_difference difference = new TLRPC.TL_updates_difference();
        difference.state = state();
        difference.new_messages.addAll(backend.messagesAfter(request.pts));
        difference.users.addAll(backend.users());
        difference.chats.addAll(backend.roomChats());
        return difference;
    }

    private TLObject dialogs(TLRPC.TL_messages_getDialogs request) {
        TLRPC.TL_messages_dialogs result = new TLRPC.TL_messages_dialogs();
        if (request.offset_id == 0 && request.offset_date == 0) {
            result.dialogs.addAll(backend.dialogs());
            result.messages.addAll(backend.topMessages());
            result.users.addAll(backend.users());
            result.chats.addAll(backend.roomChats());
        }
        result.count = result.dialogs.size();
        return result;
    }

    /** The pinned chats of a folder, in order. Telegram unpins whatever this answer does not name. */
    private TLObject pinnedDialogs(TLRPC.TL_messages_getPinnedDialogs request) {
        TLRPC.TL_messages_peerDialogs result = new TLRPC.TL_messages_peerDialogs();
        result.state = state();
        if (!chatList.hasPins()) {
            return result;
        }
        ArrayList<TLRPC.Dialog> dialogs = new ArrayList<>(backend.dialogs());
        result.messages.addAll(backend.topMessages());
        result.users.addAll(backend.users());
        result.chats.addAll(backend.roomChats());
        if (assistant != null) {
            dialogs.add(assistant.dialog(result.messages));
            result.users.add(assistant.user());
        }
        result.dialogs.addAll(chatList.pinned(dialogs, request.folder_id));
        return result;
    }

    private TLObject peerDialogs(TLRPC.TL_messages_getPeerDialogs request) {
        TLRPC.TL_messages_peerDialogs result = new TLRPC.TL_messages_peerDialogs();
        result.state = state();
        List<TLRPC.Dialog> dialogs = backend.dialogs();
        for (TLRPC.InputDialogPeer inputPeer : request.peers) {
            if (inputPeer instanceof TLRPC.TL_inputDialogPeer) {
                TLRPC.InputPeer input = ((TLRPC.TL_inputDialogPeer) inputPeer).peer;
                long peer = peerId(input);
                boolean found = false;
                for (TLRPC.Dialog dialog : dialogs) {
                    if (dialog.peer.user_id == peer || dialog.peer.channel_id == peer) {
                        result.dialogs.add(dialog);
                        found = true;
                    }
                }
                // After a fresh sign-in the engine has no chat yet with someone whose messages are
                // only on the server. With no dialog Telegram never asks for the history and keeps
                // loading, while an empty one makes it ask, and asking fetches the server's archive.
                if (!found && input instanceof TLRPC.TL_inputPeerUser && backend.isKnownUser(peer)) {
                    TLRPC.TL_dialog empty = new TLRPC.TL_dialog();
                    empty.id = peer;
                    empty.peer = new TLRPC.TL_peerUser();
                    empty.peer.user_id = peer;
                    empty.notify_settings = new TLRPC.TL_peerNotifySettings();
                    result.dialogs.add(empty);
                }
                // The feed and people's posts channels are in no chat list; with no dialog, Telegram never asks for
                // their posts and keeps loading. An empty one makes it ask (see XmppBackend#posts).
                if (!found && input instanceof TLRPC.TL_inputPeerChannel && isPostsFeedOrChannel(peer)) {
                    TLRPC.TL_dialog empty = new TLRPC.TL_dialog();
                    empty.id = -peer;
                    empty.peer = new TLRPC.TL_peerChannel();
                    empty.peer.channel_id = peer;
                    empty.notify_settings = new TLRPC.TL_peerNotifySettings();
                    result.dialogs.add(empty);
                }
            }
        }
        result.messages.addAll(backend.topMessages());
        for (TLRPC.InputDialogPeer inputPeer : request.peers) {
            if (assistant != null && inputPeer instanceof TLRPC.TL_inputDialogPeer && AssistantBot.isAssistant(((TLRPC.TL_inputDialogPeer) inputPeer).peer)) {
                result.dialogs.add(assistant.dialog(result.messages));
                result.users.add(assistant.user());
            }
        }
        result.users.addAll(backend.users());
        result.chats.addAll(backend.roomChats());
        return result;
    }

    /** Answers once the chat's history is on the device, which the first time can mean fetching it. */
    private TLObject history(TLRPC.TL_messages_getHistory request) {
        DeferredReply reply = new DeferredReply();
        GatewayBackend current = backend;
        current.whenHistoryReady(peerId(request.peer), () -> queue.postRunnable(() -> {
            if (backend == current) {
                reply.complete(historyNow(request), null);
            }
        }));
        return reply;
    }

    private TLObject historyNow(TLRPC.TL_messages_getHistory request) {
        TLRPC.TL_messages_messages result = new TLRPC.TL_messages_messages();
        result.messages.addAll(backend.history(peerId(request.peer), request.offset_id, request.add_offset, request.limit, request.max_id, request.min_id));
        result.users.addAll(backend.users());
        result.chats.addAll(backend.roomChats());
        if (BuildVars.LOGS_ENABLED) {
            int size = result.messages.size();
            FileLog.d("cogram: history peer=" + peerId(request.peer)
                    + " offset_id=" + request.offset_id + " add_offset=" + request.add_offset
                    + " limit=" + request.limit + " max_id=" + request.max_id + " min_id=" + request.min_id
                    + " returned=" + size
                    + (size > 0 ? " newest=" + result.messages.get(0).id + " oldest=" + result.messages.get(size - 1).id : ""));
        }
        return result;
    }
}
