package org.telegram.cogram;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.tgnet.tl.TL_update;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import de.gultsch.common.MiniUri;
import eu.siacs.conversations.Conversations;
import eu.siacs.conversations.crypto.axolotl.AxolotlService;
import eu.siacs.conversations.crypto.axolotl.FingerprintStatus;
import eu.siacs.conversations.crypto.axolotl.XmppAxolotlSession;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Contact;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.persistance.ColumnCodec;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.entities.MucOptions;
import eu.siacs.conversations.entities.RtpSessionStatus;
import eu.siacs.conversations.entities.Transferable;
import eu.siacs.conversations.http.HttpConnectionManager;
import eu.siacs.conversations.persistance.DatabaseBackend;
import eu.siacs.conversations.persistance.FileBackend;
import eu.siacs.conversations.utils.Compatibility;
import eu.siacs.conversations.utils.MimeUtils;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.ui.interfaces.OnAvatarPublication;
import eu.siacs.conversations.xmpp.Jid;
import im.conversations.android.xmpp.IqErrorException;
import im.conversations.android.xmpp.NodeConfiguration;
import im.conversations.android.xmpp.model.muc.Affiliation;
import eu.siacs.conversations.xmpp.jingle.RtpCapability;
import eu.siacs.conversations.xmpp.manager.AvatarManager;
import eu.siacs.conversations.xmpp.manager.DiscoManager;
import eu.siacs.conversations.xmpp.manager.DisplayedManager;
import eu.siacs.conversations.xmpp.manager.HttpUploadManager;
import eu.siacs.conversations.xmpp.manager.MessageArchiveManager;
import eu.siacs.conversations.xmpp.manager.ModerationManager;
import eu.siacs.conversations.xmpp.manager.MultiUserChatManager;
import eu.siacs.conversations.xmpp.manager.PepManager;
import eu.siacs.conversations.xmpp.manager.PresenceManager;
import eu.siacs.conversations.xmpp.manager.PubSubManager;
import eu.siacs.conversations.xmpp.manager.ReactionManager;

/**
 * Serves one-to-one chats from the Conversations engine. Messages are sent unencrypted for now, and
 * group chats are left out; both come in later phases.
 */
final class XmppBackend implements GatewayBackend {

    private static final int HISTORY_SCAN_FACTOR = 2;
    private static final int HISTORY_AROUND_LIMIT = 2000;
    private static final long ARCHIVE_WAIT_MS = 8000;
    private static final long ARCHIVE_POLL_MS = 200;
    private static final long ARCHIVE_RELEASE_FALLBACK_MS = 30000;
    private static final String TEXT_FILE = "📎";
    // Marks, among a contact's known devices, that their whole list was seen and not only single ones.
    private static final String DEVICES_LISTED = "listed";
    private static final String PREFERENCE_DEVICES = "devices_";
    private static final String PREFERENCE_NEW_DEVICE = "new_device_";
    private static final long MEDIA_HOST_RETRY_MS = 60_000;
    private static final long ROOM_SETTLE_MS = 3_000;
    private static final String TEXT_UNREADABLE = "🔒";
    private static final int PHOTO_DC_ID = 1;
    private static final int PHOTO_SMALL_SIDE = 160;
    // Presence carries no expiry, so an online contact stays online until their presence goes away.
    private static final int ONLINE_EXPIRES_SECONDS = 86400;
    private static final int AVATAR_PUBLISH_TIMEOUT_SECONDS = 60;
    private static final int AVATAR_ECHO_WAIT_MS = 10000;
    private static final int AVATAR_ECHO_POLL_MS = 200;
    private static final int CALL_HISTORY_SCAN = 500;
    private static final String CONTACT_REQUEST_PREFIX = "contact-request:";
    private static final String PREFERENCE_LAST_SEEN = "seen_";
    private static final String PREFERENCE_CHANNEL_PTS = "channel_pts_";
    private static final String ROOM_CREATED_PREFIX = "room-created:";
    private static final String ERROR_NO_OMEMO = "USER_PRIVACY_RESTRICTED";
    private static final String ERROR_ROOM_FAILED = "CHAT_INVALID";
    private static final String ERROR_NOT_ADMIN = "CHAT_ADMIN_REQUIRED";
    // Avatars are numbered by their hash, which stays below this bit, so files never share a number with one.
    private static final long MEDIA_ID_BASE = 1L << 62;
    // Marks the files of posts, which the gateway serves apart from chats' (see CogramGateway#dispatch).
    private static final long POST_MEDIA = 1L << 61;
    // Where the previews of posts' pictures and videos are kept, apart from every file of Telegram's own.
    private static final long POST_THUMB_VOLUME = -0x50686f67L;
    // A download that has not moved on for this long is given up; a large one may take far longer in all.
    private static final long DOWNLOAD_STALL_MS = 2 * 60 * 1000L;
    private static final long DOWNLOAD_POLL_MS = 250;
    private static final long SESSION_TIMEOUT_MS = 20000;
    private static final String ERROR_SEND_FAILED = "COGRAM_SEND_FAILED";
    private static final String PREFERENCE_UNENCRYPTED = "unencrypted_";
    // Timed files: their marker by sender and file id, when each opened one is to go, and who takes them.
    private static final String PREFERENCE_TIMED = "timed_";
    /** On a marker that came unencrypted or from a device not trusted: it does not count for an encrypted file. */
    private static final String TIMED_UNTRUSTED = "untrusted";
    private static final String PREFERENCE_TIMED_OPENED = "timed_opened_";
    private static final String PREFERENCE_TIMED_PEER = "timed_peer_";
    private static final String PREFERENCE_STORIES_PEER = "stories_peer_";
    // The people we keep as close friends, and those whose stories we hid, by peer id; both only on this device.
    private static final String PREFERENCE_CLOSE_FRIENDS = "stories_close_friends";
    private static final String PREFERENCE_STORIES_HIDDEN = "stories_hidden";
    // Polls: what is known of each poll's votes, and the room of each room poll by its author and id.
    private static final String PREFERENCE_POLL = "poll_";
    private static final String PREFERENCE_POLL_ROOM = "poll_room_";
    // Copies of files on their way into new messages, in the cache directory.
    private static final String RESEND_COPY = "resend_";
    private static final String FORWARD_COPY = "forward_";

    private final Context context = ApplicationLoader.applicationContext;
    private final SharedPreferences preferences = EncryptedPreferences.of(context, Posts.SETTINGS);
    private final XmppIdMap ids = new XmppIdMap(context);
    private final XmppStories stories = new XmppStories(ids, new StoriesHost());
    private final XmppPosts posts = new XmppPosts(ids, new PostsHost());
    /** Our own devices, for Telegram's devices page. */
    private final AccountDevices devices = new AccountDevices(new AccountDevices.Host() {
        @Override
        public Account account() {
            return currentAccount();
        }

        @Override
        public void signOutHere() {
            // The backend serves the app's first account only (CogramGateway.selectBackend). Logging out as the user
            // would sends Telegram's auth.logOut, which removes the account here too (signOut below).
            AndroidUtilities.runOnUIThread(() -> MessagesController.getInstance(0).performLogout(1));
        }
    });
    private final ExecutorService events = Executors.newSingleThreadExecutor();
    private static final long SYNC_WAKE_LOCK_MS = 5_000;
    // At most this long awake for one post's upload.
    private static final long POST_WAKE_LOCK_MS = 30L * 60 * 1000;
    private final PowerManager.WakeLock syncWakeLock = createSyncWakeLock(context);
    // Chats whose server archive is being fetched for a history answer; see whenHistoryReady.
    private final Set<Long> awaitingArchive = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ScheduledExecutorService archiveWaits = Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean syncPending = new AtomicBoolean();
    // The engine holds its listeners weakly, so a listener nothing else refers to stops being called.
    private final XmppConnectionService.OnConversationUpdate conversationListener = this::scheduleSync;
    private final XmppConnectionService.OnRosterUpdate rosterListener = this::scheduleSync;
    private final ArrayList<Runnable> waiting = new ArrayList<>();
    // Waits for encryption keys one message at a time in each chat, so its messages keep their order.
    private final ChatQueues outbox = new ChatQueues();
    private static final String NEW_ROOM_QUEUE = "";
    private final SendTimings sendTimings = new SendTimings();
    private final Map<Long, PendingSend> pendingSends = new LinkedHashMap<>();
    // Messages the engine deleted, which Telegram learns about with the next sync.
    private final Set<Integer> pendingDeletes = java.util.concurrent.ConcurrentHashMap.newKeySet();
    // What Telegram last received of each message's text and reactions, so changes are sent as edits.
    private final Map<Integer, String> snapshots = new HashMap<>();
    // The chat each message found only in the engine's database is in, the latest few, read without the lock.
    private final Map<String, Conversation> storedIn = java.util.Collections.synchronizedMap(
            new LinkedHashMap<String, Conversation>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Conversation> eldest) {
                    return size() > 64;
                }
            });
    // Each poll's votes as read from storage, changed only under this object's lock.
    private final Map<String, Polls.Record> pollRecords = new java.util.concurrent.ConcurrentHashMap<>();
    // Our anonymous polls whose counts are on their way to the room.
    private final Set<String> talliesSending = java.util.concurrent.ConcurrentHashMap.newKeySet();
    // Called from the engine's threads, so it takes no lock of this class, which calls into the engine.
    private final XmppConnectionService.OnMessageChange messageChange = new XmppConnectionService.OnMessageChange() {
        @Override
        public void onMessageReplaced(Message message, String previousUuid) {
            ids.replaceUuid(previousUuid, message.getUuid());
        }

        @Override
        public void onMessageDeleted(String uuid) {
            int id = ids.findMessage(uuid);
            if (id != 0) {
                pendingDeletes.add(id);
            }
            // A story's file has an id too, for Telegram to fetch it, so both are asked.
            boolean story = stories.onDeleted(uuid);
            if (id != 0 || story) {
                scheduleSync();
            }
        }

        @Override
        public void onRoomMemberChanged(Conversation room, Jid member, boolean wasMember, boolean isMember) {
            memberChanges.add(new RoomMemberChange(room, member, isMember));
            scheduleSync();
        }

        @Override
        public void onDevicesSeen(Account account, Jid owner, Set<Integer> devices, boolean listed) {
            if (listed && owner.asBareJid().equals(account.getJid().asBareJid())) {
                // Also on every connection, and while the app is locked.
                XmppBackend.this.devices.onOwnListSeen(account);
                return;
            }
            if (rememberDevices(account, owner.asBareJid(), devices, listed)) {
                newDevices.putIfAbsent(owner.asBareJid(), false);
                scheduleSync();
            }
        }

        @Override
        public void onDeviceKeyReplaced(Account account, Jid owner) {
            // Our own devices' keys are on the devices page.
            if (!owner.asBareJid().equals(account.getJid().asBareJid())) {
                newDevices.put(owner.asBareJid(), true);
                scheduleSync();
            }
        }

        @Override
        public void onMessageEncrypted(Message message, int keys, int keyBytes, long millis) {
            sendTimings.encrypted(message.getUuid(), keys, keyBytes, millis);
        }
    };
    // Contacts who have a device they did not have before, or (true) one whose key was replaced, whom the next sync
    // tells about in their chats.
    private final Map<Jid, Boolean> newDevices = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class RoomMemberChange {
        final Conversation room;
        final Jid member;
        final boolean joined;

        RoomMemberChange(Conversation room, Jid member, boolean joined) {
            this.room = room;
            this.member = member;
            this.joined = joined;
        }
    }
    private final java.util.Queue<RoomMemberChange> memberChanges = new java.util.concurrent.ConcurrentLinkedQueue<>();
    // Room members who are not contacts, so Telegram knows who wrote what.
    private final Map<Long, TLRPC.User> roomUsers = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Long, Integer> readOutboxMax = new HashMap<>();
    // Telegram knows photos by number, and the engine knows avatars by their hash.
    private final Map<Long, String> avatarsByPhotoId = new HashMap<>();
    // What Telegram last received about each user, so only changes are sent again.
    private final Map<Long, String> sentUsers = new HashMap<>();
    private final Set<Long> onlinePeers = new HashSet<>();
    private final long selfId;
    private TLRPC.User self;
    private volatile XmppCalls calls;

    private final XmppCalls.Peers callPeers = new XmppCalls.Peers() {
        @Override
        public long peerId(Jid address) {
            return ids.peerId(address.asBareJid().toString());
        }

        @Override
        public String address(long peerId) {
            return ids.peerJid(peerId);
        }

        @Override
        public void callEnded(String sessionId, String reason) {
            preferences.edit().putString(CALL_REASON_PREFIX + sessionId, reason).apply();
            endedCalls.add(sessionId);
            // The engine writes the call's entry as the call ends, so it is shown right after.
            scheduleSync();
            settleLater(1_000);
        }

        @Override
        public void push(TLRPC.Updates updates, long peerId) {
            UpdatesListener target;
            synchronized (XmppBackend.this) {
                TLRPC.User user = user(peerId);
                if (user != null) {
                    updates.users.add(user);
                }
                target = listener;
            }
            if (target != null) {
                target.onUpdates(updates);
            }
        }
    };
    private final XmppChatStates chatStates = new XmppChatStates(context, new XmppChatStates.Peers() {
        @Override
        public Conversation chat(long userId) {
            final XmppConnectionService engine;
            final Account account;
            synchronized (XmppBackend.this) {
                engine = service;
                account = engine == null ? null : account();
            }
            final String jid = ids.peerJid(userId);
            if (account == null || jid == null) return null;
            final Conversation chat = engine.find(account, Jid.of(jid));
            return chat == null || isRoom(chat) ? null : chat;
        }

        @Override
        public long userId(Account account, Jid address) {
            final XmppConnectionService engine;
            synchronized (XmppBackend.this) {
                engine = service;
            }
            final Conversation chat = engine == null ? null : engine.find(account, address);
            return chat == null || isRoom(chat) ? 0 : ids.peerId(address.toString());
        }

        @Override
        public void push(TLRPC.Updates updates, long userId) {
            callPeers.push(updates, userId);
        }
    });
    private UpdatesListener listener;
    private XmppConnectionService service;
    /** For good: signing in again makes a new backend, while work of this one may still come to its turn. */
    private volatile boolean signedOut;
    private int pts;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            XmppConnectionService connected = ((XmppConnectionService.XmppConnectionBinder) binder).getService();
            events.execute(() -> onServiceReady(connected));
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
        }
    };

    XmppBackend() {
        pts = preferences.getInt("pts", 1);
        Jid address = firstAccountAddress(context);
        selfId = ids.peerId(address.asBareJid().toString());
        self = createUser(selfId, address.getLocal(), address.getLocal(), null, onlineStatus(), true);
        // Announced from the first presence on, so contacts know they may send files seen once.
        DiscoManager.APP_FEATURES.add(TimedMedia.FEATURE);
        // Likewise for stories, which only a Phogram that shows them is sent.
        DiscoManager.APP_FEATURES.add(Stories.FEATURE);
        // Posts of the people we follow, which the server pushes as PubSub events.
        // And changes to our own devices' cards, which tell a device another one ended it.
        PubSubManager.appEvents = (account, message) -> {
            posts.onEvent(account, message);
            devices.onEvent(account, message);
        };
        DiscoManager.APP_FEATURES.add(AccountDevices.NODE + "+notify");
        DiscoManager.APP_FEATURES.add(AccountDevices.ENDED_NODE + "+notify");
        // Before the engine starts, so it fetches no file from anyone else's server.
        MediaHosts.start(preferences, address.getDomain().toString());
        HttpConnectionManager.linkPolicy = MediaHosts::allows;
        posts.privateAccount = preferences.getBoolean(PREFERENCE_POSTS_PRIVATE, false);
        // Started as a foreground service, the one way Android lets its connection run on with no screen open.
        // Android refuses it in the background without an exemption; the binding below still creates the service,
        // and the app's next time on screen starts it again (BackgroundHealth.keepEngineRunning).
        Compatibility.startService(context, new Intent(context, XmppConnectionService.class));
        context.bindService(new Intent(context, XmppConnectionService.class), connection, Context.BIND_AUTO_CREATE);
        long started = System.currentTimeMillis();
        events.execute(() -> deleteLeftCopies(started));
    }

    /** Deletes the copies an earlier run of the app was stopped before sending; no message waits for them any more. */
    private void deleteLeftCopies(long before) {
        File[] copies = context.getCacheDir().listFiles((directory, name) -> name.startsWith(RESEND_COPY) || name.startsWith(FORWARD_COPY));
        if (copies == null) {
            return;
        }
        for (File copy : copies) {
            if (copy.lastModified() < before) {
                copy.delete();
            }
        }
    }

    /** One lock for every sync, so a burst of messages keeps the phone awake once, not once per message. */
    private static PowerManager.WakeLock createSyncWakeLock(Context context) {
        PowerManager power = context.getSystemService(PowerManager.class);
        if (power == null) {
            return null;
        }
        PowerManager.WakeLock lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phogram:sync");
        lock.setReferenceCounted(false);
        return lock;
    }

    static boolean hasAccount(Context context) {
        return firstAccountAddress(context) != null;
    }

    private static Jid firstAccountAddress(Context context) {
        Collection<DatabaseBackend.AccountWithOptions> accounts = Conversations.getInstance(context).getAccounts();
        for (Jid address : DatabaseBackend.AccountWithOptions.getAddresses(accounts)) {
            return address;
        }
        return null;
    }

    /** Phogram's content key: while it is shut, the engine receives and stores, and nothing reaches Telegram. */
    private final ContentKey contentKey = ContentKey.of(context);
    private final AtomicBoolean contentListening = new AtomicBoolean();
    // From the moment the app locks until the passcode read everything again: requests wait and Telegram hears
    // nothing, as while the content key is shut, so that nothing reads the text the engine keeps sealed meanwhile.
    private volatile boolean locking;

    /**
     * An upload ends with its process, so a file it left unsent has nothing sending it. It waits again, as a text
     * does: the engine uploads it now, or once the contact is online or the room joined. A timed file is left as it
     * is: sent without its marker's turn, it could arrive as an ordinary one. One whose file is out but whose message
     * was lost on the way goes again too (see isMessageLost).
     */
    private void resumeUploads(XmppConnectionService engine) {
        for (Conversation conversation : engine.getConversations()) {
            ArrayList<Message> messages = new ArrayList<>();
            conversation.populateWithMessages(messages);
            for (Message message : messages) {
                if (!mendStoryFile(engine, conversation, message)
                        && message.getStatus() == Message.STATUS_UNSEND && message.getTransferable() == null && !isTimedSend(message)
                        && (message.needsUploading() ? engine.getFileBackend().getFile(message, false).exists()
                        : isMessageLost(conversation, message))) {
                    message.setStatus(Message.STATUS_WAITING);
                    if (conversation.getAccount().isOnlineAndConnected()) {
                        engine.resendMessage(message, true);
                    }
                }
            }
        }
    }

    // The files' messages found lost and sent again since the app started, each once.
    private final Set<String> sentAgain = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final long LOST_AFTER_MS = 60_000;
    private static final long STORY_LASTS_MS = 24 * 60 * 60 * 1000L;

    /**
     * Whether a contact's file is on the server while the message with its link neither is known to be sent nor waits
     * for the server's answer, so that nothing would ever send it or end it. It keeps its id, by which a phone that
     * did get it knows it.
     */
    private boolean isMessageLost(Conversation conversation, Message message) {
        long age = System.currentTimeMillis() - message.getTimeSent();
        eu.siacs.conversations.xmpp.XmppConnection connection = conversation.getAccount().getXmppConnection();
        if (!message.hasFileOnRemoteHost() || age < LOST_AFTER_MS || isRoom(conversation) || connection == null
                || !conversation.getAccount().isOnlineAndConnected() || connection.isAwaitingAck(message.getUuid())
                || !sentAgain.add(message.getUuid())) {
            return false;
        }
        LockLog.event("engine: a file's message was lost on its way, sent again after " + age / 60_000 + " min");
        return true;
    }

    /**
     * Readies a story's file message left unsent to go again. Before storyCopy named its viewer, each copy but the
     * first went out to nobody: it gets its viewer here. Returns true for one whose story is over, which goes no more.
     */
    private boolean mendStoryFile(XmppConnectionService engine, Conversation conversation, Message message) {
        int status = message.getStatus();
        if (status != Message.STATUS_UNSEND && status != Message.STATUS_WAITING || isRoom(conversation)
                || !message.hasFileOnRemoteHost() || !stories.isStoryFile(message)) {
            return false;
        }
        long age = System.currentTimeMillis() - message.getTimeSent();
        if (age > STORY_LASTS_MS) {
            engine.markMessage(message, Message.STATUS_SEND_FAILED);
            LockLog.event("story: a file's message unsent for " + age / 60_000 + " min ended, its story being over");
            return true;
        }
        if (message.getCounterpart() == null) {
            message.setCounterpart(conversation.getAddress().asBareJid());
            LockLog.event("story: a file's message had no recipient, given its viewer after " + age / 60_000 + " min");
        }
        return false;
    }

    private boolean isTimedSend(Message message) {
        TLRPC.MessageMedia media = storedMedia(ids.findMessage(message.getUuid()));
        return media != null && media.ttl_seconds != 0;
    }

    private void onServiceReady(XmppConnectionService connected) {
        if (signedOut) {
            return;
        }
        // Before the engine connects, so no caption that comes while it catches up is missed.
        eu.siacs.conversations.utils.MessageAttachments.setListener((message, target) -> {
            if (isMedia(message)) {
                Message first = message.getConversation() instanceof Conversation
                        ? messageWithId((Conversation) message.getConversation(), target) : null;
                if (first != null && !mayChange(message, first)) {
                    // Shown on its own, with its mark.
                    return;
                }
                // A file of an album, attached to the album's first file (the first file to itself).
                ids.putAlbumItem(message.getUuid(), target, captionSender(message));
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("cogram: album item " + message.getUuid() + " of " + target + " from " + captionSender(message));
                }
                return;
            }
            if (message.getType() != Message.TYPE_TEXT || TextUtils.isEmpty(message.getBody())) {
                return;
            }
            rememberCaption(message, target, (isAuthentic(message) ? "" : CAPTION_UNTRUSTED) + captionSender(message), message.getBody());
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("cogram: caption " + message.getUuid() + " received for " + target
                        + " from " + captionSender(message) + " status=" + message.getStatus());
            }
            scheduleSync();
        });
        try {
            connected.restoredFromDatabaseLatch.await();
        } catch (InterruptedException e) {
            FileLog.e(e);
            return;
        }
        ArrayList<Runnable> ready;
        synchronized (this) {
            if (signedOut) {
                return;
            }
            service = connected;
            ready = new ArrayList<>();
            // Requests read messages' text, which waits for the passcode while the content key is shut.
            if (!contentClosed()) {
                ready.addAll(waiting);
                waiting.clear();
            }
        }
        if (!contentClosed()) {
            resumeUploads(connected);
        }
        if (contentListening.compareAndSet(false, true)) {
            StrongLock.addPart(enginePart);
            // After the engine's gate: what Telegram kept plain of shown media goes once the key left memory.
            StrongLock.addPart(MediaVault.lockPart());
            MediaVault vault = MediaVault.get();
            if (vault != null) {
                vault.setEngine(mediaEngine);
                vault.migrate();
            }
        }
        if (contentKey.needsPasscode() && contentKey.isOpen()) {
            // The passcode came while the engine read its storage, before it took part: what it read is read again,
            // through the machine, so that no lock is on its way meanwhile.
            StrongLock.machine().reopen(enginePart);
        }
        connected.setOnConversationListChangedListener(conversationListener);
        connected.setOnRosterUpdateListener(rosterListener);
        connected.setOnMessageChangeListener(messageChange);
        DisplayedManager.roomReadListener = roomReadListener;
        eu.siacs.conversations.xmpp.manager.ChatStateManager.incomingListener = chatStates;
        Account account;
        synchronized (this) {
            account = account();
        }
        if (account != null) {
            disableExtraAccounts(connected, account);
            calls = new XmppCalls(connected, account, selfId, callPeers);
            devices.onReady(account);
        }
        events.execute(this::moveToPrivateStorage);
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("cogram: engine ready, releasing " + ready.size() + " waiting requests");
        }
        for (Runnable runnable : ready) {
            runnable.run();
        }
        scheduleSync();
    }

    /**
     * The engine as a part of the strict lock (LockMachine): its gate, and the text it holds in memory. The machine
     * runs each step in order, on its own thread.
     */
    private final class EnginePart implements LockMachine.Part {

        /** The gate closes; once this returns, nothing reads text with the key here, so the key may leave memory. */
        @Override
        public void close() {
            synchronized (XmppBackend.this) {
                // Requests, and the part of a sync that reads the engine's text, run holding this lock: once it is
                // held, none is reading, and none starts.
                locking = true;
            }
            // What is left of a sync only hands Telegram what it read already; waited for all the same, briefly, so
            // that the sealing comes after it on the queue. Bounded: a sync that hangs must not keep the key in memory.
            long start = SystemClock.elapsedRealtime();
            try {
                events.submit(() -> { }).get(SYNC_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                LockLog.event("engine: a sync still ran after " + (SystemClock.elapsedRealtime() - start)
                        + " ms; the key leaves memory all the same");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.ExecutionException e) {
                FileLog.e(e);
            }
        }

        /** The key left memory: the text the engine holds is sealed to its public half, on the engine's queue. */
        @Override
        public void afterLock() {
            XmppConnectionService engine;
            synchronized (XmppBackend.this) {
                engine = service;
            }
            if (engine != null) {
                events.execute(() -> sealLoaded(engine));
            }
        }

        /**
         * The key is open: what the engine keeps is read again, after the sealing of the last lock (the same queue),
         * and waited for, so that the machine says open only once everything reads; then the waiting requests go on.
         */
        @Override
        public void open() {
            try {
                // readAgain lets the waiting requests go itself, so they go even if this stops waiting.
                events.submit(XmppBackend.this::readAgain).get(OPEN_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                LockLog.problem("engine: reading again took over " + OPEN_WAIT_SECONDS + " s; it goes on");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.ExecutionException e) {
                // Reading failed halfway: what waited goes on, rather than wait for good.
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                LockLog.problem("engine: reading again failed: " + cause.getClass().getSimpleName());
                java.util.List<Runnable> ready;
                synchronized (XmppBackend.this) {
                    locking = false;
                    ready = new ArrayList<>(waiting);
                    waiting.clear();
                }
                releaseAll(ready);
            }
        }
    }

    private static final int SYNC_WAIT_SECONDS = 2;
    private static final int OPEN_WAIT_SECONDS = 30;
    private final EnginePart enginePart = new EnginePart();
    /** Runs the requests that waited for the passcode, so that a slow one holds up neither the engine nor the lock. */
    private final ExecutorService released = Executors.newSingleThreadExecutor();

    // The messages the log described as kept for sending, once for each status they had.
    private final Set<String> keptTold = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final int LOGGED_KEPT = 30;

    /** Whether text read with the content key is out of reach: shut, or put away as the app locked. */
    private boolean contentClosed() {
        return locking || contentKey.isShut();
    }

    /**
     * The key left memory: what the engine holds in memory is kept as it is stored, sealed to the key's public half,
     * until the passcode (readAgain). Messages still on their way out keep their text, which is still to be sent.
     */
    private void sealLoaded(XmppConnectionService engine) {
        LockedNotice.startCounting(engine);
        long start = SystemClock.elapsedRealtime();
        int closed = 0;
        int outgoing = 0;
        int plain = 0;
        for (Conversation conversation : engine.getConversations()) {
            ArrayList<Message> messages = new ArrayList<>();
            conversation.populateWithMessages(messages);
            for (Message message : messages) {
                if (message.encodeLoaded()) {
                    closed++;
                }
                String body = message.getBody();
                if (body != null && !body.isEmpty() && !ColumnCodec.isEncoded(body)) {
                    int status = message.getStatus();
                    if (status == Message.STATUS_UNSEND || status == Message.STATUS_WAITING
                            || status == Message.STATUS_OFFERED) {
                        outgoing++;
                        if (keptTold.size() < LOGGED_KEPT && keptTold.add(message.getUuid() + status)) {
                            // What it is, in numbers only, to tell a message that waits from one stuck.
                            long ageMinutes = Math.max(0, (System.currentTimeMillis() - message.getTimeSent()) / 60000);
                            // Whether the connection came again since, and whether the server still answers.
                            eu.siacs.conversations.xmpp.XmppConnection connection = conversation.getAccount().getXmppConnection();
                            long sessionMinutes = connection == null ? -1
                                    : Math.max(0, (System.currentTimeMillis() - connection.getLastSessionEstablished()) / 60000);
                            long heard = connection == null ? 0 : connection.getLastPacketReceived();
                            long heardSeconds = heard == 0 ? -1 : (SystemClock.elapsedRealtime() - heard) / 1000;
                            LockLog.event("engine: kept for sending: status " + status + ", type " + message.getType()
                                    + ", encryption " + message.getEncryption() + ", file " + (message.isFileOrImage() ? 1 : 0)
                                    + ", transfer " + (message.getTransferable() != null ? 1 : 0)
                                    // Whether its file is on the server already, which the engine needs to send it again.
                                    + ", on server " + (message.hasFileOnRemoteHost() ? 1 : 0) + ", here "
                                    + (message.isFileOrImage() && engine.getFileBackend().getFile(message, false).exists() ? 1 : 0)
                                    + ", recipient " + (message.getCounterpart() != null ? 1 : 0) + ", room "
                                    + (conversation.getMode() == Conversation.MODE_MULTI ? 1 : 0) + ", age " + ageMinutes + " min"
                                    + ", connected " + (conversation.getAccount().isOnlineAndConnected() ? 1 : 0)
                                    + ", awaits answer " + (connection != null && connection.isAwaitingAck(message.getUuid()) ? 1 : 0)
                                    + ", story " + (stories.isStoryFile(message) ? 1 : 0)
                                    + ", session " + sessionMinutes + " min, server heard " + heardSeconds + " s ago");
                        }
                    } else {
                        plain++;
                    }
                }
            }
        }
        int kept = ContentColumns.plainKept.getAndSet(0);
        if (kept > 0) {
            LockLog.problem(kept + " values were stored unencrypted: the content key could neither encrypt nor seal");
        }
        // The check: what is not on its way out must now be sealed.
        LockLog.event("engine: " + closed + " messages sealed in memory in " + (SystemClock.elapsedRealtime() - start)
                + " ms, " + outgoing + " still being sent kept");
        if (plain > 0) {
            LockLog.problem("engine: " + plain + " messages stayed readable in memory after locking");
        }
    }

    /**
     * On the engine's queue, once the key opened: the messages read or sealed while it was shut are read again, then
     * the gate opens and the requests that waited go on. Telegram catches up, and text written plain before is
     * encrypted.
     */
    private void readAgain() {
        XmppConnectionService engine;
        synchronized (this) {
            engine = service;
        }
        if (engine == null || !contentKey.isOpen()) {
            // The engine is not ready: it lets the requests go itself (onServiceReady). Locked again meanwhile: the
            // next unlock reads.
            if (engine == null) {
                locking = false;
            }
            return;
        }
        long start = SystemClock.elapsedRealtime();
        int opened = 0;
        for (Conversation conversation : engine.getConversations()) {
            ArrayList<Message> messages = new ArrayList<>();
            conversation.populateWithMessages(messages);
            boolean online = conversation.getAccount().isOnlineAndConnected();
            for (Message message : messages) {
                boolean decoded = message.decodeStored();
                // Only now does its text tell what it links to, and before it goes again.
                boolean over = mendStoryFile(engine, conversation, message);
                if (decoded) {
                    opened++;
                    // Left to send, and held back as its text was not readable (see XmppConnectionService.sendMessage);
                    // only those, so that nothing on its way already goes twice. Offline, the reconnection sends it.
                    if (online && !over && message.getStatus() == Message.STATUS_WAITING) {
                        engine.resendMessage(message, false);
                    }
                }
            }
        }
        ArrayList<Runnable> ready;
        synchronized (this) {
            // Read again before anything asks for text: only now do requests and syncs go on.
            locking = false;
            ready = new ArrayList<>(waiting);
            waiting.clear();
        }
        int unreadable = 0;
        for (Conversation conversation : engine.getConversations()) {
            ArrayList<Message> messages = new ArrayList<>();
            conversation.populateWithMessages(messages);
            for (Message message : messages) {
                if (ColumnCodec.isEncoded(message.getBody())) {
                    unreadable++;
                }
            }
        }
        // The check: once the key is open, every message reads.
        LockLog.event("engine: " + opened + " messages read again in " + (SystemClock.elapsedRealtime() - start) + " ms, "
                + ready.size() + " waiting requests go on");
        if (unreadable > 0) {
            LockLog.problem("engine: " + unreadable + " messages do not read after unlocking");
        }
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("cogram: content opened, " + opened + " messages read again, " + ready.size() + " requests go on");
        }
        LockedNotice.clear(context);
        resumeUploads(engine);
        scheduleSync();
        events.execute(() -> {
            try {
                ContentColumns columns = DataVault.columns(context);
                int moved = ContentMigration.run(engine.databaseBackend.getWritableDatabase(), contentKey, columns,
                        ContentMigration.ENGINE_MESSAGES);
                moved += ContentMigration.runEdits(engine.databaseBackend.getWritableDatabase(), contentKey, columns);
                moved += ContentMigration.run(ids.getWritableDatabase(), contentKey, columns, ContentMigration.APP);
                if (org.telegram.cogram.drawings.DrawingsStore.exists()) {
                    net.zetetic.database.sqlcipher.SQLiteDatabase drawings = org.telegram.cogram.drawings.DrawingsStore.get().getWritableDatabase();
                    moved += ContentMigration.run(drawings, contentKey, columns, ContentMigration.DRAWINGS);
                    ContentMigration.forgetDrawingBounds(drawings);
                }
                if (moved > 0) {
                    FileLog.d("cogram: " + moved + " texts encrypted");
                }
            } catch (RuntimeException e) {
                FileLog.e(e);
            }
        });
        releaseAll(ready);
    }

    private void releaseAll(java.util.List<Runnable> ready) {
        if (ready.isEmpty()) {
            return;
        }
        released.execute(() -> {
            for (Runnable runnable : ready) {
                try {
                    runnable.run();
                } catch (RuntimeException e) {
                    FileLog.e(e);
                }
            }
        });
    }

    private void scheduleSync() {
        if (signedOut) {
            return;
        }
        // What arrived must reach Telegram's notification before the phone sleeps again. Telegram posts it on its
        // own queues after sync() returns, so the lock runs out by itself rather than being released here.
        if (syncWakeLock != null) {
            syncWakeLock.acquire(SYNC_WAKE_LOCK_MS);
        }
        if (syncPending.compareAndSet(false, true)) {
            events.execute(() -> {
                syncPending.set(false);
                sync();
            });
        }
    }

    private volatile boolean mediaHostAsked;
    private volatile long nextMediaHostAsk;

    /**
     * Asks our server, once each time the app starts, for a place to upload to, only to learn the address it
     * keeps files at (see MediaHosts). Nothing is uploaded, and the server forgets the place by itself.
     */
    private void learnMediaHost() {
        Account account;
        synchronized (this) {
            account = service == null ? null : account();
        }
        long time = System.currentTimeMillis();
        if (mediaHostAsked || time < nextMediaHostAsk || account == null || !account.isOnlineAndConnected()) {
            return;
        }
        nextMediaHostAsk = time + MEDIA_HOST_RETRY_MS;
        whenDone(account.getXmppConnection().getManager(HttpUploadManager.class).request("file.bin", "application/octet-stream", 1, null), slot -> {
            mediaHostAsked = true;
            if (MediaHosts.learn(slot.get)) {
                // Files that were shown as text until now can be shown as files.
                scheduleSync();
            }
        }, () -> {
        });
    }

    // What the user chose in the privacy settings and the server keeps: who reads our posts and our photo.
    private final ExecutorService privacyWork = Executors.newSingleThreadExecutor();
    private volatile long privacySession;
    private volatile long nextPrivacySync;
    private static final long PRIVACY_RETRY_MS = 60_000;
    private static final long SAME_SESSION_MS = 2_000;
    // Set once the choice for the photo was applied on the server; versions before only kept it here.
    private static final String PREFERENCE_PHOTO_PRIVACY_APPLIED = "photo_privacy_applied";
    private static final long PRIVACY_TIMEOUT_SECONDS = 20;

    /** Once in each session: takes from the server what another of our devices may have changed. */
    private void syncPrivacy() {
        Account account;
        synchronized (this) {
            account = service == null ? null : account();
        }
        long time = System.currentTimeMillis();
        if (account == null || !account.isOnlineAndConnected() || time < nextPrivacySync) {
            return;
        }
        // Computed from the time since, so it is not to the millisecond the same each time.
        long session = account.getXmppConnection().getLastSessionEstablished();
        if (Math.abs(session - privacySession) < SAME_SESSION_MS) {
            return;
        }
        nextPrivacySync = time + PRIVACY_RETRY_MS;
        privacyWork.execute(() -> {
            if (!account.getXmppConnection().getManager(PepManager.class).isAvailable()) {
                return;
            }
            privacySession = session;
            posts.syncPrivacy();
            syncPhotoPrivacy(account);
            commentsWork.execute(this::updateCommentsNow);
        });
    }

    /**
     * Whether the server copies the photo to the profile card (vCard), which anyone may read, so that the photo
     * cannot be kept from anyone.
     */
    private static boolean copiesPhotoOpenly(Account account) {
        return account.getXmppConnection().getManager(AvatarManager.class).hasPepToVCardConversion();
    }

    /** Applies a choice made before versions that could, and else shows who may see the photo as the server has it. */
    private void syncPhotoPrivacy(Account account) {
        if (copiesPhotoOpenly(account)) {
            CogramGateway.keepPhotoPrivacy(CogramGateway.PRIVACY_EVERYBODY);
            return;
        }
        int chosen = CogramGateway.photoPrivacy();
        if (chosen != CogramGateway.PRIVACY_EVERYBODY && !preferences.getBoolean(PREFERENCE_PHOTO_PRIVACY_APPLIED, false)) {
            applyPhotoPrivacy(account, chosen);
            return;
        }
        try {
            NodeConfiguration.AccessModel access = account.getXmppConnection().getManager(AvatarManager.class)
                    .getPepAccessModel().get(PRIVACY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            CogramGateway.keepPhotoPrivacy(access == NodeConfiguration.AccessModel.OPEN ? CogramGateway.PRIVACY_EVERYBODY
                    : access == NodeConfiguration.AccessModel.PRESENCE ? CogramGateway.PRIVACY_CONTACTS : CogramGateway.PRIVACY_NOBODY);
        } catch (Exception e) {
            // No photo was published yet, or the server did not answer: the choice here stays.
            FileLog.d("cogram: photo privacy not read: " + e.getMessage());
        }
    }

    /** Tells the server who may read our photo. Returns whether it holds now, also for a photo published later. */
    private boolean applyPhotoPrivacy(Account account, int mode) {
        try {
            account.getXmppConnection().getManager(AvatarManager.class).reconfigure(photoAccess(mode))
                    .get(PRIVACY_TIMEOUT_SECONDS * 2, TimeUnit.SECONDS);
        } catch (Exception e) {
            Throwable cause = e.getCause();
            eu.siacs.conversations.xml.Element error = cause instanceof IqErrorException ? ((IqErrorException) cause).getResponse().findChild("error") : null;
            if (error == null || error.findChild("item-not-found") == null) {
                FileLog.e("cogram: photo privacy not applied", e);
                return false;
            }
        }
        preferences.edit().putBoolean(PREFERENCE_PHOTO_PRIVACY_APPLIED, true).apply();
        return true;
    }

    private static NodeConfiguration photoAccess(int mode) {
        return mode == CogramGateway.PRIVACY_EVERYBODY ? NodeConfiguration.OPEN
                : mode == CogramGateway.PRIVACY_CONTACTS ? NodeConfiguration.PRESENCE : NodeConfiguration.WHITELIST;
    }

    @Override
    public TLObject setPhotoPrivacy(int mode, Supplier<TLObject> applied) {
        DeferredReply reply = new DeferredReply();
        privacyWork.execute(() -> {
            Account account;
            synchronized (XmppBackend.this) {
                account = service == null ? null : account();
            }
            if (account == null || !account.isOnlineAndConnected()) {
                reply.complete(null, roomError(CogramGateway.ERROR_PRIVACY_NOT_APPLIED));
            } else if (mode != CogramGateway.PRIVACY_EVERYBODY && copiesPhotoOpenly(account)) {
                reply.complete(null, roomError(CogramGateway.ERROR_PHOTO_PUBLIC));
            } else if (applyPhotoPrivacy(account, mode)) {
                reply.complete(applied.get(), null);
            } else {
                reply.complete(null, roomError(CogramGateway.ERROR_PRIVACY_NOT_APPLIED));
            }
        });
        return reply;
    }

    /**
     * Adds to the devices a contact is known to have, and says whether one is new. Those on the first list
     * seen of a contact are not, nor those met before it.
     */
    private boolean rememberDevices(Account account, Jid owner, Set<Integer> devices, boolean listed) {
        if (devices.isEmpty() || owner.equals(account.getJid().asBareJid())) {
            return false;
        }
        String key = PREFERENCE_DEVICES + account.getJid().asBareJid() + "/" + owner;
        synchronized (newDevices) {
            Set<String> known = preferences.getStringSet(key, Collections.emptySet());
            Set<String> all = new HashSet<>(known);
            boolean added = false;
            for (int device : devices) {
                added |= all.add(String.valueOf(device));
            }
            if (listed) {
                all.add(DEVICES_LISTED);
            }
            boolean isNew = added && known.contains(DEVICES_LISTED);
            if (all.size() != known.size()) {
                SharedPreferences.Editor editor = preferences.edit().putStringSet(key, all);
                if (isNew) {
                    editor.putBoolean(newDeviceKey(account, owner), true);
                }
                editor.apply();
            }
            return isNew;
        }
    }

    /** Tells of a contact's new device, or a device's new key, in their chat and in the encrypted rooms they are in. */
    private void collectNewDevices(List<TLRPC.Updates> updates) {
        for (Jid owner : newDevices.keySet()) {
            boolean keyReplaced = Boolean.TRUE.equals(newDevices.remove(owner));
            for (Conversation conversation : chats()) {
                if (loadedMessages(conversation).isEmpty() || conversation.getNextEncryption() != Message.ENCRYPTION_AXOLOTL) {
                    continue;
                }
                if (!isRoom(conversation)) {
                    if (conversation.getAddress().asBareJid().equals(owner)) {
                        updates.add(newMessageUpdate(newDeviceMessage(conversation, owner, keyReplaced)));
                    }
                    continue;
                }
                for (MucOptions.User member : roomMembers(conversation)) {
                    if (member.getRealJid() != null && member.getRealJid().asBareJid().equals(owner)) {
                        updates.add(channelMessageUpdate(newDeviceMessage(conversation, owner, keyReplaced)));
                        break;
                    }
                }
            }
        }
    }

    private TLRPC.Message newDeviceMessage(Conversation conversation, Jid owner, boolean keyReplaced) {
        boolean room = isRoom(conversation);
        long peerId = peerId(conversation);
        TLRPC.User user = memberUser(owner, null, false);
        if (room) {
            roomUsers.putIfAbsent(user.id, user);
        }
        long time = System.currentTimeMillis();
        TLRPC.TL_messageActionCustomAction action = new TLRPC.TL_messageActionCustomAction();
        // With a verified contact the engine sends nothing to the new device yet.
        boolean held = conversation.getAccount().getAxolotlService().hasVerifiedKeys(owner.toString());
        action.message = LocaleController.formatString(keyReplaced ? R.string.PhogramDeviceKeyReplaced : held ? R.string.PhogramNewDeviceHeld
                : room ? R.string.PhogramNewDevice : R.string.PhogramNewDeviceAsk, UserObject.getUserName(user));
        TLRPC.TL_messageService tl = new TLRPC.TL_messageService();
        tl.id = ids.messageId("new-device:" + java.util.UUID.randomUUID(), time);
        tl.date = (int) (time / 1000);
        tl.peer_id = peerOf(peerId, room);
        tl.from_id = peerUser(user.id);
        tl.dialog_id = room ? -peerId : peerId;
        tl.action = action;
        tl.silent = true;
        tl.flags = TLObject.FLAG_8;
        return tl;
    }

    /** Whether the person muted the chat, as Telegram's own notifications tell it: for itself, or with all its kind. */
    private boolean isMuted(XmppConnectionService engine, String address) {
        long id = ids.peerId(address);
        boolean room = false;
        for (Conversation conversation : engine.getConversations()) {
            room |= isRoom(conversation) && address.equals(conversation.getAddress().asBareJid().toString());
        }
        return org.telegram.messenger.MessagesController.getInstance(org.telegram.messenger.UserConfig.selectedAccount)
                .isDialogMuted(room ? -id : id, 0);
    }

    /** Passes on what the engine has that Telegram has not seen. */
    private void sync() {
        if (contentClosed()) {
            // Stored but not readable until the passcode: Telegram hears of it then, and now only a notice without text.
            XmppConnectionService engine;
            synchronized (this) {
                engine = service;
            }
            if (engine != null) {
                LockedNotice.update(context, engine, address -> isMuted(engine, address));
            }
            // Reads no text, and a lost phone, which stays locked, has to learn that it was ended.
            devices.tick();
            return;
        }
        if (System.currentTimeMillis() >= nextTimedDeletion) {
            deleteSeenTimedMedia();
        }
        learnMediaHost();
        devices.tick();
        syncPrivacy();
        ArrayList<TLRPC.Updates> updates = new ArrayList<>();
        ArrayList<Runnable> finishedSends = new ArrayList<>();
        UpdatesListener target;
        final long asked = System.currentTimeMillis();
        long locked;
        int ptsBefore;
        synchronized (this) {
            if (service == null) {
                // Signed out since this was scheduled; its ids are erased and must not be made again.
                return;
            }
            locked = System.currentTimeMillis();
            ptsBefore = pts;
            target = listener;
            // A first sync after sign-in numbers the whole archive, which only one commit keeps fast.
            ids.inTransaction(() -> {
                collectFinishedSends(finishedSends);
                collectUpdates(updates);
                return null;
            });
        }
        long released = System.currentTimeMillis();
        UnlockTimings.took(UnlockTimings.SYNC, released - locked);
        if (BuildVars.LOGS_ENABLED) {
            int newMessages = 0;
            for (TLRPC.Updates update : updates) {
                if (update instanceof TLRPC.TL_updateShortMessage) {
                    newMessages++;
                } else if (update instanceof TLRPC.TL_updates) {
                    for (TLRPC.Update inner : ((TLRPC.TL_updates) update).updates) {
                        if (inner instanceof TL_update.TL_updateNewMessage || inner instanceof TL_update.TL_updateNewChannelMessage) {
                            newMessages++;
                        }
                    }
                }
            }
            FileLog.d("cogram: sync updates = " + updates.size() + " new messages = " + newMessages
                    + " pts " + ptsBefore + " -> " + pts + " lockWait=" + (locked - asked)
                    + " lockHeld=" + (released - locked) + " listener = " + (target != null));
        }
        for (Runnable finished : finishedSends) {
            finished.run();
        }
        if (target != null) {
            for (TLRPC.Updates update : updates) {
                target.onUpdates(update);
            }
        }
    }

    /** A message Telegram shows as sending until the engine reports what became of it. */
    private static final class PendingSend {
        /** The message whose sending answers Telegram; a story moves it to the next viewer when OMEMO fails. */
        volatile Message message;
        final long randomId;
        final Supplier<TLObject> response;
        final DeferredReply reply = new DeferredReply();
        volatile boolean failed;
        volatile String error = ERROR_SEND_FAILED;
        /** Our story, which may be taken as posted once its file is out (see storyAnswerLost). */
        volatile boolean story;
        /** Since when its message waits for the server's answer, on the elapsed clock; 0 while it does not. */
        long unackedSince;

        PendingSend(Message message, long randomId, Supplier<TLObject> response) {
            this.message = message;
            this.randomId = randomId;
            this.response = response;
        }
    }

    /** The captions waiting for their file to be out, by the file's random id. */
    private final Map<Long, Message> captionsAfter = new java.util.concurrent.ConcurrentHashMap<>();

    private PendingSend track(Message message, long randomId, Supplier<TLObject> response) {
        PendingSend send = new PendingSend(message, randomId, response);
        pendingSends.put(randomId, send);
        ids.rememberSend(randomId, message.getUuid());
        return send;
    }

    private void failSend(PendingSend send) {
        failSend(send, ERROR_SEND_FAILED);
    }

    /** How long our story waits for the server to say it took the file's message, which a weak network can lose. */
    private static final long STORY_ANSWER_MS = 60_000;

    /**
     * Whether our story's file is out and its message went to the server, whose answer did not come in time. Telegram
     * would otherwise show the story uploading until the first viewer's phone says it arrived, which may take hours.
     * The message itself keeps waiting for its answer, and the engine sends it again after a new connection, once that
     * viewer is online. The timer only makes a sync come when the time is up.
     */
    private boolean storyAnswerLost(PendingSend send) {
        Message message = send.message;
        if (message.getStatus() != Message.STATUS_UNSEND || message.getTransferable() != null || message.needsUploading()) {
            send.unackedSince = 0;
            return false;
        }
        long now = SystemClock.elapsedRealtime();
        if (send.unackedSince == 0) {
            send.unackedSince = now;
            settleTimer.schedule(this::scheduleSync, STORY_ANSWER_MS, TimeUnit.MILLISECONDS);
            return false;
        }
        if (now - send.unackedSince < STORY_ANSWER_MS) {
            return false;
        }
        LockLog.event("story: its file is out, the server's answer did not come in " + (now - send.unackedSince) / 1000
                + " s, taken as posted");
        return true;
    }

    /** Whether Telegram still waits to hear that this file of our story is out. */
    private synchronized boolean isStoryPending(Message message) {
        for (PendingSend send : pendingSends.values()) {
            if (send.story && send.message.getUuid().equals(message.getUuid())) {
                return true;
            }
        }
        return false;
    }

    private void failSend(PendingSend send, String error) {
        send.error = error;
        send.failed = true;
        scheduleSync();
    }

    /** Answers the sends that ended, first of all so their pts come before those of other updates. */
    private void collectFinishedSends(List<Runnable> finished) {
        for (Iterator<PendingSend> iterator = pendingSends.values().iterator(); iterator.hasNext(); ) {
            PendingSend send = iterator.next();
            int status = send.message.getStatus();
            boolean delivered = status == Message.STATUS_SEND || status == Message.STATUS_SEND_RECEIVED
                    || status == Message.STATUS_SEND_DISPLAYED;
            boolean rejected = status == Message.STATUS_SEND_FAILED;
            if (!delivered && !rejected && !send.failed && send.story && storyAnswerLost(send)) {
                delivered = true;
            }
            if (!delivered && !rejected && !send.failed) {
                continue;
            }
            iterator.remove();
            sendTimings.finished(send.message.getUuid(), delivered);
            if (delivered && isRoom(send.message)) {
                prepareKeys((Conversation) send.message.getConversation(), true);
            }
            ids.forgetSend(send.randomId);
            Message caption = captionsAfter.remove(send.randomId);
            if (caption != null && BuildVars.LOGS_ENABLED) {
                FileLog.d("cogram: caption " + caption.getUuid() + " for file " + send.message.getUuid()
                        + " status=" + status + " delivered=" + delivered + " failed=" + send.failed);
            }
            if (delivered) {
                TLObject response = send.response.get();
                finished.add(() -> send.reply.complete(response, null));
                if (caption != null) {
                    // The file is out; its caption follows, encrypted as the chat's text is, the way a text is
                    // sent, once the lock is free.
                    Conversation conversation = (Conversation) send.message.getConversation();
                    finished.add(() -> sendCaption(conversation, caption));
                }
                continue;
            }
            if (caption != null) {
                // Its file did not go out, so neither does the caption, which Telegram shows with the failed file.
                forgetCaption(caption);
            }
            if (rejected) {
                dropFailedMessage(send.message);
            }
            TLRPC.TL_error error = new TLRPC.TL_error();
            error.code = 400;
            error.text = rejected ? ERROR_SEND_FAILED : send.error;
            finished.add(() -> send.reply.complete(null, error));
        }
    }

    /**
     * Sends a file's caption as its own text message. A caption that fails to go out is no longer hidden, so
     * Telegram shows it as a failed text the user can send again, instead of losing it without a sign.
     */
    private void sendCaption(Conversation conversation, Message caption) {
        whenEncryptionDecided(conversation, caption, reason -> {
            // Never sent bare: it is kept as a failed message of its own, which the sync shows as a text.
            FileLog.e("cogram: caption " + caption.getUuid() + " not sent: no OMEMO session");
            forgetCaption(caption);
            caption.setStatus(Message.STATUS_SEND_FAILED);
            conversation.add(caption);
            service.databaseBackend.createMessage(caption);
            scheduleSync();
        }, () -> {
            service.sendMessage(caption);
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("cogram: caption " + caption.getUuid() + " handed to the engine, encryption="
                        + caption.getEncryption() + " status=" + caption.getStatus()
                        + " in conversation=" + (conversation.findMessageWithUuid(caption.getUuid()) != null));
            }
            scheduleSync();
        });
    }

    private void forgetCaption(Message caption) {
        captionUuids.remove(caption.getUuid());
        ids.removeCaption(caption.getUuid());
    }

    /** Telegram keeps the failed message and offers to resend it, which makes a new one here. */
    private void dropFailedMessage(Message message) {
        Account account = account();
        if (account != null) {
            int id = ids.findMessage(message.getUuid());
            account.getXmppConnection().getManager(ModerationManager.class).deleteLocally(message);
            pendingDeletes.remove(id);
        }
    }

    /** Finds a message Telegram is resending, usually because the app closed while it was going out. */
    private PendingSend resumeSend(long userId, long randomId) {
        PendingSend running = pendingSends.get(randomId);
        if (running != null) {
            return running;
        }
        Message message = findMessage(ids.sendUuid(randomId));
        if (message == null || message.getStatus() == Message.STATUS_SEND_FAILED) {
            return null;
        }
        int id = ids.findMessage(message.getUuid());
        int date = (int) (message.getTimeSent() / 1000);
        TLRPC.MessageMedia media = storedMedia(id);
        boolean room = isRoom(message);
        PendingSend send = track(message, randomId, () -> room ? roomSent(message, userId, randomId)
                : media != null ? mediaSent(userId, id, date, media, randomId, captionOf(message), albumGroup(message)) : textSent(id, date, shownText(message)));
        scheduleSync();
        return send;
    }

    /**
     * Encrypts with OMEMO. Conversations first builds the sessions from its chat screen, so the first
     * message needs that done here, and the wait is off the gateway's threads. A message is never sent
     * bare because keys failed, nor just because the contact publishes none, since the server that
     * answers for their keys could hide them: plain text goes only to a contact the user agreed to write
     * to unencrypted, and that agreement ends once the contact's keys are seen again. The same is asked
     * once for a room that cannot be encrypted, since only the server says that it is public.
     */
    private void whenEncryptionDecided(Conversation conversation, Message message,
                                       java.util.function.Consumer<String> failed, Runnable send) {
        whenEncryptionDecided(conversation, message, true, failed, send);
    }

    /** With {@code asks} false, for what goes out by itself, a contact's new device is not asked about first. */
    private void whenEncryptionDecided(Conversation conversation, Message message, boolean asks,
                                       java.util.function.Consumer<String> failed, Runnable send) {
        String uuid = message.getUuid();
        if (isRoom(conversation) && message.getType() == Message.TYPE_TEXT) {
            sendTimings.queued(uuid, conversation.getMucOptions().getMembers().size());
        }
        outbox.execute(conversation.getUuid(), () -> {
            sendTimings.turn(uuid);
            if (needsRoomConsent(conversation) && !settledWithoutConsent(conversation)) {
                // A room that is not joined now may have turned private since, so it is not called public.
                failed.accept(conversation.getMucOptions().online() ? CogramGateway.ERROR_NO_ENCRYPTION : ERROR_SEND_FAILED);
                return;
            }
            int encryption = conversation.getNextEncryption();
            if (encryption == Message.ENCRYPTION_AXOLOTL) {
                AxolotlService axolotl = conversation.getAccount().getAxolotlService();
                AxolotlService.SessionReadiness readiness = axolotl.prepareSessions(conversation, SESSION_TIMEOUT_MS);
                String consent = unencryptedKey(conversation.getAccount(), conversation.getAddress());
                if (readiness == AxolotlService.SessionReadiness.FAILED) {
                    // The engine sends to no new device of a contact with a verified one before it is verified too, nor
                    // to a replaced key before the user decides on it.
                    boolean unverified = !isRoom(conversation) && conversation.getAccount().isOnlineAndConnected()
                            && (axolotl.hasVerifiedKeys(conversation.getAddress().asBareJid().toString()) || hasUndecidedKey(conversation));
                    failed.accept(unverified ? CogramGateway.ERROR_DEVICE_UNVERIFIED : ERROR_SEND_FAILED);
                    return;
                }
                if (readiness == AxolotlService.SessionReadiness.NO_OMEMO) {
                    if (!preferences.getBoolean(consent, false)) {
                        boolean hadKeys = axolotl.getNumTrustedKeys(conversation.getAddress()) > 0;
                        failed.accept(hadKeys ? CogramGateway.ERROR_ENCRYPTION_GONE : CogramGateway.ERROR_NO_ENCRYPTION);
                        return;
                    }
                    encryption = Message.ENCRYPTION_NONE;
                } else if (preferences.contains(consent)) {
                    preferences.edit().remove(consent).apply();
                }
                if (asks && encryption == Message.ENCRYPTION_AXOLOTL && awaitsDeviceAnswer(conversation)) {
                    failed.accept(CogramGateway.ERROR_DEVICE_NEW);
                    return;
                }
            } else if (!mayGoUnencrypted(conversation)) {
                failed.accept(CogramGateway.ERROR_NO_ENCRYPTION);
                return;
            }
            message.setEncryption(encryption);
            sendTimings.ready(uuid);
            send.run();
        });
    }

    private static boolean hasUndecidedKey(Conversation conversation) {
        for (XmppAxolotlSession session : conversation.getAccount().getAxolotlService().findSessionsForContact(conversation.getContact())) {
            FingerprintStatus status = session.getTrust();
            if (status.isActive() && status.getTrust() == FingerprintStatus.Trust.UNDECIDED) {
                return true;
            }
        }
        return false;
    }

    /** Whether a contact has a new device the user has not agreed to send to; with verified ones the engine holds it back itself. */
    private boolean awaitsDeviceAnswer(Conversation conversation) {
        return !isRoom(conversation)
                && preferences.contains(newDeviceKey(conversation.getAccount(), conversation.getAddress()))
                && !conversation.getAccount().getAxolotlService().hasVerifiedKeys(conversation.getAddress().asBareJid().toString());
    }

    /** Whether the user agreed to write here unencrypted, and nothing here is encrypted since. */
    private boolean mayGoUnencrypted(Conversation conversation) {
        return !(isRoom(conversation) && conversation.getNextEncryption() == Message.ENCRYPTION_AXOLOTL)
                && preferences.getBoolean(unencryptedKey(conversation.getAccount(), conversation.getAddress()), false);
    }

    /** Whether messages to this room would go unencrypted without the user having agreed to it. */
    private boolean needsRoomConsent(Conversation conversation) {
        return isRoom(conversation) && conversation.getNextEncryption() != Message.ENCRYPTION_AXOLOTL
                && !preferences.getBoolean(unencryptedKey(conversation.getAccount(), conversation.getAddress()), false);
    }

    /** A room just created or joined says what it is a moment later, which is waited for before asking. */
    private boolean settledWithoutConsent(Conversation room) {
        long deadline = System.currentTimeMillis() + ROOM_SETTLE_MS;
        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(DOWNLOAD_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (!needsRoomConsent(room)) {
                return true;
            }
        }
        return false;
    }

    /** Kept from when a contact has a device they did not have before until the user agrees to send to it. */
    private static String newDeviceKey(Account account, Jid contact) {
        return PREFERENCE_NEW_DEVICE + account.getJid().asBareJid() + "/" + contact.asBareJid();
    }

    @Override
    public void acceptNewDevices(long userId) {
        Account account = currentAccount();
        Jid contact = addressOf(userId);
        if (account != null && contact != null) {
            preferences.edit().remove(newDeviceKey(account, contact)).apply();
        }
    }

    private static String unencryptedKey(Account account, Jid contact) {
        return PREFERENCE_UNENCRYPTED + account.getJid().asBareJid() + "/" + contact.asBareJid();
    }

    @Override
    public void allowUnencrypted(long dialogId) {
        Account account;
        synchronized (this) {
            account = account();
        }
        Jid contact = addressOf(Math.abs(dialogId));
        if (account != null && contact != null) {
            preferences.edit().putBoolean(unencryptedKey(account, contact), true).apply();
        }
    }

    @Override
    public TLObject devices(TLObject request) {
        return devices.handle(request);
    }

    @Override
    public List<DeviceKey> deviceKeys(long userId) {
        Account account = currentAccount();
        Jid address = userId == selfId || account == null ? null : addressOf(userId);
        if (account == null || userId != selfId && address == null) {
            return Collections.emptyList();
        }
        AxolotlService axolotl = account.getAxolotlService();
        ArrayList<DeviceKey> devices = new ArrayList<>();
        if (address == null) {
            devices.add(new DeviceKey(axolotl.getOwnFingerprint(), true, true, true));
        }
        for (XmppAxolotlSession session : address == null ? axolotl.findOwnSessions()
                : axolotl.findSessionsForContact(account.getRoster().getContact(address.asBareJid()))) {
            FingerprintStatus status = session.getFingerprint() == null ? null : session.getTrust();
            if (status != null && status.isActive()) {
                devices.add(new DeviceKey(session.getFingerprint(), status.isVerified(), status.isTrusted(), false));
            }
        }
        return devices;
    }

    @Override
    public void trustDevice(String fingerprint, int trust) {
        Account account = currentAccount();
        FingerprintStatus status = account == null ? null : account.getAxolotlService().getFingerprintTrust(fingerprint);
        if (status != null) {
            account.getAxolotlService().setFingerprintTrust(fingerprint, trust == DeviceKey.VERIFIED ? status.toVerified()
                    : trust == DeviceKey.REFUSED ? status.toUntrusted() : FingerprintStatus.createActiveTrusted());
        }
    }

    @Override
    public String ownDevicesCode() {
        Account account = currentAccount();
        return account == null ? null : account.getShareableUri().asUri().toString();
    }

    @Override
    public int verifyDevices(long userId, String code) {
        Account account = currentAccount();
        MiniUri uri = MiniUri.getOrNull(code == null ? null : code.trim());
        if (account == null || !(uri instanceof MiniUri.Xmpp)) {
            return DeviceKey.SCAN_NOT_CODE;
        }
        Jid person = ((MiniUri.Xmpp) uri).asJid();
        Set<String> scanned = new HashSet<>();
        for (String fingerprint : ((MiniUri.Xmpp) uri).getOmemoFingerprints()) {
            String key = fingerprint.toLowerCase(Locale.ROOT);
            if (key.matches("[0-9a-f]{64}")) {
                scanned.add(key);
            }
        }
        if (person == null || scanned.isEmpty()) {
            return DeviceKey.SCAN_NOT_CODE;
        }
        Jid address = userId == selfId ? account.getJid() : addressOf(userId);
        if (address == null || !person.asBareJid().equals(address.asBareJid())) {
            return DeviceKey.SCAN_WRONG_PERSON;
        }
        boolean known = false;
        boolean matched = false;
        boolean othersLeft = false;
        for (DeviceKey device : deviceKeys(userId)) {
            known |= !device.thisDevice;
            // The engine writes the kind of key before the fingerprint, which codes leave out.
            String key = device.fingerprint.substring(2);
            if (device.thisDevice) {
                scanned.remove(key);
            } else if (scanned.contains(key)) {
                matched = true;
            } else {
                othersLeft |= device.trusted && !device.verified;
            }
        }
        if (scanned.isEmpty()) {
            return DeviceKey.SCAN_NOT_CODE;
        }
        // Those not met yet are kept as verified too, for when they are.
        if (userId == selfId) {
            service.verifyFingerprints(account, scanned);
        } else {
            service.verifyFingerprints(account.getRoster().getContact(address.asBareJid()), scanned);
        }
        return !known ? DeviceKey.SCAN_SAVED : !matched ? DeviceKey.SCAN_NO_MATCH : othersLeft ? DeviceKey.SCAN_OTHERS_LEFT : DeviceKey.SCAN_VERIFIED;
    }

    private synchronized Account currentAccount() {
        return service == null ? null : account();
    }

    // Timed files, seen once or for some seconds; see TimedMedia.

    @Override
    public synchronized TLObject sendTimedFile(long userId, File file, String mime, List<TLRPC.DocumentAttribute> attributes,
                                               boolean photo, long randomId, String caption, int seconds) {
        PendingSend resumed = resumeSend(userId, randomId);
        if (resumed != null) {
            file.delete();
            return resumed.reply;
        }
        Conversation conversation = conversation(userId);
        if (conversation == null || isRoom(conversation) || !TimedMedia.isValid(seconds) || !takesTimedMedia(conversation.getContact())) {
            file.delete();
            DeferredReply refused = new DeferredReply();
            refused.complete(null, roomError(CogramGateway.ERROR_TIMED_MEDIA_UNAVAILABLE));
            return refused;
        }
        Message message = new Message(conversation, "", Message.ENCRYPTION_NONE);
        message.setCounterpart(conversation.getNextCounterpart());
        message.setType(photo ? Message.TYPE_IMAGE : Message.TYPE_FILE);
        String text = caption == null ? "" : caption.trim();
        Message marker = new Message(conversation, TimedMedia.markerBody(message.getUuid(), seconds, text), Message.ENCRYPTION_NONE);
        int id = ids.messageId(message.getUuid(), message.getTimeSent());
        int date = (int) (message.getTimeSent() / 1000);
        // Read before the engine takes the file, since it deletes the upload once copied.
        TLRPC.MessageMedia media = sentMedia(id, date, file, mime, attributes, photo);
        TimedMedia.apply(media, seconds);
        storeSentMedia(id, media);
        snapshots.put(id, snapshot(message));
        PendingSend send = track(message, randomId, () -> mediaSent(userId, id, date, media, randomId, text, 0));
        whenEncryptionDecided(conversation, marker, reason -> {
            file.delete();
            failSend(send, reason);
        }, () -> {
            if (marker.getEncryption() != Message.ENCRYPTION_AXOLOTL) {
                // Never without OMEMO, even where the user agreed to write unencrypted.
                file.delete();
                failSend(send, CogramGateway.ERROR_TIMED_MEDIA_UNAVAILABLE);
                return;
            }
            // The marker goes first, so the file is never shown as an ordinary one.
            service.sendMessage(marker);
            message.setEncryption(Message.ENCRYPTION_AXOLOTL);
            service.attachFile(message, Uri.fromFile(file), mime, file::delete, () -> failSend(send));
        });
        return send.reply;
    }

    /** Whether every device of the contact takes timed files; a device of another app would keep the file. */
    private boolean takesTimedMedia(Contact contact) {
        return announcedEverywhere(contact, TimedMedia.FEATURE, PREFERENCE_TIMED_PEER);
    }

    /**
     * Whether every device of the contact that is online announces a feature of Phogram's, or, with none online,
     * whether all of them did when last seen, as kept under the preference named by {@code prefix}.
     */
    private boolean announcedEverywhere(Contact contact, String feature, String prefix) {
        String key = prefix + contact.getAddress().asBareJid();
        DiscoManager disco = contact.getAccount().getXmppConnection().getManager(DiscoManager.class);
        boolean online = false;
        for (im.conversations.android.xmpp.model.stanza.Presence presence : contact.getPresences()) {
            im.conversations.android.xmpp.model.disco.info.InfoQuery info = disco.get(presence.getFrom());
            if (info == null || !info.getFeatureStrings().contains(feature)) {
                preferences.edit().remove(key).apply();
                return false;
            }
            online = true;
        }
        if (online) {
            preferences.edit().putBoolean(key, true).apply();
        }
        return preferences.getBoolean(key, false);
    }

    /** Who sent a file and the id they gave it, which its marker names too. */
    private String timedKey(Message message) {
        return PREFERENCE_TIMED + captionSender(message) + "|" + message.getMessageId();
    }

    /** Keeps the markers seen, so a file is known as timed whenever it is shown, and after a restart. */
    private void rememberTimedMarkers(List<Message> messages) {
        for (Message message : messages) {
            TimedMedia.Marker marker = message.getType() == Message.TYPE_TEXT ? TimedMedia.parse(message.getBody()) : null;
            if (marker == null) {
                continue;
            }
            String key = PREFERENCE_TIMED + captionSender(message) + "|" + marker.file;
            boolean authentic = isAuthentic(message);
            String known = preferences.getString(key, null);
            if (known == null || authentic && known.contains("\"" + TIMED_UNTRUSTED + "\":true")) {
                try {
                    org.json.JSONObject json = new org.json.JSONObject();
                    json.put("seconds", marker.seconds);
                    json.put("marker", message.getUuid());
                    json.put("caption", marker.caption);
                    if (!authentic) {
                        json.put(TIMED_UNTRUSTED, true);
                    }
                    preferences.edit().putString(key, json.toString()).apply();
                } catch (org.json.JSONException e) {
                    FileLog.e(e);
                }
            }
        }
    }

    /** The marker of a timed file, from its own sender, or null for an ordinary file. */
    private TimedMedia.Marker timedMarker(Message file) {
        String stored = file.getMessageId() == null ? null : preferences.getString(timedKey(file), null);
        if (stored == null) {
            return null;
        }
        try {
            org.json.JSONObject json = new org.json.JSONObject(stored);
            if (json.optBoolean(TIMED_UNTRUSTED) && file.getEncryption() == Message.ENCRYPTION_AXOLOTL) {
                return null;
            }
            return new TimedMedia.Marker(json.getString("marker"), json.getInt("seconds"), json.optString("caption"));
        } catch (org.json.JSONException e) {
            FileLog.e(e);
            return null;
        }
    }

    /**
     * Telegram opened these messages' content. A timed file we received is then deleted with its
     * marker, and the key in them, once it has been seen, as Telegram removes it from the chat.
     */
    @Override
    public synchronized TLRPC.TL_messages_affectedMessages readContents(List<Integer> messageIds) {
        for (int id : messageIds) {
            Message message = engineMessage(id);
            TimedMedia.Marker timed = message == null || message.getStatus() != Message.STATUS_RECEIVED ? null : timedMarker(message);
            String key = message == null ? null : PREFERENCE_TIMED_OPENED + message.getUuid();
            if (timed == null || preferences.contains(key)) {
                continue;
            }
            long delay = TimedMedia.keepAfterOpenedMs(timed.seconds);
            long deadline = System.currentTimeMillis() + delay;
            preferences.edit().putLong(key, deadline).apply();
            nextTimedDeletion = Math.min(nextTimedDeletion, deadline);
            archiveWaits.schedule(this::scheduleSync, delay, TimeUnit.MILLISECONDS);
        }
        pts++;
        savePts();
        TLRPC.TL_messages_affectedMessages affected = new TLRPC.TL_messages_affectedMessages();
        affected.pts = pts;
        affected.pts_count = 1;
        return affected;
    }

    // When the next opened timed file is to go: 0 until the stored ones are read after a start.
    private volatile long nextTimedDeletion;

    /** Deletes the timed files whose time since they were opened is up, here only: the sender keeps theirs. */
    private synchronized void deleteSeenTimedMedia() {
        Account account = service == null ? null : account();
        if (account == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long next = Long.MAX_VALUE;
        ModerationManager moderation = account.getXmppConnection().getManager(ModerationManager.class);
        for (Map.Entry<String, ?> entry : preferences.getAll().entrySet()) {
            if (!entry.getKey().startsWith(PREFERENCE_TIMED_OPENED) || !(entry.getValue() instanceof Long)) {
                continue;
            }
            if ((Long) entry.getValue() > now) {
                next = Math.min(next, (Long) entry.getValue());
                continue;
            }
            Message file = messageWithUuid(entry.getKey().substring(PREFERENCE_TIMED_OPENED.length()));
            if (file != null) {
                TimedMedia.Marker timed = timedMarker(file);
                // Read back from storage, a marker's file field holds the marker message's own uuid.
                Message marker = timed == null ? null : messageWithUuid(timed.file);
                if (marker != null) {
                    moderation.deleteLocally(marker);
                }
                preferences.edit().remove(timedKey(file)).apply();
                moderation.deleteLocally(file);
            }
            preferences.edit().remove(entry.getKey()).apply();
        }
        nextTimedDeletion = next;
    }

    // Checklists: a list and each change to it are text messages, see TodoLists. A change names its
    // list by the id the list's sender gave it, which stays the same through edits and on every side.

    @Override
    public synchronized TLObject sendTodo(long userId, TLRPC.TodoList todo, long randomId) {
        PendingSend resumed = resumeSend(userId, randomId);
        if (resumed != null) {
            return resumed.reply;
        }
        Conversation conversation = conversation(userId);
        if (conversation == null) {
            return null;
        }
        Message message = new Message(conversation, TodoLists.listBody(todo), Message.ENCRYPTION_NONE);
        int id = ids.messageId(message.getUuid(), message.getTimeSent());
        int date = (int) (message.getTimeSent() / 1000);
        boolean room = isRoom(conversation);
        PendingSend send = track(message, randomId, () -> room ? roomSent(message, userId, randomId)
                : mediaSent(userId, id, date, todoMedia(message), randomId, "", 0));
        whenEncryptionDecided(conversation, message, reason -> failSend(send, reason), () -> service.sendMessage(message));
        return send.reply;
    }

    @Override
    public synchronized TLObject toggleTodo(int listId, List<Integer> done, List<Integer> undone) {
        Message list = engineMessage(listId);
        TLRPC.TL_messageMediaToDo todo = list == null ? null : todoMedia(list);
        return todo == null ? null : sendTodoChange(list, TodoLists.doneBody(list.getMessageId(), todo.todo, done, undone));
    }

    @Override
    public synchronized TLObject appendTodo(int listId, List<TLRPC.TodoItem> added) {
        Message list = engineMessage(listId);
        return list == null || list.getMessageId() == null ? null : sendTodoChange(list, TodoLists.addedBody(list.getMessageId(), added));
    }

    /** Sends a change to a list, only one its writer may make; Telegram learns of it with the next sync. */
    private TLObject sendTodoChange(Message list, String body) {
        TodoLists.Change change = TodoLists.parseChange(body);
        TLRPC.TodoList todo = TodoLists.parseList(list.getBody());
        if (change == null || todo == null || !(list.getConversation() instanceof Conversation)
                || !TodoLists.allows(todo, change, list.getStatus() != Message.STATUS_RECEIVED)) {
            return null;
        }
        Conversation conversation = (Conversation) list.getConversation();
        Message message = new Message(conversation, body, Message.ENCRYPTION_NONE);
        DeferredReply reply = new DeferredReply();
        whenEncryptionDecided(conversation, message, reason -> reply.complete(null, roomError(reason)), () -> {
            service.sendMessage(message);
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            updates.date = now();
            reply.complete(updates, null);
            scheduleSync();
        });
        return reply;
    }

    /** The list a text message is, with the changes made to it so far by those allowed to, or null. */
    private TLRPC.TL_messageMediaToDo todoMedia(Message list) {
        TLRPC.TodoList todo = TodoLists.parseList(list.getBody());
        if (todo == null || list.getMessageId() == null || !(list.getConversation() instanceof Conversation)) {
            return null;
        }
        TodoLists.State state = new TodoLists.State(todo);
        String author = captionSender(list);
        for (Message message : allMessages((Conversation) list.getConversation())) {
            TodoLists.Change change = message.getType() == Message.TYPE_TEXT ? TodoLists.parseChange(message.getBody()) : null;
            if (change != null && change.list.equals(list.getMessageId()) && mayChange(message, list)) {
                state.apply(change, captionSender(message).equals(author), todoPeer(message), (int) (message.getTimeSent() / 1000));
            }
        }
        return state.media();
    }

    /** A change to a list, as the service message Telegram shows for it, or null when it is not one. */
    private TLRPC.Message todoChange(Message message, TLRPC.Message shown) {
        TodoLists.Change change = TodoLists.parseChange(message.getBody());
        if (change == null || !(message.getConversation() instanceof Conversation)) {
            return null;
        }
        Message list = null;
        for (Message candidate : allMessages((Conversation) message.getConversation())) {
            if (change.list.equals(candidate.getMessageId()) && candidate.getType() == Message.TYPE_TEXT) {
                list = candidate;
                break;
            }
        }
        TLRPC.TodoList todo = list == null ? null : TodoLists.parseList(list.getBody());
        if (todo == null || !mayChange(message, list)
                || !TodoLists.allows(todo, change, captionSender(message).equals(captionSender(list)))) {
            // Shown as the text it is, rather than as a change that was not made.
            return null;
        }
        TLRPC.TL_messageService entry = new TLRPC.TL_messageService();
        entry.id = shown.id;
        entry.out = shown.out;
        entry.date = shown.date;
        entry.peer_id = shown.peer_id;
        entry.from_id = shown.from_id;
        entry.dialog_id = shown.dialog_id;
        if (!change.added.isEmpty()) {
            TLRPC.TL_messageActionTodoAppendTasks action = new TLRPC.TL_messageActionTodoAppendTasks();
            action.list.addAll(change.added);
            entry.action = action;
        } else {
            TLRPC.TL_messageActionTodoCompletions action = new TLRPC.TL_messageActionTodoCompletions();
            action.completed.addAll(change.done);
            action.incompleted.addAll(change.undone);
            entry.action = action;
        }
        TLRPC.TL_messageReplyHeader header = new TLRPC.TL_messageReplyHeader();
        header.reply_to_msg_id = ids.messageId(list.getUuid(), list.getTimeSent());
        header.flags |= TLObject.FLAG_4;
        entry.reply_to = header;
        entry.flags = TLObject.FLAG_8 | TLObject.FLAG_3;
        return entry;
    }

    private static List<Message> allMessages(Conversation conversation) {
        ArrayList<Message> messages = new ArrayList<>();
        conversation.populateWithMessages(messages);
        return messages;
    }

    private TLRPC.Peer todoPeer(Message message) {
        return peerUser(message.getStatus() != Message.STATUS_RECEIVED ? selfId : isRoom(message) ? senderId(message) : peerOf(message));
    }

    // Polls: a poll and each vote, closing and count are text messages, see Polls. Votes count by who
    // sent them, which only a one-to-one chat or a room that shows its members' addresses can tell, so
    // in a room that hides them a poll stays a text. A poll keeping its voters anonymous in a room has
    // its votes sent to its author alone, whose Phogram publishes the counts to the room.

    /** A poll message, with its id, its author, and the key its votes are kept under. */
    private static final class PollRef {
        final Message message;
        final Conversation conversation;
        final Polls.Definition poll;
        final String id;
        final String key;
        final long author;
        final boolean tallied;

        PollRef(Message message, Conversation conversation, Polls.Definition poll, String id, long author) {
            this.message = message;
            this.conversation = conversation;
            this.poll = poll;
            this.id = id;
            this.key = pollKey(conversation, id);
            this.author = author;
            this.tallied = isRoom(conversation) && !poll.publicVoters;
        }
    }

    private static String pollKey(Conversation conversation, String id) {
        return conversation.getAddress().asBareJid() + "/" + id;
    }

    /** The poll a message is, or null. One a sender corrected afterwards is not, so its answers cannot change under the votes. */
    private PollRef pollOf(Message message) {
        if (message.getType() != Message.TYPE_TEXT || message.edited() || !(message.getConversation() instanceof Conversation)) {
            return null;
        }
        Polls.Definition poll = Polls.parse(message.getBody());
        String id = message.getMessageId();
        if (poll == null || id == null) {
            return null;
        }
        Conversation conversation = (Conversation) message.getConversation();
        long author = voterId(message);
        String authorAddress = voterAddress(message);
        boolean room = isRoom(conversation);
        if (author == 0 || authorAddress == null || room && !conversation.getMucOptions().isPrivateAndNonAnonymous()) {
            return null;
        }
        if (room) {
            String key = PREFERENCE_POLL_ROOM + authorAddress + "/" + id;
            String address = conversation.getAddress().asBareJid().toString();
            if (!address.equals(preferences.getString(key, null))) {
                preferences.edit().putString(key, address).apply();
            }
        }
        return new PollRef(message, conversation, poll, id, author);
    }

    /** Who sent a message, as votes count them: ourselves, the contact, or a room member by their address; 0 when unknown. */
    private long voterId(Message message) {
        if (message.getStatus() != Message.STATUS_RECEIVED) {
            return selfId;
        }
        if (!isRoom(message)) {
            return peerOf(message);
        }
        return message.getTrueCounterpart() == null ? 0 : senderId(message);
    }

    private String voterAddress(Message message) {
        if (message.getStatus() != Message.STATUS_RECEIVED) {
            Account account = account();
            return account == null ? null : account.getJid().asBareJid().toString();
        }
        Jid sender = isRoom(message) ? message.getTrueCounterpart() : message.getConversation().getAddress();
        return sender == null ? null : sender.asBareJid().toString();
    }

    private Polls.Record pollRecord(String key) {
        Polls.Record record = pollRecords.get(key);
        if (record == null) {
            record = Polls.Record.decode(preferences.getString(PREFERENCE_POLL + key, null));
            pollRecords.put(key, record);
        }
        return record;
    }

    private void savePollRecord(String key, Polls.Record record) {
        preferences.edit().putString(PREFERENCE_POLL + key, record.encode()).apply();
    }

    /**
     * Keeps a vote, closing or count with its poll's others, since the engine holds only a chat's latest
     * messages in memory. A vote on a room's anonymous poll comes in a chat with its author, and counts
     * only from a member of that room.
     */
    private void notePollChange(Message message) {
        Polls.Change change = message.getType() == Message.TYPE_TEXT ? Polls.parseChange(message.getBody()) : null;
        Account account = account();
        if (change == null || account == null || !(message.getConversation() instanceof Conversation)) {
            return;
        }
        Conversation conversation = (Conversation) message.getConversation();
        long sender = voterId(message);
        if (sender == 0) {
            return;
        }
        String key = pollKey(conversation, change.poll);
        Conversation pollChat = conversation;
        if (!isRoom(conversation) && change.kind == Polls.Change.VOTE) {
            boolean ours = message.getStatus() != Message.STATUS_RECEIVED;
            Jid author = ours ? conversation.getAddress() : account.getJid();
            String room = preferences.getString(PREFERENCE_POLL_ROOM + author.asBareJid() + "/" + change.poll, null);
            if (room != null) {
                if (!ours && !isRoomMember(account, room, conversation.getAddress())) {
                    return;
                }
                key = room + "/" + change.poll;
                pollChat = service.find(account, Jid.of(room));
            }
        }
        if (!mayChange(message, pollChat, change.poll)) {
            return;
        }
        Polls.Record record = pollRecord(key);
        long time = message.getTimeSent();
        boolean changed = change.kind == Polls.Change.VOTE ? record.vote(sender, time, change.values)
                : change.kind == Polls.Change.CLOSE ? record.close(sender, time)
                : record.tally(sender, time, change.values, change.voters);
        if (changed) {
            savePollRecord(key, record);
        }
    }

    private boolean isRoomMember(Account account, String roomAddress, Jid member) {
        Conversation room = service.find(account, Jid.of(roomAddress));
        if (room == null || !isRoom(room)) {
            return false;
        }
        for (Jid jid : room.getMucOptions().getMembers()) {
            if (jid.asBareJid().equals(member.asBareJid())) {
                return true;
            }
        }
        return false;
    }

    private Polls.Results pollResults(PollRef ref) {
        return pollRecord(ref.key).results(ref.poll, ref.author, selfId, System.currentTimeMillis(), ref.tallied && ref.author != selfId);
    }

    private TLRPC.TL_messageMediaPoll pollMedia(PollRef ref) {
        long id = java.util.UUID.nameUUIDFromBytes(ref.key.getBytes(java.nio.charset.StandardCharsets.UTF_8)).getMostSignificantBits();
        return Polls.media(ref.poll, pollResults(ref), id == 0 ? 1 : id, ref.author == selfId);
    }

    /** The poll as it is now, the way Telegram's server answers a vote or a request for results. */
    private TLRPC.Updates pollUpdate(PollRef ref, int messageId) {
        TLRPC.TL_messageMediaPoll media = pollMedia(ref);
        TL_update.TL_updateMessagePoll update = new TL_update.TL_updateMessagePoll();
        update.poll_id = media.poll.id;
        update.poll = media.poll;
        update.results = media.results;
        update.peer = peerOf(peerId(ref.conversation), isRoom(ref.conversation));
        update.msg_id = messageId;
        update.flags = TLObject.FLAG_0 | TLObject.FLAG_1;
        // Telegram has it now, so the next sync does not send it again as an edit.
        snapshots.put(messageId, snapshot(ref.message));
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(update);
        updates.date = now();
        return updates;
    }

    private PollRef pollWithId(int messageId) {
        Message message = engineMessage(messageId);
        return message == null ? null : pollOf(message);
    }

    private static DeferredReply pollError(String text) {
        DeferredReply reply = new DeferredReply();
        reply.complete(null, roomError(text));
        return reply;
    }

    @Override
    public synchronized TLObject sendPoll(long userId, TLRPC.Poll poll, List<Integer> correct, String solution, String description, long randomId) {
        PendingSend resumed = resumeSend(userId, randomId);
        if (resumed != null) {
            return resumed.reply;
        }
        Conversation conversation = conversation(userId);
        String body = Polls.pollBody(poll, correct, solution, description, now());
        Account account = account();
        boolean room = conversation != null && isRoom(conversation);
        if (conversation == null || body == null || account == null || room && !conversation.getMucOptions().isPrivateAndNonAnonymous()) {
            return null;
        }
        Message message = new Message(conversation, body, Message.ENCRYPTION_NONE);
        if (room) {
            // Before it is out, so that a vote coming back at once finds its poll.
            preferences.edit().putString(PREFERENCE_POLL_ROOM + account.getJid().asBareJid() + "/" + message.getUuid(),
                    conversation.getAddress().asBareJid().toString()).apply();
        }
        int id = ids.messageId(message.getUuid(), message.getTimeSent());
        int date = (int) (message.getTimeSent() / 1000);
        PendingSend send = track(message, randomId, () -> {
            if (room) {
                return roomSent(message, userId, randomId);
            }
            PollRef ref = pollOf(message);
            return ref == null ? textSent(id, date, message.getBody()) : mediaSent(userId, id, date, pollMedia(ref), randomId, ref.poll.description, 0);
        });
        whenEncryptionDecided(conversation, message, reason -> failSend(send, reason), () -> service.sendMessage(message));
        return send.reply;
    }

    /**
     * Votes, or takes the vote back when no answer is given. The vote goes where the poll is, or to its
     * author alone for a room's anonymous poll; our own vote on such a poll of ours stays here and
     * reaches the room with the counts.
     */
    @Override
    public synchronized TLObject votePoll(int messageId, List<byte[]> chosen) {
        PollRef ref = pollWithId(messageId);
        int[] options = ref == null ? null : Polls.options(chosen, ref.poll);
        if (options == null) {
            return null;
        }
        Polls.Results results = pollResults(ref);
        if (results.closed) {
            return pollError("MESSAGE_POLL_CLOSED");
        }
        if (results.chosen != null && ref.poll.keepsFirstVote()) {
            return pollError("REVOTE_NOT_ALLOWED");
        }
        if (ref.tallied && ref.author == selfId) {
            recordOwnVote(ref, System.currentTimeMillis(), options);
            scheduleSync();
            return pollUpdate(ref, messageId);
        }
        Conversation target = ref.tallied ? conversation(ref.author) : ref.conversation;
        if (target == null) {
            return null;
        }
        Message vote = new Message(target, Polls.voteBody(ref.id, ref.poll, options), Message.ENCRYPTION_NONE);
        DeferredReply reply = new DeferredReply();
        // A vote for the author of a room's anonymous poll is not asked about: the room is no chat with them.
        whenEncryptionDecided(target, vote, !ref.tallied, reason -> reply.complete(null, roomError(reason)), () -> {
            service.sendMessage(vote);
            TLRPC.Updates updates;
            synchronized (XmppBackend.this) {
                recordOwnVote(ref, vote.getTimeSent(), options);
                updates = pollUpdate(ref, messageId);
            }
            reply.complete(updates, null);
            scheduleSync();
        });
        return reply;
    }

    private void recordOwnVote(PollRef ref, long time, int[] options) {
        Polls.Record record = pollRecord(ref.key);
        if (record.vote(selfId, time, options)) {
            savePollRecord(ref.key, record);
        }
    }

    /** Closes a poll of ours for everyone, as Telegram's "Stop poll" does. */
    @Override
    public synchronized TLObject closePoll(int messageId) {
        PollRef ref = pollWithId(messageId);
        if (ref == null || ref.author != selfId) {
            return null;
        }
        if (pollResults(ref).closed) {
            return pollUpdate(ref, messageId);
        }
        Message close = new Message(ref.conversation, Polls.closeBody(ref.id, ref.poll), Message.ENCRYPTION_NONE);
        DeferredReply reply = new DeferredReply();
        whenEncryptionDecided(ref.conversation, close, reason -> reply.complete(null, roomError(reason)), () -> {
            service.sendMessage(close);
            TLRPC.Updates updates;
            synchronized (XmppBackend.this) {
                Polls.Record record = pollRecord(ref.key);
                if (record.close(selfId, close.getTimeSent())) {
                    savePollRecord(ref.key, record);
                }
                updates = pollUpdate(ref, messageId);
            }
            reply.complete(updates, null);
            scheduleSync();
        });
        return reply;
    }

    @Override
    public synchronized TLObject pollResults(int messageId) {
        PollRef ref = pollWithId(messageId);
        if (ref == null) {
            TLRPC.TL_updates none = new TLRPC.TL_updates();
            none.date = now();
            return none;
        }
        return pollUpdate(ref, messageId);
    }

    /** Who voted in a poll that shows its voters, once Telegram would show them: to its author, after our vote, or once it closed. */
    @Override
    public synchronized TLObject pollVotes(int messageId, byte[] option, String offset, int limit) {
        PollRef ref = pollWithId(messageId);
        Polls.Results results = ref == null ? null : pollResults(ref);
        boolean shown = results != null && ref.poll.publicVoters && !ref.tallied
                && (results.closed || ref.author == selfId || results.chosen != null && !ref.poll.hideResults);
        if (!shown) {
            return new TLRPC.TL_messages_votesList();
        }
        TLRPC.TL_messages_votesList list = Polls.votes(ref.poll, results, option, offset, limit);
        Set<Long> added = new HashSet<>();
        for (TLRPC.MessagePeerVote vote : list.votes) {
            TLRPC.User user = added.add(vote.peer.user_id) ? user(vote.peer.user_id) : null;
            if (user != null) {
                list.users.add(user);
            }
        }
        return list;
    }

    /**
     * Publishes the counts of an anonymous room poll of ours when they changed, since only we learn its
     * votes. A poll hiding its results until closed publishes them only then.
     */
    private void publishTally(Message message) {
        PollRef ref = pollOf(message);
        if (ref == null || !ref.tallied || ref.author != selfId || talliesSending.contains(ref.key)
                || needsRoomConsent(ref.conversation)) {
            return;
        }
        Polls.Results results = pollResults(ref);
        int[] counts = java.util.Arrays.copyOf(results.counts, results.counts.length + 1);
        counts[results.counts.length] = results.total;
        int[] published = pollRecord(ref.key).publishedTally(selfId);
        if (ref.poll.hideResults && !results.closed || java.util.Arrays.equals(published, counts)
                || published == null && results.total == 0 && !results.closed) {
            return;
        }
        talliesSending.add(ref.key);
        Message tally = new Message(ref.conversation, Polls.tallyBody(ref.id, ref.poll, results.counts, results.total), Message.ENCRYPTION_NONE);
        whenEncryptionDecided(ref.conversation, tally, reason -> talliesSending.remove(ref.key), () -> {
            service.sendMessage(tally);
            synchronized (XmppBackend.this) {
                Polls.Record record = pollRecord(ref.key);
                if (record.tally(selfId, tally.getTimeSent(), results.counts, results.total)) {
                    savePollRecord(ref.key, record);
                }
            }
            talliesSending.remove(ref.key);
        });
    }

    private TLRPC.TL_updateShortSentMessage textSent(int id, int date, String text) {
        pts++;
        savePts();
        TLRPC.TL_updateShortSentMessage sent = new TLRPC.TL_updateShortSentMessage();
        sent.flags = TLObject.FLAG_1;
        sent.out = true;
        sent.id = id;
        sent.pts = pts;
        sent.pts_count = 1;
        sent.date = date;
        // Telegram takes the sent message's links from this answer, as it would from its server.
        if (addLinkEntities(text, sent.entities)) {
            sent.flags |= TLObject.FLAG_7;
        }
        return sent;
    }

    private TLRPC.Updates mediaSent(long userId, int id, int date, TLRPC.MessageMedia media, long randomId, String caption, long album) {
        TLRPC.TL_message tl = new TLRPC.TL_message();
        tl.id = id;
        tl.out = true;
        tl.date = date;
        tl.message = caption == null ? "" : caption;
        if (addLinkEntities(tl.message, tl.entities)) {
            tl.flags |= TLObject.FLAG_7;
        }
        tl.peer_id = peerUser(userId);
        tl.from_id = peerUser(selfId);
        tl.dialog_id = userId;
        tl.flags = TLObject.FLAG_8 | TLObject.FLAG_9;
        tl.media = media;
        if (album != 0) {
            tl.grouped_id = album;
            tl.flags |= TLObject.FLAG_17;
        }
        pts++;
        savePts();
        ids.setMessagePts(id, pts);

        TL_update.TL_updateMessageID messageId = new TL_update.TL_updateMessageID();
        messageId.id = id;
        messageId.random_id = randomId;
        TL_update.TL_updateNewMessage newMessage = new TL_update.TL_updateNewMessage();
        newMessage.message = tl;
        newMessage.pts = pts;
        newMessage.pts_count = 1;
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(messageId);
        updates.updates.add(newMessage);
        updates.date = now();
        return updates;
    }

    private void storeSentMedia(int id, TLRPC.MessageMedia media) {
        SerializedData out = new SerializedData(media.getObjectSize());
        media.serializeToStream(out);
        ids.putSentMedia(id, out.toByteArray());
    }

    private TLRPC.MessageMedia storedMedia(int id) {
        byte[] stored = ids.sentMedia(id);
        if (stored == null) {
            return null;
        }
        SerializedData data = new SerializedData(stored);
        return TLRPC.MessageMedia.TLdeserialize(data, data.readInt32(false), false);
    }

    /** A room member's read, kept until Telegram has a number for the message it names. */
    private static final class RoomRead {
        final long room;
        final long reader;
        final String uuid;
        final int date;

        RoomRead(long room, long reader, String uuid, int date) {
            this.room = room;
            this.reader = reader;
            this.uuid = uuid;
            this.date = date;
        }
    }

    private final java.util.Queue<RoomRead> pendingRoomReads = new java.util.concurrent.ConcurrentLinkedQueue<>();

    // A method reference, since a lambda here could not read selfId, which the constructor sets.
    private final DisplayedManager.RoomReadListener roomReadListener = this::onRoomRead;

    private void onRoomRead(Conversation room, Message message, Jid reader, long timeMillis) {
        long readerId = ids.peerId(reader.asBareJid().toString());
        if (readerId == selfId) {
            return;
        }
        pendingRoomReads.add(new RoomRead(peerId(room), readerId, message.getUuid(), (int) (timeMillis / 1000)));
        scheduleSync();
    }

    /**
     * Stores the reads whose messages Telegram knows. Numbering a message here would hide it from the sync
     * that announces new messages, so a read of one not announced yet waits for a later sync.
     */
    private void storePendingRoomReads() {
        ArrayList<RoomRead> waiting = new ArrayList<>();
        for (RoomRead read = pendingRoomReads.poll(); read != null; read = pendingRoomReads.poll()) {
            int id = ids.findMessage(read.uuid);
            if (id == 0) {
                waiting.add(read);
            } else {
                ids.addRoomRead(read.room, read.reader, id, read.date);
            }
        }
        pendingRoomReads.addAll(waiting);
    }

    /**
     * Whether a room hides its members' addresses, so nobody can tell who read a message. Telegram asks
     * while building a message's menu, so this neither waits for the sync's lock nor creates a chat.
     */
    @Override
    public boolean roomReadersUnknown(long channelId) {
        XmppConnectionService engine = service;
        String jid = ids.peerJid(channelId);
        if (engine == null || jid == null) {
            return false;
        }
        Account account = account();
        Conversation room = account == null ? null : engine.find(account, Jid.of(jid));
        return room != null && isRoom(room) && !room.getMucOptions().isPrivateAndNonAnonymous();
    }

    /** Who read a message of ours in a room and when, newest first, among the room's members today. */
    @Override
    public synchronized List<TLRPC.TL_readParticipantDate> roomReaders(long channelId, int messageId) {
        ArrayList<TLRPC.TL_readParticipantDate> result = new ArrayList<>();
        Conversation room = room(channelId);
        if (room == null) {
            return result;
        }
        storePendingRoomReads();
        Map<Long, Integer> readers = ids.roomReaders(channelId, messageId);
        for (MucOptions.User member : roomMembers(room)) {
            Jid real = member.getRealJid();
            if (real == null) {
                continue;
            }
            long id = ids.peerId(real.asBareJid().toString());
            Integer date = readers.get(id);
            if (id != selfId && date != null) {
                TLRPC.TL_readParticipantDate read = new TLRPC.TL_readParticipantDate();
                read.user_id = id;
                read.date = date;
                result.add(read);
            }
        }
        Collections.sort(result, (a, b) -> Integer.compare(b.date, a.date));
        return result;
    }

    private void collectUpdates(ArrayList<TLRPC.Updates> updates) {
        {
            for (RoomMemberChange change = memberChanges.poll(); change != null; change = memberChanges.poll()) {
                updates.add(channelMessageUpdate(memberChangeMessage(change)));
            }
            collectNewDevices(updates);
            for (Conversation conversation : chats()) {
                long peerId = peerId(conversation);
                if (awaitingArchive.contains(peerId)) {
                    // Its archive is arriving for a history answer still to come; see whenHistoryReady.
                    continue;
                }
                int readMax = 0;
                if (isRoom(conversation) && ids.findMessage(ROOM_CREATED_PREFIX + conversation.getAddress().asBareJid()) == 0) {
                    updates.add(channelMessageUpdate(roomCreatedMessage(conversation)));
                }
                for (Message message : loadedMessages(conversation)) {
                    int known = ids.findMessage(message.getUuid());
                    if (known == 0 && !(isMedia(message) && isDownloading(message))) {
                        updates.add(createNewMessageUpdate(message, peerId));
                        snapshots.put(ids.findMessage(message.getUuid()), snapshot(message));
                    } else if (known != 0) {
                        TLRPC.Updates change = changeUpdate(message, known, peerId);
                        if (change != null) {
                            updates.add(change);
                        }
                    }
                    if (message.getStatus() == Message.STATUS_SEND_DISPLAYED) {
                        readMax = Math.max(readMax, ids.messageId(message.getUuid(), message.getTimeSent()));
                    }
                    if (isRoom(conversation)) {
                        publishTally(message);
                    }
                }
                if (isRoom(conversation)) {
                    storePendingRoomReads();
                    readMax = Math.max(readMax, ids.roomReadMax(peerId));
                }
                Integer known = readOutboxMax.get(peerId);
                if (readMax > (known == null ? 0 : known)) {
                    readOutboxMax.put(peerId, readMax);
                    updates.add(createReadOutboxUpdate(peerId, readMax, isRoom(conversation)));
                    if (known != null) {
                        // Seen happening now, unlike reads found at start that happened while the app was closed.
                        ids.addRead(peerId, readMax, now());
                    }
                }
            }
            if (!pendingDeletes.isEmpty()) {
                ArrayList<Integer> deleted = new ArrayList<>(pendingDeletes);
                pendingDeletes.removeAll(deleted);
                updates.addAll(deleteUpdates(deleted));
            }
            for (Contact contact : pendingRequestsWithoutChat()) {
                if (ids.findMessage(CONTACT_REQUEST_PREFIX + contact.getAddress().asBareJid()) == 0) {
                    updates.add(newMessageUpdate(contactRequestMessage(contact)));
                }
            }
            ArrayList<TLRPC.User> changed = new ArrayList<>();
            for (TLRPC.User user : users()) {
                String snapshot = snapshotOf(user);
                String sent = sentUsers.put(user.id, snapshot);
                if (sent != null && !sent.equals(snapshot)) {
                    changed.add(user);
                }
            }
            if (!changed.isEmpty()) {
                updates.add(createUsersUpdate(changed));
            }
            stories.cleanUp();
            updates.addAll(stories.takeUpdates());
            TLRPC.Updates feed = feedUpdates();
            if (feed != null) {
                updates.add(feed);
            }
            TLRPC.Updates comments = commentUpdates();
            if (comments != null) {
                updates.add(comments);
            }
        }
    }

    private TLRPC.Updates createNewMessageUpdate(Message message, long peerId) {
        TLRPC.Message tl = toTl(message, peerId);
        if (isRoom(message)) {
            return channelMessageUpdate(tl);
        }
        pts++;
        savePts();
        ids.setMessagePts(tl.id, pts);
        if (tl instanceof TLRPC.TL_messageService || !(tl.media instanceof TLRPC.TL_messageMediaEmpty) || tl.post_author != null) {
            // A short update carries only text, so call entries, files and marked messages travel as whole messages.
            return wholeMessageUpdate(tl);
        }
        TLRPC.TL_updateShortMessage update = new TLRPC.TL_updateShortMessage();
        update.id = tl.id;
        update.user_id = peerId;
        update.message = tl.message;
        update.out = tl.out;
        update.pts = pts;
        update.pts_count = 1;
        update.date = tl.date;
        if (!tl.entities.isEmpty()) {
            update.entities = tl.entities;
            update.flags |= TLObject.FLAG_7;
        }
        if (tl.reply_to != null) {
            // A reply, to a message or a story, which Telegram shows above the text.
            update.reply_to = tl.reply_to;
            update.flags |= TLObject.FLAG_3;
        }
        return update;
    }

    private TLRPC.Updates newMessageUpdate(TLRPC.Message tl) {
        pts++;
        savePts();
        ids.setMessagePts(tl.id, pts);
        return wholeMessageUpdate(tl);
    }

    private TLRPC.Updates wholeMessageUpdate(TLRPC.Message tl) {
        TL_update.TL_updateNewMessage newMessage = new TL_update.TL_updateNewMessage();
        newMessage.message = tl;
        newMessage.pts = pts;
        newMessage.pts_count = 1;
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(newMessage);
        updates.date = now();
        return updates;
    }

    private static TLRPC.Updates createReadOutboxUpdate(long peerId, int maxId, boolean room) {
        if (room) {
            TL_update.TL_updateReadChannelOutbox read = new TL_update.TL_updateReadChannelOutbox();
            read.channel_id = peerId;
            read.max_id = maxId;
            TLRPC.TL_updateShort update = new TLRPC.TL_updateShort();
            update.update = read;
            return update;
        }
        TL_update.TL_updateReadHistoryOutbox read = new TL_update.TL_updateReadHistoryOutbox();
        read.peer = peerUser(peerId);
        read.max_id = maxId;
        TLRPC.TL_updateShort update = new TLRPC.TL_updateShort();
        update.update = read;
        return update;
    }

    /** The parts of a message an edit, a finished download or a reaction can change. */
    private String snapshot(Message message) {
        StringBuilder snapshot = new StringBuilder(contentSnapshot(message));
        if (isMedia(message)) {
            // A caption that comes after its file is an edit of the file's message.
            String caption = captionOf(message);
            if (caption != null) snapshot.append('\u0001').append(caption);
        }
        TLRPC.TL_messageMediaToDo todo = message.getType() == Message.TYPE_TEXT ? todoMedia(message) : null;
        if (todo != null) {
            // A list changes with the messages that change it, and reaches Telegram as an edit.
            snapshot.append('\u0002').append(todo.todo.list.size());
            for (TLRPC.TodoCompletion done : todo.completions) {
                snapshot.append(',').append(done.id).append(':').append(done.completed_by.user_id).append(':').append(done.date);
            }
        }
        PollRef poll = todo == null ? pollOf(message) : null;
        if (poll != null) {
            // So is a poll with its votes, closing and counts, and with its closing time passing.
            Polls.Results results = pollResults(poll);
            snapshot.append('\u0003').append(results.closed).append(java.util.Arrays.toString(results.counts))
                    .append(results.total).append(java.util.Arrays.toString(results.chosen))
                    .append(results.voters.isEmpty() ? 0 : results.voters.get(0).id);
        }
        for (eu.siacs.conversations.entities.Reaction reaction : message.getReactions()) {
            snapshot.append('\u0000').append(reaction.normalizedReaction()).append(reaction.received);
        }
        return snapshot.toString();
    }

    /**
     * The engine rewrites a file message's body while it moves the file. None of that concerns
     * Telegram, which already holds a file we sent and only needs telling when one we received
     * has arrived; another edit would replace Telegram's file with a copy to download again.
     */
    private static String contentSnapshot(Message message) {
        if (!isMedia(message)) {
            return String.valueOf(message.getBody());
        }
        if (message.getStatus() != Message.STATUS_RECEIVED) {
            return "";
        }
        if (message.isFileOrImage() && !isDownloading(message)) {
            // With its sizes: those of a file received while locked are read only after the passcode, and told then.
            Message.FileParams params = message.getFileParams();
            return "fetched " + params.width + "x" + params.height + " " + params.runtime;
        }
        // The engine learns a file's size when it checks it, and Telegram then shows the size on the file.
        return "fetching " + message.getFileParams().getSize();
    }

    /** Returns an edit or reactions update when the message changed since Telegram last got it. */
    private TLRPC.Updates changeUpdate(Message message, int id, long peerId) {
        String snapshot = snapshot(message);
        String previous = snapshots.put(id, snapshot);
        if (previous == null || previous.equals(snapshot)) {
            return null;
        }
        if (!previous.split("\u0000", -1)[0].equals(snapshot.split("\u0000", -1)[0])) {
            return editUpdate(toTl(message, peerId));
        }
        TL_update.TL_updateMessageReactions reactions = new TL_update.TL_updateMessageReactions();
        reactions.peer = peerOf(peerId, isRoom(message));
        reactions.msg_id = id;
        reactions.reactions = reactionsOf(message);
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(reactions);
        updates.date = now();
        return updates;
    }

    private TLRPC.Updates editUpdate(TLRPC.Message tl) {
        if (tl.peer_id.channel_id != 0) {
            TL_update.TL_updateEditChannelMessage edit = new TL_update.TL_updateEditChannelMessage();
            edit.message = tl;
            edit.pts = nextChannelPts(tl.peer_id.channel_id);
            edit.pts_count = 1;
            return roomUpdates(tl.peer_id.channel_id, edit);
        }
        pts++;
        savePts();
        TL_update.TL_updateEditMessage edit = new TL_update.TL_updateEditMessage();
        edit.message = tl;
        edit.pts = pts;
        edit.pts_count = 1;
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(edit);
        updates.date = now();
        return updates;
    }

    private List<TLRPC.Updates> deleteUpdates(List<Integer> deleted) {
        LinkedHashMap<Long, ArrayList<Integer>> byChannel = new LinkedHashMap<>();
        for (int id : deleted) {
            byChannel.computeIfAbsent(ids.channelOf(id), key -> new ArrayList<>()).add(id);
        }
        ArrayList<TLRPC.Updates> result = new ArrayList<>();
        for (Map.Entry<Long, ArrayList<Integer>> entry : byChannel.entrySet()) {
            if (entry.getKey() == 0) {
                result.add(deleteUpdate(entry.getValue()));
                continue;
            }
            TL_update.TL_updateDeleteChannelMessages delete = new TL_update.TL_updateDeleteChannelMessages();
            delete.channel_id = entry.getKey();
            delete.messages.addAll(entry.getValue());
            for (int a = 0; a < entry.getValue().size(); a++) {
                delete.pts = nextChannelPts(entry.getKey());
            }
            delete.pts_count = entry.getValue().size();
            result.add(roomUpdates(entry.getKey(), delete));
        }
        return result;
    }

    private TLRPC.Updates deleteUpdate(List<Integer> deleted) {
        pts += deleted.size();
        savePts();
        TL_update.TL_updateDeleteMessages delete = new TL_update.TL_updateDeleteMessages();
        delete.messages.addAll(deleted);
        delete.pts = pts;
        delete.pts_count = deleted.size();
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(delete);
        updates.date = now();
        return updates;
    }

    /** Reactions counted by emoji, with ours marked chosen so Telegram lets us take them back. */
    private TLRPC.TL_messageReactions reactionsOf(Message message) {
        LinkedHashMap<String, int[]> counts = new LinkedHashMap<>();
        for (eu.siacs.conversations.entities.Reaction reaction : message.getReactions()) {
            int[] count = counts.get(ReactionCatalog.telegramForm(reaction.normalizedReaction()));
            if (count == null) {
                count = new int[2];
                counts.put(ReactionCatalog.telegramForm(reaction.normalizedReaction()), count);
            }
            count[0]++;
            if (!reaction.received) {
                count[1] = 1;
            }
        }
        TLRPC.TL_messageReactions reactions = new TLRPC.TL_messageReactions();
        int order = 0;
        for (Map.Entry<String, int[]> entry : counts.entrySet()) {
            TLRPC.TL_reactionCount count = new TLRPC.TL_reactionCount();
            TLRPC.TL_reactionEmoji emoji = new TLRPC.TL_reactionEmoji();
            emoji.emoticon = entry.getKey();
            count.reaction = emoji;
            count.count = entry.getValue()[0];
            if (entry.getValue()[1] != 0) {
                count.chosen = true;
                count.chosen_order = order++;
                count.flags |= TLObject.FLAG_0;
            }
            reactions.results.add(count);
        }
        // Who reacted, so Telegram shows their pictures on the message and lists them on a long press.
        int date = (int) (message.getTimeSent() / 1000);
        for (eu.siacs.conversations.entities.Reaction reaction : message.getReactions()) {
            long reactor = reactorId(message, reaction);
            if (reactor == 0) {
                continue;
            }
            TLRPC.TL_messagePeerReaction peer = new TLRPC.TL_messagePeerReaction();
            peer.peer_id = peerUser(reactor);
            TLRPC.TL_reactionEmoji emoji = new TLRPC.TL_reactionEmoji();
            emoji.emoticon = ReactionCatalog.telegramForm(reaction.normalizedReaction());
            peer.reaction = emoji;
            peer.date = date;
            reactions.recent_reactions.add(peer);
        }
        if (!reactions.recent_reactions.isEmpty()) {
            reactions.can_see_list = true;
            reactions.flags |= TLObject.FLAG_1 | TLObject.FLAG_2;
        }
        return reactions;
    }

    /** The Telegram user behind a reaction, or 0 when a room hides who gave it. */
    private long reactorId(Message message, eu.siacs.conversations.entities.Reaction reaction) {
        if (!reaction.received) {
            return selfId;
        }
        if (isRoom(message)) {
            if (reaction.trueJid == null) {
                return 0;
            }
            long id = ids.peerId(reaction.trueJid.asBareJid().toString());
            if (user(id) == null && account() != null) {
                // A member who reacted but never wrote: Telegram needs the user to show their picture.
                roomUsers.put(id, memberUser(reaction.trueJid.asBareJid(), null, false));
            }
            return id;
        }
        Jid from = reaction.from != null ? reaction.from : message.getConversation().getAddress();
        return from == null ? 0 : ids.peerId(from.asBareJid().toString());
    }

    @Override
    public synchronized TLObject reactionsList(long peerId, int id, String only) {
        Message message = engineMessage(id);
        TLRPC.TL_messages_messageReactionsList result = new TLRPC.TL_messages_messageReactionsList();
        if (message == null) {
            return result;
        }
        for (TLRPC.MessagePeerReaction peer : reactionsOf(message).recent_reactions) {
            String emoji = ((TLRPC.TL_reactionEmoji) peer.reaction).emoticon;
            if (only == null || only.equals(emoji)) {
                result.reactions.add(peer);
            }
        }
        result.count = result.reactions.size();
        result.users.addAll(users());
        return result;
    }

    /**
     * Conversations replies by quoting the message in "> " lines above the answer. The quote is
     * matched to the message it came from, so Telegram shows a reply header instead of the quote.
     */
    private static final class Quote {
        final String quoted;
        final String text;

        Quote(String quoted, String text) {
            this.quoted = quoted;
            this.text = text;
        }

        static Quote of(String body) {
            if (body == null || !body.startsWith(">")) {
                return null;
            }
            String[] lines = body.split("\n", -1);
            StringBuilder quoted = new StringBuilder();
            int line = 0;
            while (line < lines.length && lines[line].startsWith(">")) {
                String content = lines[line].substring(1);
                if (content.startsWith(" ")) {
                    content = content.substring(1);
                }
                if (quoted.length() > 0) {
                    quoted.append('\n');
                }
                quoted.append(content);
                line++;
            }
            StringBuilder text = new StringBuilder();
            for (; line < lines.length; line++) {
                if (text.length() > 0) {
                    text.append('\n');
                }
                text.append(lines[line]);
            }
            String answer = text.toString().trim();
            String quote = quoted.toString().trim();
            return answer.isEmpty() || quote.isEmpty() ? null : new Quote(quote, answer);
        }
    }

    /** The text Telegram shows for a message, without a quote it replies with. */
    private static String shownText(Message message) {
        Stories.Reply story = message.getEncryption() == Message.ENCRYPTION_AXOLOTL ? Stories.parseReply(message.getBody()) : null;
        if (story != null) {
            return story.text;
        }
        Quote quote = Quote.of(message.getBody());
        return quote == null ? message.getBody() : quote.text;
    }

    /** Finds the newest earlier message in the chat whose text the quote is taken from. */
    private int quotedMessageId(Message message, Quote quote) {
        if (!(message.getConversation() instanceof Conversation)) {
            return 0;
        }
        List<Message> messages = loadedMessages((Conversation) message.getConversation());
        for (int a = messages.size() - 1; a >= 0; a--) {
            Message candidate = messages.get(a);
            if (candidate.getTimeSent() >= message.getTimeSent() || candidate.getType() != Message.TYPE_TEXT) {
                continue;
            }
            String text = shownText(candidate);
            if (text != null && (text.trim().equals(quote.quoted) || text.trim().startsWith(quote.quoted))) {
                return ids.messageId(candidate.getUuid(), candidate.getTimeSent());
            }
        }
        return 0;
    }

    private void savePts() {
        preferences.edit().putInt("pts", pts).apply();
    }

    /** The one account Phogram carries: the first one that is turned on, see disableExtraAccounts. */
    private Account account() {
        if (service == null) {
            return null;
        }
        List<Account> accounts = service.getAccounts();
        for (Account account : accounts) {
            if (account.isEnabled()) {
                return account;
            }
        }
        return accounts.isEmpty() ? null : accounts.get(0);
    }

    /**
     * Phogram carries one account. A phone that signed in to more through Telegram's old "Add account"
     * keeps their chats in the engine, but the extra accounts no longer connect, ring or notify.
     */
    private static void disableExtraAccounts(XmppConnectionService engine, Account kept) {
        for (Account other : new ArrayList<>(engine.getAccounts())) {
            if (other != kept && other.isEnabled()) {
                FileLog.d("cogram: turning off extra engine account " + other.getJid().asBareJid());
                other.setOption(Account.OPTION_DISABLED, true);
                engine.updateAccount(other);
            }
        }
    }

    private static final String KEY_PRIVATE_STORAGE = "private_storage_v1";
    /** How many of a chat's newest messages are pointed at their engine files when moving to private storage. */
    private static final int PRIVATE_STORAGE_SCAN = 5000;

    /**
     * Once, after updating: Telegram's copies of chats' files lived in Android/data and Android/media,
     * where other apps (Android 10 and older) and a computer on USB could read them. They are deleted,
     * as they only repeated the engine's private copies, and Telegram is pointed at the engine's files.
     * The folders Telegram may share with the real Telegram app on old phones are left alone.
     */
    private void moveToPrivateStorage() {
        if (preferences.getBoolean(KEY_PRIVATE_STORAGE, false)) {
            return;
        }
        File external = context.getExternalFilesDir(null);
        if (external != null) {
            deleteTree(new File(external, "Telegram"));
            deleteTree(new File(external, "logs"));
        }
        try {
            for (File media : context.getExternalMediaDirs()) {
                if (media != null) {
                    deleteTree(new File(media, "Telegram"));
                }
            }
        } catch (RuntimeException e) {
            FileLog.e(e);
        }
        File externalCache = context.getExternalCacheDir();
        if (externalCache != null) {
            File[] children = externalCache.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteTree(child);
                }
            }
        }
        // Telegram's table of where each file is still names the deleted copies; it starts over, filled
        // with the engine's files below and with any file Telegram fetches from now on.
        org.telegram.messenger.FileLoader.getInstance(org.telegram.messenger.UserConfig.selectedAccount).getFileDatabase().clear();
        shownEngineFiles.clear();
        int shown = 0;
        for (Conversation conversation : chatsWhenReady()) {
            synchronized (this) {
                long peerId = peerId(conversation);
                for (Message message : service.databaseBackend.getMessages(conversation, PRIVATE_STORAGE_SCAN, -1)) {
                    int id = ids.findMessage(message.getUuid());
                    // Only messages Telegram has; numbering others here would keep them from arriving as new.
                    if (id == 0 || !isMedia(message) || isDownloading(message)) {
                        continue;
                    }
                    try {
                        media(message, id, (int) (message.getTimeSent() / 1000));
                        shown++;
                    } catch (RuntimeException e) {
                        FileLog.e(e);
                    }
                }
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("cogram: private storage, chat " + peerId + " done");
                }
            }
        }
        preferences.edit().putBoolean(KEY_PRIVATE_STORAGE, true).apply();
        FileLog.d("cogram: moved to private storage, " + shown + " files shown from the engine");
    }

    private synchronized List<Conversation> chatsWhenReady() {
        return service == null ? new ArrayList<>() : chats();
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.isDirectory() ? file.listFiles() : null;
        if (children != null) {
            for (File child : children) {
                deleteTree(child);
            }
        }
        if (!file.delete()) {
            FileLog.e("cogram: could not delete " + file);
        }
    }

    private List<Conversation> chats() {
        ArrayList<Conversation> all = new ArrayList<>();
        if (service == null) {
            return all;
        }
        service.populateWithOrderedConversations(all);
        // Only the one account's chats; another account's would mix in as if they were its own.
        Account account = account();
        ArrayList<Conversation> own = new ArrayList<>(all.size());
        for (Conversation conversation : all) {
            if (conversation.getAccount() == account) {
                own.add(conversation);
            }
        }
        return own;
    }

    private static boolean isRoom(Conversation conversation) {
        return conversation.getMode() == Conversation.MODE_MULTI;
    }

    private static boolean isRoom(Message message) {
        return message.getConversation().getMode() == Conversation.MODE_MULTI;
    }

    private static TLRPC.Peer peerChannel(long channelId) {
        TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
        peer.channel_id = channelId;
        return peer;
    }

    private static TLRPC.Peer peerOf(long peerId, boolean room) {
        return room ? peerChannel(peerId) : peerUser(peerId);
    }

    /** Each room counts its own updates, as Telegram expects of a supergroup. */
    private int channelPts(long channelId) {
        return preferences.getInt(PREFERENCE_CHANNEL_PTS + channelId, 1);
    }

    private int nextChannelPts(long channelId) {
        int next = channelPts(channelId) + 1;
        preferences.edit().putInt(PREFERENCE_CHANNEL_PTS + channelId, next).apply();
        return next;
    }

    /**
     * The sender of a room message as a Telegram user. A private room gives their real address; a
     * public one only a nick, so they become a user that exists in that room alone and cannot be
     * written to or linked to the same person elsewhere.
     */
    private long senderId(Message message) {
        Jid real = message.getTrueCounterpart();
        Jid counterpart = message.getCounterpart();
        String nick = counterpart == null ? null : counterpart.getResource();
        if (real != null) {
            TLRPC.User user = memberUser(real.asBareJid(), nick, false);
            roomUsers.put(user.id, user);
            return user.id;
        }
        Jid address = counterpart != null ? counterpart : ((Conversation) message.getConversation()).getAddress();
        return anonymousUser(address, nick).id;
    }

    private TLRPC.User anonymousUser(Jid address, String nick) {
        long id = ids.peerId(address.toString());
        TLRPC.User user = createUser(id, TextUtils.isEmpty(nick) ? address.getLocal() : nick, null, null, new TLRPC.TL_userStatusRecently(), false);
        user.contact = false;
        user.mutual_contact = false;
        roomUsers.put(id, user);
        return user;
    }

    /** A member who may be neither a contact nor anyone we ever wrote to. Nothing is added to the roster. */
    private TLRPC.User memberUser(Jid real, String nick, boolean online) {
        long id = ids.peerId(real.toString());
        if (id == selfId) {
            return selfUser();
        }
        Contact contact = account().getRoster().getContact(real);
        TLRPC.User user = contactUser(contact);
        if (!contact.showInContactList()) {
            if (!TextUtils.isEmpty(nick)) {
                user.first_name = distinctName(nick, real);
            }
            user.status = online ? onlineStatus() : new TLRPC.TL_userStatusRecently();
        }
        return user;
    }

    /** Anyone can pick any nick, so one matching a contact's name shows whose it really is. */
    private String distinctName(String nick, Jid real) {
        for (Contact contact : rosterContacts()) {
            if (nick.equalsIgnoreCase(contact.getDisplayName())) {
                return nick + " (" + real.getLocal() + ")";
            }
        }
        return nick;
    }

    private TLRPC.User memberUser(MucOptions.User member) {
        boolean online = member.getFullJid() != null;
        String nick = member.resource();
        if (member.getRealJid() != null) {
            TLRPC.User user = memberUser(member.getRealJid(), nick, online);
            roomUsers.put(user.id, user);
            return user;
        }
        return anonymousUser(member.getFullJid(), nick);
    }

    private static boolean isSelf(MucOptions.User member) {
        return member instanceof MucOptions.Self || member.realJidMatchesAccount();
    }

    private static boolean isAdmin(Affiliation affiliation) {
        return affiliation == Affiliation.OWNER || affiliation == Affiliation.ADMIN;
    }

    /**
     * XMPP has a single admin role. Telegram's "change info" stands for the description, which is
     * the room's subject and admins may change; the name and photo stay the owner's, as the edit
     * screen shows. Deleting others' messages needs the server to support moderation.
     */
    private static TLRPC.TL_chatAdminRights adminRights(boolean owner, boolean moderation) {
        TLRPC.TL_chatAdminRights rights = new TLRPC.TL_chatAdminRights();
        rights.change_info = true;
        rights.delete_messages = moderation;
        rights.ban_users = true;
        rights.invite_users = true;
        rights.add_admins = owner;
        rights.other = true;
        return rights;
    }

    /** What every member may do, which the room's own settings decide. */
    private static TLRPC.TL_chatBannedRights roomDefaultRights(MucOptions options) {
        TLRPC.TL_chatBannedRights rights = new TLRPC.TL_chatBannedRights();
        // A poll needs to know who voted, which a room hiding its members' addresses never tells.
        rights.send_polls = !options.isPrivateAndNonAnonymous();
        rights.change_info = !options.participantsCanChangeSubject();
        rights.invite_users = !options.allowInvites();
        rights.pin_messages = true;
        rights.manage_topics = true;
        return rights;
    }

    private String roomTitle(Conversation room) {
        String name = room.getMucOptions().getName();
        return TextUtils.isEmpty(name) ? String.valueOf(room.getName()) : name;
    }

    /** A room as the supergroup Telegram's screens work with. */
    private TLRPC.Chat roomChat(Conversation room) {
        MucOptions options = room.getMucOptions();
        Affiliation affiliation = options.getSelf().getAffiliation();
        long id = peerId(room);
        TLRPC.TL_channel chat = new TLRPC.TL_channel();
        chat.id = id;
        chat.access_hash = id;
        chat.title = roomTitle(room);
        int created = ids.findMessage(ROOM_CREATED_PREFIX + room.getAddress().asBareJid());
        chat.date = created == 0 ? now() : (int) (ids.messageTime(created) / 1000);
        chat.megagroup = true;
        chat.creator = affiliation == Affiliation.OWNER;
        // A lost connection also sets an error, but only these mean we are out of the room.
        MucOptions.Error error = options.getError();
        chat.left = error == MucOptions.Error.KICKED || error == MucOptions.Error.BANNED
                || error == MucOptions.Error.MEMBERS_ONLY || error == MucOptions.Error.DESTROYED;
        chat.participants_count = roomMembers(room).size();
        chat.default_banned_rights = roomDefaultRights(options);
        chat.flags = TLObject.FLAG_8 | TLObject.FLAG_13 | TLObject.FLAG_17 | TLObject.FLAG_18;
        if (isAdmin(affiliation)) {
            chat.admin_rights = adminRights(chat.creator, options.moderation());
            chat.flags |= TLObject.FLAG_14;
        }
        String avatar = options.getAvatar();
        if (avatar != null && FileBackend.getAvatarFile(context, avatar).exists()) {
            TLRPC.TL_chatPhoto photo = new TLRPC.TL_chatPhoto();
            photo.photo_id = photoId(avatar);
            photo.dc_id = PHOTO_DC_ID;
            SerializedData data = serialize(photo);
            chat.photo = TLRPC.ChatPhoto.TLdeserialize(data, data.readInt32(false), false);
        } else {
            chat.photo = new TLRPC.TL_chatPhotoEmpty();
        }
        return chat;
    }

    /** Everyone in a room once, including us and members who are offline right now. */
    private List<MucOptions.User> roomMembers(Conversation room) {
        LinkedHashMap<String, MucOptions.User> members = new LinkedHashMap<>();
        MucOptions options = room.getMucOptions();
        members.put("self", options.getSelf());
        for (MucOptions.User user : options.getUsers()) {
            Jid real = user.getRealJid();
            if (user.realJidMatchesAccount()) {
                continue;
            }
            if (real != null) {
                members.put(real.toString(), user);
            } else if (user.getFullJid() != null) {
                members.put(user.getFullJid().toString(), user);
            }
        }
        return new ArrayList<>(members.values());
    }

    /** The message that starts a room's chat, since Telegram shows no dialog without a top message. */
    private TLRPC.Message roomCreatedMessage(Conversation room) {
        long peerId = peerId(room);
        List<Message> messages = loadedMessages(room);
        long time = messages.isEmpty() ? System.currentTimeMillis() : messages.get(0).getTimeSent() - 1;
        int id = ids.messageId(ROOM_CREATED_PREFIX + room.getAddress().asBareJid(), time);
        TLRPC.TL_messageActionChannelCreate action = new TLRPC.TL_messageActionChannelCreate();
        action.title = roomTitle(room);
        return roomServiceMessage(id, (int) (ids.messageTime(id) / 1000), peerId, action);
    }

    private TLRPC.Message roomServiceMessage(int id, int date, long channelId, TLRPC.MessageAction action) {
        TLRPC.TL_messageService tl = new TLRPC.TL_messageService();
        tl.id = id;
        tl.date = date;
        tl.peer_id = peerChannel(channelId);
        tl.from_id = peerUser(selfId);
        tl.dialog_id = -channelId;
        tl.action = action;
        tl.flags = TLObject.FLAG_8;
        return tl;
    }

    private TLRPC.Message memberChangeMessage(RoomMemberChange change) {
        long channelId = peerId(change.room);
        TLRPC.User member = memberUser(change.member, null, false);
        roomUsers.put(member.id, member);
        long time = System.currentTimeMillis();
        int id = ids.messageId("room-member:" + java.util.UUID.randomUUID(), time);
        TLRPC.MessageAction action;
        if (change.joined) {
            action = new TLRPC.TL_messageActionChatAddUser();
            action.users.add(member.id);
        } else {
            action = new TLRPC.TL_messageActionChatDeleteUser();
            action.user_id = member.id;
        }
        TLRPC.Message tl = roomServiceMessage(id, (int) (time / 1000), channelId, action);
        tl.from_id = peerUser(member.id);
        return tl;
    }

    private TLRPC.TL_updates roomUpdates(long channelId, TLRPC.Update update) {
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(update);
        updates.date = now();
        Conversation room = conversation(channelId);
        if (room != null) {
            updates.chats.add(roomChat(room));
        }
        return updates;
    }

    private TLRPC.TL_updates channelMessageUpdate(TLRPC.Message tl) {
        long channelId = tl.peer_id.channel_id;
        int channelPts = nextChannelPts(channelId);
        ids.setMessagePts(tl.id, channelPts, channelId);
        TL_update.TL_updateNewChannelMessage update = new TL_update.TL_updateNewChannelMessage();
        update.message = tl;
        update.pts = channelPts;
        update.pts_count = 1;
        return roomUpdates(channelId, update);
    }

    /** The answer to a send in a room, which unlike a one-to-one send carries the whole message. */
    private TLRPC.Updates roomSent(Message message, long channelId, long randomId) {
        TLRPC.TL_updates updates = channelMessageUpdate(toTl(message, channelId));
        TL_update.TL_updateMessageID messageId = new TL_update.TL_updateMessageID();
        messageId.id = updates.updates.get(0) instanceof TL_update.TL_updateNewChannelMessage
                ? ((TL_update.TL_updateNewChannelMessage) updates.updates.get(0)).message.id : 0;
        messageId.random_id = randomId;
        updates.updates.add(0, messageId);
        return updates;
    }

    private long peerId(Conversation conversation) {
        return ids.peerId(conversation.getAddress().asBareJid().toString());
    }

    @Override
    public synchronized boolean isKnownUser(long peerId) {
        String jid = ids.peerJid(peerId);
        if (jid == null || account() == null) {
            return false;
        }
        Jid address = Jid.of(jid);
        if (address.getResource() != null) {
            return false;
        }
        Conversation existing = service.find(account(), address.asBareJid());
        return existing == null || !isRoom(existing);
    }

    /**
     * Opening a chat the engine did not have yet starts fetching its archive from the server.
     * Telegram's answer waits for that, so the chat opens with its messages, and meanwhile those
     * messages are kept from reaching Telegram as new ones, which would ring and count as unread.
     */
    @Override
    public void whenHistoryReady(long peerId, Runnable ready) {
        Conversation conversation;
        MessageArchiveManager archive;
        synchronized (this) {
            Account account = account();
            conversation = service == null || account == null ? null : conversation(peerId);
            archive = conversation == null || isRoom(conversation) ? null
                    : account.getXmppConnection().getManager(MessageArchiveManager.class);
        }
        if (archive == null || !archive.queryInProgress(conversation)) {
            ready.run();
            return;
        }
        awaitingArchive.add(peerId);
        long deadline = System.currentTimeMillis() + ARCHIVE_WAIT_MS;
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("cogram: history waits for the archive of peer " + peerId);
        }
        archiveWaits.schedule(new Runnable() {
            @Override
            public void run() {
                if (archive.queryInProgress(conversation) && System.currentTimeMillis() < deadline) {
                    archiveWaits.schedule(this, ARCHIVE_POLL_MS, TimeUnit.MILLISECONDS);
                    return;
                }
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("cogram: archive of peer " + peerId + (archive.queryInProgress(conversation) ? " still loading, answering anyway" : " loaded"));
                }
                // History releases the hold once its answer has numbered the messages, so only
                // ones it did not cover reach Telegram as new. This is a fallback if it never runs.
                archiveWaits.schedule(() -> {
                    if (awaitingArchive.remove(peerId)) {
                        scheduleSync();
                    }
                }, ARCHIVE_RELEASE_FALLBACK_MS, TimeUnit.MILLISECONDS);
                ready.run();
            }
        }, ARCHIVE_POLL_MS, TimeUnit.MILLISECONDS);
    }

    private Conversation conversation(long peerId) {
        String jid = ids.peerJid(peerId);
        // An address with a resource is an anonymous room member, who cannot be written to.
        if (jid == null || account() == null || Jid.of(jid).getResource() != null) {
            return null;
        }
        return service.findOrCreateConversation(account(), Jid.of(jid), false, false);
    }

    private List<Message> loadedMessages(Conversation conversation) {
        ArrayList<Message> loaded = new ArrayList<>();
        conversation.populateWithMessages(loaded);
        rememberTimedMarkers(loaded);
        stories.note(loaded);
        Map<String, Message> calls = callEntries(loaded);
        Set<String> captions = attachedCaptions(loaded);
        ArrayList<Message> shown = new ArrayList<>();
        for (Message message : loaded) {
            notePollChange(message);
        }
        for (Message message : loaded) {
            if (captions.contains(message.getUuid())) {
                continue;
            }
            if (isShown(message) && !stories.isStoryPart(message) && (!isLoggedCall(message) || isShownCall(message, calls))) {
                shown.add(message);
            }
        }
        return shown;
    }

    // Captions (XEP-0367): a caption is a text message of its own, attached to its file message. Telegram shows it
    // as the file's text, and the caption's own message is not shown, once the file is there and is the same
    // sender's; a caption whose file never came stays an ordinary message.

    /** The uuids of the caption messages known, kept in memory since every sync asks. */
    private final Set<String> captionUuids = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile boolean captionsLoaded;

    /** Who wrote a message, as captions record it: ourselves, a room member or the contact. */
    private String captionSender(Message message) {
        if (message.getStatus() != Message.STATUS_RECEIVED) {
            return "self";
        }
        if (isRoom(message)) {
            return message.getOccupantId() != null ? "o:" + message.getOccupantId() : "n:" + message.getCounterpart();
        }
        return "u:" + (message.getCounterpart() == null ? "" : message.getCounterpart().asBareJid());
    }

    /**
     * Before the sender of a caption that came unencrypted or from a device not trusted. The caption may come before its
     * file, so it is kept, but only an unencrypted file takes it; with any other it stays a message of its own.
     */
    private static final String CAPTION_UNTRUSTED = "untrusted:";

    /** The caption of a file message, or null. */
    private String captionOf(Message media) {
        if (captionUuids.isEmpty() && captionsLoaded) {
            return null;
        }
        String caption = ids.captionFor(captionSender(media), media.getUuid(), media.getRemoteMsgId());
        if (caption == null && media.getEncryption() != Message.ENCRYPTION_AXOLOTL) {
            caption = ids.captionFor(CAPTION_UNTRUSTED + captionSender(media), media.getUuid(), media.getRemoteMsgId());
        }
        return caption;
    }

    /** The caption messages among these whose file is among them too, from the same sender. */
    private Set<String> attachedCaptions(List<Message> messages) {
        if (!captionsLoaded) {
            captionUuids.addAll(ids.captionUuids());
            captionsLoaded = true;
        }
        HashSet<String> attached = new HashSet<>();
        if (captionUuids.isEmpty()) {
            return attached;
        }
        HashMap<String, String> mediaSenders = new HashMap<>();
        HashSet<String> encryptedMedia = new HashSet<>();
        for (Message message : messages) {
            if (isMedia(message)) {
                String sender = captionSender(message);
                mediaSenders.put(message.getUuid(), sender);
                if (message.getRemoteMsgId() != null) mediaSenders.put(message.getRemoteMsgId(), sender);
                if (message.getEncryption() == Message.ENCRYPTION_AXOLOTL) {
                    encryptedMedia.add(message.getUuid());
                    if (message.getRemoteMsgId() != null) encryptedMedia.add(message.getRemoteMsgId());
                }
            }
        }
        for (Message message : messages) {
            if (message.getType() != Message.TYPE_TEXT || !captionUuids.contains(message.getUuid())) {
                continue;
            }
            if (message.getStatus() != Message.STATUS_RECEIVED) {
                logCaptionStatus(message);
                if (message.getStatus() == Message.STATUS_SEND_FAILED) {
                    // Our caption the engine could not send: shown as a failed text, no longer under its file.
                    forgetCaption(message);
                    continue;
                }
            }
            String[] caption = ids.captionOf(message.getUuid());
            String sender = caption == null ? null : mediaSenders.get(caption[0]);
            if (sender != null && (caption[1].equals(sender)
                    || caption[1].equals(CAPTION_UNTRUSTED + sender) && !encryptedMedia.contains(caption[0]))) {
                attached.add(message.getUuid());
                // Shown on its own before its file came: Telegram drops that message now.
                int shownId = ids.findMessage(message.getUuid());
                if (shownId != 0 && hiddenCaptions.add(message.getUuid())) {
                    pendingDeletes.add(shownId);
                }
            }
        }
        return attached;
    }

    /** The last status logged for each of our captions, so the log shows each change once. */
    private final Map<String, Integer> loggedCaptionStatus = new java.util.concurrent.ConcurrentHashMap<>();

    private void logCaptionStatus(Message caption) {
        if (!BuildVars.LOGS_ENABLED) {
            return;
        }
        Integer previous = loggedCaptionStatus.put(caption.getUuid(), caption.getStatus());
        if (previous == null || previous != caption.getStatus()) {
            FileLog.d("cogram: caption " + caption.getUuid() + " status " + previous + " -> " + caption.getStatus()
                    + " encryption=" + caption.getEncryption());
        }
    }

    /** Captions already taken off Telegram's list, so each is deleted there once. */
    private final Set<String> hiddenCaptions = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Records a caption, ours as we send it or another's as it comes. */
    private void rememberCaption(Message caption, String target, String sender, String text) {
        ids.putCaption(caption.getUuid(), target, sender, text);
        captionUuids.add(caption.getUuid());
    }

    /** The one entry kept for its call, once the call has settled. */
    private boolean isShownCall(Message message, Map<String, Message> calls) {
        return calls.get(message.getRemoteMsgId()) == message && !callUnsettled(message);
    }

    private static boolean isLoggedCall(Message message) {
        return message.getType() == Message.TYPE_RTP_SESSION && message.getRemoteMsgId() != null;
    }

    /**
     * One entry per call. The engine may log a call twice: once from the proposal it finds while catching
     * up, as not answered, and again when the call ends. The answered one wins, else the newest.
     */
    private static Map<String, Message> callEntries(List<Message> messages) {
        Map<String, Message> calls = new HashMap<>();
        for (Message message : messages) {
            if (!isLoggedCall(message)) {
                continue;
            }
            Message kept = calls.get(message.getRemoteMsgId());
            boolean answered = RtpSessionStatus.of(message.getBody()).successful;
            if (kept == null || answered || !RtpSessionStatus.of(kept.getBody()).successful) {
                calls.put(message.getRemoteMsgId(), message);
            }
        }
        return calls;
    }

    /** Longer than a call rings, so a call the engine logged as soon as it was proposed has settled. */
    private static final long CALL_SETTLE_MS = 45_000;
    private final java.util.concurrent.ScheduledExecutorService settleTimer =
            Executors.newSingleThreadScheduledExecutor();

    /**
     * Whether a call entry that says "not answered" may still be answered. Telegram's server only logs a
     * call once it ended, and Telegram shows a "missed call" notification for every unanswered entry, so
     * such an entry waits while its call is going on and, unless this phone saw the call end, for a while
     * after it was proposed. It stays out of every answer meanwhile, chat lists and histories included: an
     * entry Telegram got there counts as known and would never come to it as a new message.
     */
    private boolean callUnsettled(Message message) {
        if (!isLoggedCall(message) || RtpSessionStatus.of(message.getBody()).successful) {
            return false;
        }
        String session = message.getRemoteMsgId();
        Account account = account();
        if (account != null) {
            eu.siacs.conversations.xmpp.jingle.JingleRtpConnection ongoing = account.getXmppConnection()
                    .getManager(eu.siacs.conversations.xmpp.manager.JingleManager.class).getOngoingRtpConnection();
            if (ongoing != null && session.equals(ongoing.getId().sessionId)) {
                settleLater(5_000);
                return true;
            }
        }
        if (endedCalls.contains(session)) {
            return false;
        }
        // Entries are stamped on the server's clock.
        long left = message.getTimeSent() + CALL_SETTLE_MS - eu.siacs.conversations.utils.ServerClock.now();
        if (left > 0) {
            settleLater(left + 500);
            return true;
        }
        return false;
    }

    /** Calls this phone saw end, whose entries need not wait. */
    private final Set<String> endedCalls = Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private final java.util.concurrent.atomic.AtomicLong settleAt = new java.util.concurrent.atomic.AtomicLong();

    /** One timer, for the earliest entry to settle, since every answer asks again. */
    private void settleLater(long delayMs) {
        long now = System.currentTimeMillis();
        long at = now + delayMs;
        long pending = settleAt.get();
        if (pending > now && pending <= at) {
            return;
        }
        settleAt.set(at);
        settleTimer.schedule(() -> {
            settleAt.compareAndSet(at, 0);
            scheduleSync();
        }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private static final String CALL_REASON_PREFIX = "call_reason_";

    /** How an unanswered call ended, which tells Telegram's entry apart: missed, declined or cancelled. */
    private TLRPC.PhoneCallDiscardReason callReason(String session) {
        String reason = session == null ? null : preferences.getString(CALL_REASON_PREFIX + session, null);
        if (XmppCalls.REASON_BUSY.equals(reason)) {
            return new TLRPC.TL_phoneCallDiscardReasonBusy();
        }
        if (XmppCalls.REASON_DISCONNECT.equals(reason)) {
            return new TLRPC.TL_phoneCallDiscardReasonDisconnect();
        }
        return new TLRPC.TL_phoneCallDiscardReasonMissed();
    }

    private static boolean isShown(Message message) {
        // A timed file's marker is part of its file, not a message of its own; nor is a vote, closing or count part of
        // the chat, nor a story's seen message.
        return message.getType() != Message.TYPE_STATUS
                && !(message.getType() == Message.TYPE_TEXT && (TimedMedia.parse(message.getBody()) != null
                        || Polls.parseChange(message.getBody()) != null
                        || message.getEncryption() == Message.ENCRYPTION_AXOLOTL && Stories.parseSeen(message.getBody()) != null));
    }

    private static String textOf(Message message) {
        switch (message.getEncryption()) {
            case Message.ENCRYPTION_PGP:
            case Message.ENCRYPTION_DECRYPTION_FAILED:
            case Message.ENCRYPTION_AXOLOTL_NOT_FOR_THIS_DEVICE:
            case Message.ENCRYPTION_AXOLOTL_FAILED:
                return TEXT_UNREADABLE;
            default:
                if (message.getBody() != null && message.getBody().matches("null\\|\\d+")) {
                    // An older engine lost the link of a file while checking its size.
                    return TEXT_FILE;
                }
                if (message.getType() != Message.TYPE_TEXT) {
                    return TEXT_FILE;
                }
                // A plain link stays as it is, for the user to open if they choose; an encrypted file's opens nowhere.
                return isForeignFile(message) && !message.getBody().startsWith("http")
                        ? LocaleController.getString(R.string.PhogramForeignFile) : message.getBody();
        }
    }

    /** Whether a message came unencrypted in a chat whose messages are encrypted, which Telegram then marks. */
    private static boolean cameUnencrypted(Message message) {
        return message.getStatus() == Message.STATUS_RECEIVED && message.getEncryption() == Message.ENCRYPTION_NONE
                && message.getConversation() instanceof Conversation
                && ((Conversation) message.getConversation()).getNextEncryption() == Message.ENCRYPTION_AXOLOTL;
    }

    // A message may act on another one: a vote, a change to a list, a caption, a timer. Acting on an encrypted one takes
    // an encrypted message from a trusted device, since any other could be the server's. It is the message acted on
    // that decides, not the chat, so what was sent unencrypted goes on working.

    /** Whether a message was decrypted here and came from a device we trust, or this one. */
    private boolean isAuthentic(Message message) {
        return message.getEncryption() == Message.ENCRYPTION_AXOLOTL && !isFromDistrusted(message);
    }

    /**
     * Whether an encrypted message came from a device that is not trusted: one of a contact whose devices were verified
     * that was not, one refused, or one of ours after it was ended. What ours sent before that stays as it was.
     */
    private boolean isFromDistrusted(Message message) {
        if (message.getEncryption() != Message.ENCRYPTION_AXOLOTL || !(message.getConversation() instanceof Conversation)
                || !message.getConversation().getAccount().getAxolotlService().isDistrusted(message.getFingerprint())) {
            return false;
        }
        return message.getTimeSent() / 1000 > devices.endedAt(message.getFingerprint());
    }

    private boolean mayChange(Message change, Message target) {
        return target.getEncryption() != Message.ENCRYPTION_AXOLOTL || isAuthentic(change);
    }

    /** As above, for a message known by its id only. One that isn't here counts as encrypted. */
    private boolean mayChange(Message change, Conversation chat, String targetId) {
        if (isAuthentic(change)) {
            return true;
        }
        Message target = chat == null ? null : messageWithId(chat, targetId);
        return target != null && mayChange(change, target);
    }

    /** A message by the id its sender gave it, from memory or storage, or null. */
    private Message messageWithId(Conversation chat, String id) {
        Message message = chat.findMessageWithUuidOrRemoteId(id, null, null);
        return message != null ? message : DatabaseBackend.getInstance(context).getMessageWithUuidOrRemoteId(chat, id);
    }

    private TLRPC.Message toTl(Message message, long peerId) {
        if (message.getType() == Message.TYPE_RTP_SESSION) {
            return callToTl(message, peerId);
        }
        boolean out = message.getStatus() != Message.STATUS_RECEIVED;
        TLRPC.TL_message tl = new TLRPC.TL_message();
        tl.id = ids.messageId(message.getUuid(), message.getTimeSent());
        tl.out = out;
        tl.date = (int) (message.getTimeSent() / 1000);
        tl.message = textOf(message);
        boolean room = isRoom(message);
        tl.peer_id = peerOf(peerId, room);
        tl.from_id = peerUser(out ? selfId : room ? senderId(message) : peerId);
        tl.dialog_id = room ? -peerId : peerId;
        tl.media = new TLRPC.TL_messageMediaEmpty();
        tl.flags = TLObject.FLAG_8 | TLObject.FLAG_9;
        Stories.Reply storyReply = message.getType() == Message.TYPE_TEXT && message.getEncryption() == Message.ENCRYPTION_AXOLOTL
                && !room ? Stories.parseReply(message.getBody()) : null;
        if (isMedia(message)) {
            String caption = captionOf(message);
            tl.message = caption != null ? caption : "";
            TLRPC.MessageMedia sent = out ? storedMedia(tl.id) : null;
            if (sent != null) {
                // Our own file too, so that Telegram reads every size of it from the engine's copy.
                File file = service.getFileBackend().getFile(message);
                if (file.exists()) {
                    showEngineFile(mediaId(tl.id), sent, file);
                }
            }
            tl.media = sent != null ? sent : media(message, tl.id, tl.date);
            TimedMedia.Marker timed = timedMarker(message);
            if (timed != null) {
                // Telegram then hides it until tapped, keeps it from being saved or forwarded, and blocks screenshots.
                TimedMedia.apply(tl.media, timed.seconds);
                tl.media_unread = !out && !preferences.contains(PREFERENCE_TIMED_OPENED + message.getUuid());
                if (!timed.caption.isEmpty()) {
                    tl.message = timed.caption;
                }
            }
            long album = albumGroup(message);
            if (album != 0) {
                tl.grouped_id = album;
                tl.flags |= TLObject.FLAG_17;
            }
        } else if (storyReply != null) {
            // A reply to a story, which Telegram shows above it; once the story is gone here, the text alone.
            long owner = out ? peerId : selfId;
            XmppIdMap.StoryRow story = ids.story(owner, storyReply.story);
            tl.message = storyReply.text;
            if (story != null) {
                TLRPC.TL_messageReplyStoryHeader header = new TLRPC.TL_messageReplyStoryHeader();
                header.peer = peerUser(owner);
                header.story_id = story.id;
                tl.reply_to = header;
                tl.flags |= TLObject.FLAG_3;
            }
        } else if (message.getType() == Message.TYPE_TEXT && message.isGeoUri()) {
            // Conversations sends a location as a geo URI for the whole body; Telegram shows it as a location.
            TLRPC.MessageMedia location = locationMedia(message.getBody());
            if (location != null) {
                tl.message = "";
                tl.media = location;
            }
        } else if (message.getType() == Message.TYPE_TEXT && !TEXT_UNREADABLE.equals(tl.message)) {
            TLRPC.TL_messageMediaToDo todo = todoMedia(message);
            PollRef poll = todo == null ? pollOf(message) : null;
            TLRPC.Message change = todo == null && poll == null ? todoChange(message, tl) : null;
            Quote quote = todo == null && poll == null && change == null ? Quote.of(message.getBody()) : null;
            int replyTo = quote == null ? 0 : quotedMessageId(message, quote);
            if (todo != null) {
                tl.message = "";
                tl.media = todo;
            } else if (poll != null) {
                tl.message = poll.poll.description;
                tl.media = pollMedia(poll);
            } else if (change != null) {
                snapshots.putIfAbsent(tl.id, snapshot(message));
                return change;
            } else if (replyTo != 0) {
                tl.message = quote.text;
                TLRPC.TL_messageReplyHeader header = new TLRPC.TL_messageReplyHeader();
                header.reply_to_msg_id = replyTo;
                header.flags |= TLObject.FLAG_4;
                tl.reply_to = header;
                tl.flags |= TLObject.FLAG_3;
            }
        }
        if (message.edited()) {
            tl.edit_date = tl.date;
            tl.flags |= TLObject.FLAG_15;
        }
        if (!message.getReactions().isEmpty()) {
            tl.reactions = reactionsOf(message);
            tl.flags |= TLObject.FLAG_20;
        }
        if (addLinkEntities(tl.message, tl.entities)) {
            tl.flags |= TLObject.FLAG_7;
        }
        if (cameUnencrypted(message)) {
            // Shown before the time, where Telegram puts the name of a channel post's author.
            tl.post_author = LocaleController.getString(R.string.PhogramNoEncryptionTitle);
            tl.flags |= TLObject.FLAG_16;
        } else if (isFromDistrusted(message)) {
            tl.post_author = LocaleController.getString(R.string.PhogramFromUnverified);
            tl.flags |= TLObject.FLAG_16;
        }
        // What Telegram now holds, so a later download, edit or reaction reaches it as an edit.
        snapshots.putIfAbsent(tl.id, snapshot(message));
        return tl;
    }

    /**
     * Marks the web addresses and e-mail addresses in a text. Telegram only makes a link of what the
     * server marked, and XMPP messages carry plain text, so the gateway marks them as Telegram's server would.
     */
    static boolean addLinkEntities(String text, ArrayList<TLRPC.MessageEntity> entities) {
        if (TextUtils.isEmpty(text)) {
            return false;
        }
        boolean added = false;
        java.util.regex.Matcher url = android.util.Patterns.WEB_URL.matcher(text);
        while (url.find()) {
            // A word that only looks like a domain, such as "file.txt", is not a link without a scheme or www.
            String found = url.group();
            String lower = found.toLowerCase(Locale.ROOT);
            if (!lower.startsWith("http://") && !lower.startsWith("https://") && !lower.startsWith("www.")
                    && !found.contains("/")) {
                continue;
            }
            TLRPC.TL_messageEntityUrl entity = new TLRPC.TL_messageEntityUrl();
            entity.offset = url.start();
            entity.length = url.end() - url.start();
            entities.add(entity);
            added = true;
        }
        java.util.regex.Matcher email = android.util.Patterns.EMAIL_ADDRESS.matcher(text);
        while (email.find()) {
            TLRPC.TL_messageEntityEmail entity = new TLRPC.TL_messageEntityEmail();
            entity.offset = email.start();
            entity.length = email.end() - email.start();
            entities.add(entity);
            added = true;
        }
        if (added) {
            Collections.sort(entities, (a, b) -> Integer.compare(a.offset, b.offset));
        }
        return added;
    }

    /** A point, or a venue when the URI names the place as Android's "?q=lat,lon(name)" does. */
    static TLRPC.MessageMedia locationMedia(String body) {
        de.gultsch.common.MiniUri uri = de.gultsch.common.MiniUri.getOrNull(body == null ? null : body.trim());
        if (!(uri instanceof de.gultsch.common.MiniUri.Geo)) {
            return null;
        }
        de.gultsch.common.MiniUri.Geo geo = (de.gultsch.common.MiniUri.Geo) uri;
        if (!(Math.abs(geo.getLatitude()) <= 90 && Math.abs(geo.getLongitude()) <= 180)) {
            // No place on earth, nor a number at times: a map would fail on it, so it stays text.
            return null;
        }
        TLRPC.TL_geoPoint point = new TLRPC.TL_geoPoint();
        point.lat = geo.getLatitude();
        point._long = geo.getLongitude();
        String label = geo.getLabel().orNull();
        if (label != null) {
            try {
                label = java.net.URLDecoder.decode(label, "UTF-8");
            } catch (Exception ignored) {
            }
        }
        if (label == null || label.trim().isEmpty()) {
            TLRPC.TL_messageMediaGeo media = new TLRPC.TL_messageMediaGeo();
            media.geo = point;
            return media;
        }
        TLRPC.TL_messageMediaVenue venue = new TLRPC.TL_messageMediaVenue();
        venue.geo = point;
        venue.title = label.trim();
        venue.address = "";
        venue.provider = "";
        venue.venue_id = "";
        venue.venue_type = "";
        return venue;
    }

    /** A file or a link to one, which Conversations sends as the message's whole body. */
    private static boolean isMedia(Message message) {
        if (TEXT_UNREADABLE.equals(textOf(message))) {
            return false;
        }
        // While a file downloads its body is "link|size", which no longer reads as a link.
        return message.isFileOrImage() || message.getTransferable() != null
                || linksToFile(message) && MediaHosts.allows(HttpConnectionManager.linkOf(message));
    }

    private static boolean linksToFile(Message message) {
        return message.treatAsDownloadable() || message.isOOb() && message.getFileParams().url != null;
    }

    /** A link to a file on a server that is not ours, which is never fetched (see MediaHosts). */
    private static boolean isForeignFile(Message message) {
        return !message.isFileOrImage() && message.getTransferable() == null && linksToFile(message)
                && !MediaHosts.allows(HttpConnectionManager.linkOf(message));
    }

    /** The engine fetches small files on arrival, and a message shows once it can show the file too. */
    private static boolean isDownloading(Message message) {
        Transferable transferable = message.getTransferable();
        if (transferable == null) {
            return false;
        }
        int status = transferable.getStatus();
        return status == Transferable.STATUS_CHECKING || status == Transferable.STATUS_DOWNLOADING;
    }

    /** A file the engine left for the user to ask for, its size known or not yet. */
    private static boolean isOffered(Transferable transferable) {
        return transferable != null && (transferable.getStatus() == Transferable.STATUS_OFFER
                || transferable.getStatus() == Transferable.STATUS_OFFER_CHECK_FILESIZE);
    }

    private static long mediaId(int messageId) {
        return MEDIA_ID_BASE | (messageId & 0xffffffffL);
    }

    static boolean isMediaId(long id) {
        return (id & MEDIA_ID_BASE) != 0;
    }

    static boolean isPostMediaId(long id) {
        return isMediaId(id) && (id & POST_MEDIA) != 0;
    }

    /**
     * Files become Telegram documents, with voice messages and pictures marked so that Telegram's
     * voice player and photo cells show them. Pictures not yet downloaded stay documents, since
     * Telegram needs a picture's size before it can lay out a photo.
     */
    private TLRPC.MessageMedia media(Message message, int messageId, int date) {
        File file = service.getFileBackend().getFile(message);
        boolean local = file.exists() && !isDownloading(message);
        Message.FileParams params = message.getFileParams();
        String mime = message.getMimeType();
        if (mime == null && params.url != null) {
            // A body of "link|size" hides the extension from the engine, but the link still has it.
            mime = MimeUtils.guessMimeTypeFromExtension(MimeUtils.extractRelevantExtension(params.url));
        }
        if (mime == null) {
            mime = "application/octet-stream";
        }
        long size = local ? eu.siacs.conversations.persistance.FileCodec.length(file) : params.getSize();
        int width = params.width;
        int height = params.height;
        if (local && mime.startsWith("image/") && (width == 0 || height == 0)) {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (java.io.InputStream in = eu.siacs.conversations.persistance.FileCodec.openForRead(file)) {
                BitmapFactory.decodeStream(in, null, bounds);
            } catch (java.io.IOException | RuntimeException e) {
                FileLog.d("cogram: a picture's size was not read: " + e.getClass().getSimpleName());
            }
            width = bounds.outWidth;
            height = bounds.outHeight;
        }
        long id = mediaId(messageId);
        TLRPC.MessageMedia media;
        if (local && width > 0 && height > 0 && (mime.equals("image/jpeg") || mime.equals("image/png") || mime.equals("image/webp"))) {
            TLRPC.TL_photo photo = new TLRPC.TL_photo();
            photo.id = id;
            photo.access_hash = id;
            photo.file_reference = new byte[0];
            photo.date = date;
            photo.dc_id = PHOTO_DC_ID;
            addPhotoSizes(photo, width, height, (int) size);
            TLRPC.TL_messageMediaPhoto photoMedia = new TLRPC.TL_messageMediaPhoto();
            photoMedia.photo = photo;
            photoMedia.flags = TLObject.FLAG_0;
            media = photoMedia;
        } else {
            TLRPC.TL_document document = new TLRPC.TL_document();
            document.id = id;
            document.access_hash = id;
            document.file_reference = new byte[0];
            document.date = date;
            document.mime_type = mime;
            document.size = size;
            document.dc_id = PHOTO_DC_ID;
            String name = fileName(message, file);
            TLRPC.TL_documentAttributeFilename fileName = new TLRPC.TL_documentAttributeFilename();
            fileName.file_name = name;
            document.attributes.add(fileName);
            int runtime = params.runtime;
            if (runtime == 0 && local && (mime.startsWith("audio/") || mime.startsWith("video/"))) {
                runtime = mediaRuntime(file);
            }
            int duration = (runtime + 999) / 1000;
            if (mime.startsWith("audio/")) {
                TLRPC.TL_documentAttributeAudio audio = new TLRPC.TL_documentAttributeAudio();
                audio.voice = isVoice(message, mime);
                audio.duration = duration;
                audio.flags = audio.voice ? TLObject.FLAG_10 : 0;
                document.attributes.add(audio);
            } else if (mime.startsWith("video/")) {
                TLRPC.TL_documentAttributeVideo video = new TLRPC.TL_documentAttributeVideo();
                video.duration = duration;
                video.w = width;
                video.h = height;
                document.attributes.add(video);
            }
            TLRPC.TL_messageMediaDocument documentMedia = new TLRPC.TL_messageMediaDocument();
            documentMedia.document = document;
            documentMedia.flags = TLObject.FLAG_0;
            media = documentMedia;
        }
        // Telegram's parser fills in the file locations its loaders use.
        SerializedData data = serialize(media);
        TLRPC.MessageMedia parsed = TLRPC.MessageMedia.TLdeserialize(data, data.readInt32(false), false);
        if (local) {
            showEngineFile(id, parsed, file);
        }
        return parsed;
    }

    /** What moving the engine's files to encrypted ones asks of this side. */
    private final MediaVault.Engine mediaEngine = new MediaVault.Engine() {
        @Override
        public java.util.Set<String> busy() {
            // Offered, fetching, or failed partway: its file may still grow, plain.
            java.util.Set<String> busy = new java.util.HashSet<>();
            List<Message> messages = new ArrayList<>();
            synchronized (XmppBackend.this) {
                if (service == null) {
                    return busy;
                }
                for (Conversation conversation : chats()) {
                    messages.clear();
                    conversation.populateWithMessages(messages);
                    for (Message message : messages) {
                        if (message.getTransferable() != null) {
                            busy.add(message.getUuid());
                        }
                    }
                }
            }
            return busy;
        }

        @Override
        public boolean rewrapped(File file) {
            // Received while locked, its sizes and length could not be read then (the key was shut); now they can.
            String name = file.getName();
            int dot = name.indexOf('.');
            Message message = findMessage(dot > 0 ? name.substring(0, dot) : name);
            XmppConnectionService engine = service;
            if (engine == null || message == null || !isMedia(message)) {
                return false;
            }
            Message.FileParams params = message.getFileParams();
            if (params.width > 0 || params.height > 0 || params.runtime > 0) {
                return false;
            }
            engine.getFileBackend().updateFileParams(message, params.url);
            engine.updateMessage(message, true);
            scheduleSync();
            Message.FileParams read = message.getFileParams();
            return read.width > 0 || read.height > 0 || read.runtime > 0;
        }

        @Override
        public void sealed(File file) {
            String path = file.getAbsolutePath();
            org.telegram.messenger.FileLoader.getInstance(org.telegram.messenger.UserConfig.selectedAccount).forgetLocalPath(path);
            for (java.util.Iterator<String> shown = shownEngineFiles.values().iterator(); shown.hasNext(); ) {
                if (path.equals(shown.next())) {
                    shown.remove();
                }
            }
        }
    };

    /** Marks a media id whose engine file is encrypted, which Telegram is not pointed at. */
    private static final String ENCRYPTED_SHOWN = "";

    /** Media ids whose engine file Telegram already points at in this run, with that file's path. */
    private final Map<Long, String> shownEngineFiles = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The encrypted files of chats, by media id, so that their parts are read without the lock a sync or a history
     * holds. Only encrypted ones: they are put in place whole, while a plain one may still be growing.
     */
    private final Map<Long, File> encryptedFiles = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Points Telegram at the engine's own copy of a chat's file, which Telegram then shows and plays as
     * a file it has, instead of fetching it through the gateway into a second copy. Both copies used to
     * stay on the phone, Telegram's in a folder other apps and a computer on USB could read.
     */
    private void showEngineFile(long mediaId, TLRPC.MessageMedia media, File file) {
        String path = file.getAbsolutePath();
        String shown = shownEngineFiles.get(mediaId);
        if (path.equals(shown) || ENCRYPTED_SHOWN.equals(shown)) {
            return;
        }
        org.telegram.messenger.FileLoader loader = org.telegram.messenger.FileLoader.getInstance(org.telegram.messenger.UserConfig.selectedAccount);
        if (MediaCrypt.isEncrypted(file)) {
            // Telegram's readers take the file by its path; an encrypted one they get through the gateway instead,
            // decrypted part by part, into Telegram's own files, which go as the app locks. A path an earlier run
            // gave is taken back.
            if (media instanceof TLRPC.TL_messageMediaDocument && media.document != null) {
                loader.setLocalPathTo(media.document, null);
            } else if (media instanceof TLRPC.TL_messageMediaPhoto && media.photo != null) {
                for (TLRPC.PhotoSize size : media.photo.sizes) {
                    loader.setLocalPathTo(size, null);
                }
            }
            shownEngineFiles.put(mediaId, ENCRYPTED_SHOWN);
            encryptedFiles.put(mediaId, file);
            return;
        }
        if (media instanceof TLRPC.TL_messageMediaDocument && media.document != null) {
            loader.setLocalPathTo(media.document, path);
        } else if (media instanceof TLRPC.TL_messageMediaPhoto && media.photo != null && !media.photo.sizes.isEmpty()) {
            // The preview is drawn from the same file, so it is never fetched as a copy either.
            for (TLRPC.PhotoSize size : media.photo.sizes) {
                loader.setLocalPathTo(size, path);
            }
        } else {
            return;
        }
        shownEngineFiles.put(mediaId, path);
    }

    /** Telegram's own name for its small preview size, and the side it makes that preview. */
    private static final String PHOTO_PREVIEW_TYPE = "s";
    private static final int PHOTO_PREVIEW_SIDE = 90;

    /**
     * The picture, and a small preview of it that Telegram draws, blurred, while the picture loads. With the
     * picture alone Telegram took the picture for its own preview: it drew it unblurred at the size of the
     * bubble, and after a send it filed the small preview it had made under the picture's own name, so the
     * picture showed pixelated until it was opened. A sent picture's preview has Telegram's type, which is how
     * Telegram matches the preview it made to this one and keeps it where it belongs.
     */
    private static void addPhotoSizes(TLRPC.TL_photo photo, int width, int height, int size) {
        TLRPC.TL_photoSize full = new TLRPC.TL_photoSize();
        full.type = "y";
        full.w = width;
        full.h = height;
        full.size = size;
        photo.sizes.add(full);
        int side = Math.max(width, height);
        if (side <= PHOTO_PREVIEW_SIDE) {
            return;
        }
        float scale = side / (float) PHOTO_PREVIEW_SIDE;
        TLRPC.TL_photoSize preview = new TLRPC.TL_photoSize();
        preview.type = PHOTO_PREVIEW_TYPE;
        preview.w = Math.max(1, Math.round(width / scale));
        preview.h = Math.max(1, Math.round(height / scale));
        preview.size = size;
        photo.sizes.add(preview);
    }

    /** The name as sent comes first, since Telegram finds its copy of a file by the name's extension. */
    private static String fileName(Message message, File file) {
        String url = message.getFileParams().url;
        if (url != null) {
            // The fragment of an aesgcm link is the file's key, which must never become its name.
            String path = Uri.parse(url).getLastPathSegment();
            if (!TextUtils.isEmpty(path)) {
                return path;
            }
        }
        return file.exists() ? file.getName() : message.getUuid();
    }

    /** Conversations names its recordings this way, and other clients send voice as Ogg Opus. */
    private static boolean isVoice(Message message, String mime) {
        // The name as sent, since a downloaded file is stored under the engine's own name.
        String url = message.getFileParams().url;
        String sent = url == null ? "" : String.valueOf(Uri.parse(url).getLastPathSegment()).toLowerCase(Locale.ROOT);
        if (sent.startsWith("recording") || sent.startsWith("voice")) {
            return true;
        }
        // Recorders write these formats, while music comes as mp3, flac or wav and keeps the player.
        return mime.equals("audio/ogg") || mime.equals("audio/opus") || mime.equals("audio/mp4") || mime.equals("audio/m4a")
                || mime.equals("audio/x-m4a") || mime.equals("audio/aac") || mime.equals("audio/amr")
                || mime.equals("audio/3gpp") || mime.equals("audio/webm");
    }

    /**
     * Lengths read, by the file's path, length and time: Telegram is told a message again at every sync, and the read
     * is not repeated. Only what was read is kept, so a file that could not be read then is tried again.
     */
    private static final android.util.LruCache<String, Integer> runtimes = new android.util.LruCache<>(256);

    /**
     * The length of a recording in milliseconds, for files sent without it. The engine keeps files encrypted, so it is
     * read through the file codec: in memory, never from a plain copy; while the key is shut it is not read at all.
     */
    private static int mediaRuntime(File file) {
        String key = file.getAbsolutePath() + '\u0000' + file.length() + '\u0000' + file.lastModified();
        Integer known = runtimes.get(key);
        if (known != null) {
            return known;
        }
        android.media.MediaMetadataRetriever retriever = new android.media.MediaMetadataRetriever();
        try (eu.siacs.conversations.persistance.FileCodec.View view =
                     eu.siacs.conversations.persistance.FileCodec.view(file);
             android.os.ParcelFileDescriptor descriptor = view.openDescriptor()) {
            retriever.setDataSource(descriptor.getFileDescriptor());
            String duration = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            int runtime = duration == null ? 0 : Integer.parseInt(duration);
            if (runtime > 0) {
                runtimes.put(key, runtime);
            }
            return runtime;
        } catch (Exception e) {
            return 0;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignore) {
            }
        }
    }

    /** The engine logs each call as a message, which Telegram shows as a call entry in the chat and the calls list. */
    private TLRPC.Message callToTl(Message message, long peerId) {
        boolean out = message.getStatus() != Message.STATUS_RECEIVED;
        RtpSessionStatus status = RtpSessionStatus.of(message.getBody());
        TLRPC.TL_messageActionPhoneCall action = new TLRPC.TL_messageActionPhoneCall();
        action.call_id = ids.messageId(message.getUuid(), message.getTimeSent());
        if (status.successful) {
            action.duration = (int) (status.duration / 1000);
            action.flags |= TLObject.FLAG_1;
        } else {
            action.reason = callReason(message.getRemoteMsgId());
            action.flags |= TLObject.FLAG_0;
        }
        TLRPC.TL_messageService tl = new TLRPC.TL_messageService();
        tl.id = (int) action.call_id;
        tl.out = out;
        tl.date = (int) (message.getTimeSent() / 1000);
        tl.peer_id = peerUser(peerId);
        tl.from_id = peerUser(out ? selfId : peerId);
        tl.dialog_id = peerId;
        tl.action = action;
        tl.flags = TLObject.FLAG_8;
        return tl;
    }

    private static TLRPC.Peer peerUser(long userId) {
        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
        peer.user_id = userId;
        return peer;
    }

    /** The username is the address without its server, which is how the profile shows it. */
    private TLRPC.User createUser(long id, String name, String username, String avatar, TLRPC.UserStatus status, boolean isSelf) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = id;
        user.access_hash = id;
        user.first_name = name;
        user.last_name = "";
        user.username = username;
        user.status = status;
        user.self = isSelf;
        user.contact = !isSelf;
        user.mutual_contact = !isSelf;
        user.flags = TLObject.FLAG_0 | TLObject.FLAG_1 | TLObject.FLAG_3 | TLObject.FLAG_6;
        if (avatar != null) {
            user.photo = profilePhoto(avatar);
            user.flags |= TLObject.FLAG_5;
        }
        return user;
    }

    private TLRPC.User contactUser(Conversation conversation) {
        return contactUser(conversation.getContact());
    }

    private TLRPC.User contactUser(Contact contact) {
        long peerId = peerId(contact);
        TLRPC.User user = createUser(peerId, contact.getDisplayName(), contact.getAddress().getLocal(), contact.getAvatar(), statusOf(contact, peerId), false);
        user.contact = contact.showInContactList();
        user.mutual_contact = contact.getOption(Contact.Options.TO) && contact.getOption(Contact.Options.FROM);
        user.close_friend = storyPeople(PREFERENCE_CLOSE_FRIENDS).contains(peerId);
        user.stories_hidden = storyPeople(PREFERENCE_STORIES_HIDDEN).contains(peerId);
        return user;
    }

    private long peerId(Contact contact) {
        return ids.peerId(contact.getAddress().asBareJid().toString());
    }

    /** The roster entry for a peer. The engine makes one on demand, without starting a chat. */
    private Contact contact(long peerId) {
        String jid = ids.peerJid(peerId);
        Account account = service == null ? null : account();
        if (jid == null || account == null || Jid.of(jid).getResource() != null) {
            return null;
        }
        return account.getRoster().getContact(Jid.of(jid));
    }

    private static boolean hasPendingRequest(Contact contact) {
        return contact.getOption(Contact.Options.PENDING_SUBSCRIPTION_REQUEST);
    }

    /** The people Telegram lists as contacts, and those waiting for an answer to their contact request. */
    private List<Contact> rosterContacts() {
        ArrayList<Contact> contacts = new ArrayList<>();
        Account account = account();
        if (account == null) {
            return contacts;
        }
        for (Contact contact : account.getRoster().getContacts()) {
            if (contact.showInContactList() || hasPendingRequest(contact)) {
                contacts.add(contact);
            }
        }
        return contacts;
    }

    /** A contact request has no message in XMPP, so it appears as a service message that opens the chat. */
    private TLRPC.Message contactRequestMessage(Contact contact) {
        long peerId = peerId(contact);
        int id = ids.messageId(CONTACT_REQUEST_PREFIX + contact.getAddress().asBareJid(), System.currentTimeMillis());
        TLRPC.TL_messageActionCustomAction action = new TLRPC.TL_messageActionCustomAction();
        action.message = LocaleController.getString(R.string.PhogramContactRequest);
        TLRPC.TL_messageService tl = new TLRPC.TL_messageService();
        tl.id = id;
        tl.date = (int) (ids.messageTime(id) / 1000);
        tl.peer_id = peerUser(peerId);
        tl.from_id = peerUser(peerId);
        tl.dialog_id = peerId;
        tl.action = action;
        tl.flags = TLObject.FLAG_8;
        return tl;
    }

    private TLRPC.User accountUser(Account account) {
        String name = account.getDisplayName();
        if (TextUtils.isEmpty(name)) {
            name = account.getJid().getLocal();
        }
        return createUser(selfId, name, account.getJid().getLocal(), account.getAvatar(), onlineStatus(), true);
    }

    private static TLRPC.UserStatus onlineStatus() {
        TLRPC.TL_userStatusOnline online = new TLRPC.TL_userStatusOnline();
        online.expires = now() + ONLINE_EXPIRES_SECONDS;
        return online;
    }

    /** XMPP keeps no last-seen time, so it is the moment this app last saw the contact go offline. */
    private TLRPC.UserStatus statusOf(Contact contact, long peerId) {
        String key = PREFERENCE_LAST_SEEN + peerId;
        if (!contact.getPresences().isEmpty()) {
            onlinePeers.add(peerId);
            return onlineStatus();
        }
        if (onlinePeers.remove(peerId)) {
            preferences.edit().putInt(key, now()).apply();
        }
        int lastSeen = preferences.getInt(key, 0);
        if (lastSeen == 0) {
            return new TLRPC.TL_userStatusRecently();
        }
        TLRPC.TL_userStatusOffline offline = new TLRPC.TL_userStatusOffline();
        // Telegram keeps an offline user's last-seen time in the expires field.
        offline.expires = lastSeen;
        return offline;
    }

    private static int now() {
        return (int) (System.currentTimeMillis() / 1000);
    }

    private static String snapshotOf(TLRPC.User user) {
        long photoId = user.photo == null ? 0 : user.photo.photo_id;
        boolean online = user.status instanceof TLRPC.TL_userStatusOnline;
        return user.first_name + "\n" + user.username + "\n" + photoId + "\n" + online;
    }

    private TLRPC.Updates createUsersUpdate(List<TLRPC.User> users) {
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        for (TLRPC.User user : users) {
            TL_update.TL_updateUser photo = new TL_update.TL_updateUser();
            photo.user_id = user.id;
            updates.updates.add(photo);

            // Telegram reads our own status as being online on another device, and then holds every
            // notification three seconds so that it does not ring on both; this phone is the device.
            if (user.id != selfId) {
                TL_update.TL_updateUserStatus status = new TL_update.TL_updateUserStatus();
                status.user_id = user.id;
                status.status = user.status;
                updates.updates.add(status);
            }

            TL_update.TL_updateUserName name = new TL_update.TL_updateUserName();
            name.user_id = user.id;
            name.first_name = user.first_name;
            name.last_name = user.last_name;
            TLRPC.TL_username username = new TLRPC.TL_username();
            username.username = user.username;
            username.active = true;
            name.usernames.add(username);
            updates.updates.add(name);
        }
        updates.users.addAll(users);
        updates.date = now();
        return updates;
    }

    private long photoId(String avatar) {
        long id;
        try {
            id = Long.parseLong(avatar.substring(0, Math.min(15, avatar.length())), 16);
        } catch (NumberFormatException e) {
            id = avatar.hashCode() & 0x7fffffffL;
        }
        id = Math.max(id, 1);
        avatarsByPhotoId.put(id, avatar);
        return id;
    }

    /** Built through Telegram's own parser, which fills in the file locations its image loader uses. */
    private TLRPC.UserProfilePhoto profilePhoto(String avatar) {
        TLRPC.TL_userProfilePhoto photo = new TLRPC.TL_userProfilePhoto();
        photo.photo_id = photoId(avatar);
        photo.dc_id = PHOTO_DC_ID;
        SerializedData data = serialize(photo);
        return TLRPC.UserProfilePhoto.TLdeserialize(data, data.readInt32(false), false);
    }

    private TLRPC.Photo photo(String avatar) {
        File file = FileBackend.getAvatarFile(context, avatar);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        int side = Math.max(bounds.outWidth, PHOTO_SMALL_SIDE);

        TLRPC.TL_photo photo = new TLRPC.TL_photo();
        photo.id = photoId(avatar);
        photo.access_hash = photo.id;
        photo.file_reference = new byte[0];
        photo.date = (int) (file.lastModified() / 1000);
        photo.dc_id = PHOTO_DC_ID;
        photo.sizes.add(photoSize("a", PHOTO_SMALL_SIDE, (int) file.length()));
        photo.sizes.add(photoSize("c", side, (int) file.length()));
        SerializedData data = serialize(photo);
        return TLRPC.Photo.TLdeserialize(data, data.readInt32(false), false);
    }

    private static TLRPC.PhotoSize photoSize(String type, int side, int size) {
        TLRPC.TL_photoSize photoSize = new TLRPC.TL_photoSize();
        photoSize.type = type;
        photoSize.w = side;
        photoSize.h = side;
        photoSize.size = size;
        return photoSize;
    }

    private static SerializedData serialize(TLObject object) {
        SerializedData out = new SerializedData(object.getObjectSize());
        object.serializeToStream(out);
        return new SerializedData(out.toByteArray());
    }

    private String avatarOf(long userId) {
        if (userId == selfId) {
            Account account = account();
            return account == null ? null : account.getAvatar();
        }
        Contact contact = contact(userId);
        return contact == null ? null : contact.getAvatar();
    }

    @Override
    public synchronized void whenReady(Runnable runnable) {
        if (service == null || contentClosed()) {
            waiting.add(runnable);
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("cogram: request waits for the engine, waiting = " + waiting.size());
            }
        } else {
            runnable.run();
        }
    }

    @Override
    public synchronized void whenConnected(Runnable runnable) {
        if (service == null) {
            waiting.add(runnable);
        } else {
            runnable.run();
        }
    }

    @Override
    public synchronized void setUpdatesListener(UpdatesListener listener) {
        this.listener = listener;
    }

    @Override
    public synchronized TLRPC.User selfUser() {
        Account account = service == null ? null : account();
        if (account != null) {
            self = accountUser(account);
        }
        return self;
    }

    @Override
    public synchronized List<TLRPC.User> users() {
        LinkedHashMap<Long, TLRPC.User> users = new LinkedHashMap<>();
        TLRPC.User me = selfUser();
        users.put(me.id, me);
        if (service != null) {
            for (Conversation conversation : chats()) {
                if (isRoom(conversation)) {
                    for (MucOptions.User member : roomMembers(conversation)) {
                        if (!isSelf(member)) {
                            memberUser(member);
                        }
                    }
                    continue;
                }
                TLRPC.User user = contactUser(conversation);
                users.put(user.id, user);
            }
            users.putAll(roomUsers);
            for (Contact contact : rosterContacts()) {
                TLRPC.User user = contactUser(contact);
                users.put(user.id, user);
            }
        }
        // We stay ourselves: a chat with our own address, or our address in the roster, must not stand in for us as
        // a stranger, which Telegram would take for someone who is neither us nor a contact (our stories then never
        // show). The entry keeps its place first.
        users.put(me.id, me);
        return new ArrayList<>(users.values());
    }

    @Override
    public synchronized TLRPC.User user(long userId) {
        if (userId == selfId) {
            return selfUser();
        }
        TLRPC.User member = roomUsers.get(userId);
        if (member != null) {
            return member;
        }
        Contact contact = contact(userId);
        return contact == null ? null : contactUser(contact);
    }

    @Override
    public synchronized String address(long userId) {
        if (userId == selfId) {
            Account account = service == null ? null : account();
            return account == null ? firstAccountAddress(context).asBareJid().toString() : account.getJid().asBareJid().toString();
        }
        return ids.peerJid(userId);
    }

    @Override
    public synchronized List<TLRPC.TL_contact> contacts() {
        ArrayList<TLRPC.TL_contact> contacts = new ArrayList<>();
        if (service == null) {
            return contacts;
        }
        for (Contact contact : rosterContacts()) {
            if (contact.showInContactList()) {
                TLRPC.TL_contact tl = new TLRPC.TL_contact();
                tl.user_id = peerId(contact);
                tl.mutual = contact.getOption(Contact.Options.TO) && contact.getOption(Contact.Options.FROM);
                contacts.add(tl);
            }
        }
        return contacts;
    }

    /** Finds contacts by name or address, and anyone at all when the query is a full user@server address. */
    @Override
    public synchronized List<TLRPC.User> search(String query) {
        LinkedHashMap<Long, TLRPC.User> found = new LinkedHashMap<>();
        if (service == null || account() == null) {
            return new ArrayList<>();
        }
        String address = CogramSignIn.parseAddress(query);
        if (address != null && !address.equals(account().getJid().asBareJid().toString())) {
            TLRPC.User user = user(ids.peerId(address));
            if (user != null) {
                found.put(user.id, user);
            }
        }
        String needle = query.trim().toLowerCase(Locale.ROOT);
        if (!needle.isEmpty()) {
            for (Contact contact : rosterContacts()) {
                String name = String.valueOf(contact.getDisplayName()).toLowerCase(Locale.ROOT);
                String jid = contact.getAddress().asBareJid().toString().toLowerCase(Locale.ROOT);
                if (name.contains(needle) || jid.contains(needle)) {
                    TLRPC.User user = contactUser(contact);
                    found.put(user.id, user);
                }
            }
        }
        return new ArrayList<>(found.values());
    }

    /** Resolves a full address, or a bare username when exactly one contact has it. */
    @Override
    public synchronized TLRPC.User resolve(String username) {
        if (service == null || account() == null) {
            return null;
        }
        String address = CogramSignIn.parseAddress(username);
        if (address != null) {
            return user(ids.peerId(address));
        }
        TLRPC.User match = null;
        for (Contact contact : rosterContacts()) {
            if (username.equalsIgnoreCase(contact.getAddress().getLocal())) {
                if (match != null) {
                    return null;
                }
                match = contactUser(contact);
            }
        }
        return match;
    }

    /** Adds the peer to the roster and asks to see their presence, accepting their own request if they sent one. */
    @Override
    public synchronized TLRPC.User addContact(long userId, String firstName, String lastName) {
        Contact contact = contact(userId);
        if (contact == null) {
            return null;
        }
        String name = ((firstName == null ? "" : firstName) + " " + (lastName == null ? "" : lastName)).trim();
        if (!name.isEmpty()) {
            contact.setServerName(name);
        }
        if (hasPendingRequest(contact)) {
            contact.resetOption(Contact.Options.PENDING_SUBSCRIPTION_REQUEST);
            account().getXmppConnection().getManager(PresenceManager.class).subscribed(contact.getAddress().asBareJid());
        }
        service.createContact(contact);
        return contactUser(contact);
    }

    @Override
    public synchronized void deleteContact(long userId) {
        Contact contact = contact(userId);
        if (contact != null) {
            service.deleteContactOnServer(contact);
        }
    }

    /** Blocking also turns down a pending contact request, as Telegram's block button does for strangers. */
    @Override
    public synchronized void setBlocked(long userId, boolean blocked) {
        Contact contact = contact(userId);
        if (contact == null) {
            return;
        }
        // Someone blocked can no longer read or follow our posts; unblocked, they may again.
        postsWork.execute(() -> {
            posts.setBlocked(userId, blocked);
            updateComments();
        });
        if (!blocked) {
            service.sendUnblockRequest(contact);
            return;
        }
        if (hasPendingRequest(contact)) {
            service.stopPresenceUpdatesTo(contact);
        }
        service.sendBlockRequest(contact, false, null);
    }

    /** Strangers and people asking to be added get Telegram's bar with "Add contact" and "Block". */
    @Override
    public synchronized TLRPC.PeerSettings peerSettings(long userId) {
        TLRPC.TL_peerSettings settings = new TLRPC.TL_peerSettings();
        Contact contact = userId == selfId ? null : contact(userId);
        if (contact != null && (!contact.showInContactList() || hasPendingRequest(contact))) {
            settings.add_contact = true;
            settings.block_contact = true;
            // Telegram decides whether to show the bar from the flags, which only serializing would set.
            settings.flags = TLObject.FLAG_1 | TLObject.FLAG_2;
        }
        return settings;
    }

    @Override
    public synchronized TLRPC.TL_upload_file photoFile(long photoId, long offset, int limit) {
        String avatar = avatarsByPhotoId.get(photoId);
        if (avatar == null) {
            return null;
        }
        File file = FileBackend.getAvatarFile(context, avatar);
        return file.exists() ? filePart(file, offset, limit) : null;
    }

    private synchronized Message findMessage(String uuid) {
        if (service == null || uuid == null) {
            return null;
        }
        for (Conversation conversation : chats()) {
            Message message = conversation.findMessageWithUuid(uuid);
            if (message != null) {
                return message;
            }
        }
        return null;
    }

    /** The chat files being fetched for Telegram, by media id; guarded by itself. */
    private final Map<Long, MediaFetch> fetches = new HashMap<>();
    // Follows the fetches, so no request holds a thread while its file downloads.
    private final java.util.concurrent.ScheduledExecutorService fetchWatch = Executors.newSingleThreadScheduledExecutor();

    /**
     * Serves part of a file in a chat. A file the engine does not have yet is fetched first, and the
     * answer follows once it is on the phone, while the gateway goes on serving other files.
     */
    @Override
    public TLObject mediaFile(long mediaId, long offset, int limit) {
        File encrypted = encryptedFiles.get(mediaId);
        if (encrypted != null && encrypted.exists()) {
            return filePart(encrypted, offset, limit);
        }
        final long asked = SystemClock.elapsedRealtime();
        // A post's picture or video is no message of the engine's: it is fetched from its link (see PostMedia).
        XmppIdMap.PostPart post = ids.postPart((int) (mediaId & 0xffffffffL));
        if (post != null) {
            Posts.Post kept = Posts.fromJson(post.row.body);
            if (kept == null || post.index >= kept.media.size()) {
                return null;
            }
            DeferredReply reply = new DeferredReply();
            servePost(mediaId, kept.media.get(post.index), offset, limit, reply, true);
            return reply;
        }
        // An older file, such as a story's that its chat does not show, may be only in the engine's database.
        int messageId = (int) (mediaId & 0xffffffffL);
        XmppConnectionService engine = service;
        Message message = engine == null ? null : engineMessage(messageId);
        if (message == null) {
            return null;
        }
        File file = engine.getFileBackend().getFile(message);
        UnlockTimings.took(UnlockTimings.LOOKUP, SystemClock.elapsedRealtime() - asked);
        if (file.exists() && !isDownloading(message)) {
            if (MediaCrypt.isEncrypted(file)) {
                encryptedFiles.put(mediaId, file);
            }
            return filePart(file, offset, limit);
        }
        if (!file.exists() && (message.hasFileOnRemoteHost() || linksToFile(message))
                && !MediaHosts.allows(HttpConnectionManager.linkOf(message))) {
            FileLog.d("cogram: media " + mediaId + " is on a server that is not ours");
            return null;
        }
        synchronized (fetches) {
            MediaFetch fetch = fetches.get(mediaId);
            if (fetch == null) {
                fetch = new MediaFetch(engine, mediaId, message);
                fetches.put(mediaId, fetch);
                fetchWatch.execute(fetch);
            }
            return fetch.add(offset, limit);
        }
    }

    /**
     * Answers with part of a post's file once it is here. The file is decrypted as it comes, so a video plays while it
     * loads; a part read just as the download finished is read {@code again} from the whole file.
     */
    private void servePost(long mediaId, Posts.Media media, long offset, int limit, DeferredReply reply, boolean again) {
        PostMedia.file(context, mediaId, media, offset, offset + limit, (file, bytes) -> {
            TLRPC.TL_upload_file part = bytes != null ? filePart(bytes, now()) : file == null ? null : filePart(file, offset, limit);
            if (part == null && file != null && again && !file.exists()) {
                servePost(mediaId, media, offset, limit, reply, false);
                return;
            }
            if (part == null && file != null) {
                PostMedia.unreadable(!file.getName().endsWith(".part"));
            }
            answerPart(reply, part);
        });
    }

    /** Hands Telegram a part of a file it asked for, or tells it there is none. */
    private static void answerPart(DeferredReply reply, TLRPC.TL_upload_file part) {
        if (part != null) {
            reply.complete(part, null);
            return;
        }
        TLRPC.TL_error error = new TLRPC.TL_error();
        error.code = 400;
        error.text = CogramGateway.ERROR_UNSUPPORTED;
        reply.complete(null, error);
    }

    /** A part of a file Telegram asked for while the file is being fetched. */
    private static final class PendingPart {
        final long offset;
        final int limit;
        final DeferredReply reply = new DeferredReply();

        PendingPart(long offset, int limit) {
            this.offset = offset;
            this.limit = limit;
        }
    }

    /**
     * A chat file the engine fetches because Telegram asked for it. Telegram asks for several parts at
     * once, which all wait for this one download, and it shows the engine's progress meanwhile.
     * It runs on fetchWatch alone, so only its parts need guarding.
     */
    private final class MediaFetch implements Runnable {
        private final XmppConnectionService engine;
        private final long mediaId;
        private final Message message;
        // Guarded by fetches.
        private final List<PendingPart> parts = new ArrayList<>();
        private boolean requested;
        private boolean mayStartAgain;
        private boolean started;
        private int lastStatus;
        private int lastProgress = -1;
        private long deadline;
        private String loadName;

        MediaFetch(XmppConnectionService engine, long mediaId, Message message) {
            this.engine = engine;
            this.mediaId = mediaId;
            this.message = message;
        }

        DeferredReply add(long offset, int limit) {
            PendingPart part = new PendingPart(offset, limit);
            parts.add(part);
            return part.reply;
        }

        @Override
        public void run() {
            try {
                step();
            } catch (RuntimeException e) {
                FileLog.e(e);
                finish(null);
            }
        }

        private void step() {
            File file = engine.getFileBackend().getFile(message);
            if (file.exists() && !isDownloading(message)) {
                finish(file);
                return;
            }
            Transferable transferable = message.getTransferable();
            if (!requested) {
                request(transferable);
            } else if (isDownloading(message)) {
                started = true;
            } else if (transferable == null || transferable.getStatus() == Transferable.STATUS_FAILED
                    || transferable.getStatus() == Transferable.STATUS_CANCELLED) {
                // The engine lets go of a download that failed.
                fail(transferable);
                return;
            } else if (mayStartAgain && transferable.getStatus() == Transferable.STATUS_OFFER) {
                // A file of unknown size is checked first, and the engine leaves one above the size it takes on
                // its own offered. The user asked for this one, so it comes now.
                mayStartAgain = false;
                started = false;
                transferable.start();
            } else if (started && isOffered(transferable)) {
                // Back to an offer once it had started: the download failed (the engine says so this way too).
                fail(transferable);
                return;
            }
            if (moved(message.getTransferable())) {
                deadline = System.currentTimeMillis() + DOWNLOAD_STALL_MS;
            } else if (System.currentTimeMillis() > deadline) {
                fail(message.getTransferable());
                return;
            }
            fetchWatch.schedule(this, DOWNLOAD_POLL_MS, TimeUnit.MILLISECONDS);
        }

        private void request(Transferable transferable) {
            // A file above the size the engine takes on its own waits, offered, for the user to ask for it; opening it
            // here is that ask. After a restart the offer is a placeholder that cannot start, and a new download takes
            // its place.
            boolean plainOffer = transferable != null && transferable.getStatus() == Transferable.STATUS_OFFER;
            boolean offerStarted = isOffered(transferable) && transferable.start();
            if (!offerStarted) {
                engine.getHttpConnectionManager().createNewDownloadConnection(message, true);
            }
            // An offer whose size is known downloads at once; any other download may stop at checking the size.
            mayStartAgain = !(offerStarted && plainOffer);
            requested = true;
            FileLog.d("cogram: fetching media " + mediaId + (offerStarted ? ", offered" : ""));
        }

        /** Whether the download moved on since the last look; a download that did shows its progress. */
        private boolean moved(Transferable transferable) {
            int status = transferable == null ? Transferable.STATUS_UNKNOWN : transferable.getStatus();
            int progress = transferable == null ? 0 : transferable.getProgress();
            if (status == lastStatus && progress == lastProgress) {
                return false;
            }
            lastStatus = status;
            lastProgress = progress;
            if (status == Transferable.STATUS_DOWNLOADING) {
                showProgress(transferable.getFileSize(), progress);
            }
            return true;
        }

        /**
         * Telegram learns of a file's progress as its parts arrive, and these parts only come once the whole
         * file is here, so the engine's progress is posted as Telegram posts its own.
         */
        private void showProgress(Long size, int percent) {
            if (size == null || size <= 0) {
                return;
            }
            if (loadName == null) {
                loadName = telegramName();
            }
            if (loadName.isEmpty()) {
                return;
            }
            long loaded = size * Math.min(100, Math.max(0, percent)) / 100;
            NotificationCenter.getInstance(UserConfig.selectedAccount).postNotificationNameOnUIThread(
                    NotificationCenter.fileLoadProgressChanged, loadName, loaded, (long) size);
        }

        /** The name Telegram knows the file by, which it shows a download's progress under. */
        private String telegramName() {
            TLRPC.MessageMedia media;
            synchronized (XmppBackend.this) {
                if (service == null) {
                    return "";
                }
                media = media(message, (int) (mediaId & 0xffffffffL), (int) (message.getTimeSent() / 1000));
            }
            return media.document == null ? "" : FileLoader.getAttachFileName(media.document);
        }

        private void fail(Transferable transferable) {
            FileLog.d("cogram: fetching media " + mediaId + " failed, status "
                    + (transferable == null ? "none" : Integer.toHexString(transferable.getStatus())));
            finish(null);
        }

        /** Answers every part waiting, from the file, or with an error when it could not be fetched. */
        private void finish(File file) {
            List<PendingPart> waiting;
            synchronized (fetches) {
                fetches.remove(mediaId);
                waiting = new ArrayList<>(parts);
            }
            for (PendingPart part : waiting) {
                answerPart(part.reply, file == null ? null : filePart(file, part.offset, part.limit));
            }
        }
    }

    /** Part of a file on this device, as Telegram's loaders ask for it. */
    private static TLRPC.TL_upload_file filePart(File file, long offset, int limit) {
        try {
            // Kept plain or encrypted (MediaVault): Telegram gets the plain bytes either way.
            return filePart(MediaVault.readRange(file, offset, limit), (int) (file.lastModified() / 1000));
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    private static TLRPC.TL_upload_file filePart(byte[] bytes, int mtime) {
        try {
            NativeByteBuffer buffer = new NativeByteBuffer(bytes.length);
            buffer.buffer.put(bytes);
            buffer.buffer.position(0);
            TLRPC.TL_upload_file result = new TLRPC.TL_upload_file();
            result.type = new TLRPC.TL_storage_fileUnknown();
            result.mtime = mtime;
            result.bytes = buffer;
            return result;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    /**
     * Sends a file Telegram uploaded through the engine's HTTP upload, encrypted with OMEMO when the
     * chat's text would be. Telegram gets the message at once, with the file it already holds.
     */
    @Override
    public synchronized TLObject sendFile(long userId, File file, String mime, List<TLRPC.DocumentAttribute> attributes, boolean photo, long randomId, String caption, String album) {
        PendingSend resumed = resumeSend(userId, randomId);
        if (resumed != null) {
            file.delete();
            return resumed.reply;
        }
        Conversation conversation = conversation(userId);
        if (conversation == null) {
            file.delete();
            return null;
        }
        Message message = new Message(conversation, "", Message.ENCRYPTION_NONE);
        message.setCounterpart(conversation.getNextCounterpart());
        message.setType(photo ? Message.TYPE_IMAGE : Message.TYPE_FILE);
        if (album != null) {
            // An album's files are attached (XEP-0367) to its first file, which takes the album's id as its own, so
            // the other side knows each file's album, the first one's included, the moment it comes.
            if (startedAlbums.add(album)) {
                message.setUuid(album);
            }
            message.attachTo = album;
            ids.putAlbumItem(message.getUuid(), album, "self");
        }
        int id = ids.messageId(message.getUuid(), message.getTimeSent());
        int date = (int) (message.getTimeSent() / 1000);
        // The caption goes out as its own text message attached to the file (XEP-0367) once the file is out, so it
        // never comes before its file; it is the file's text here from the start.
        String text = caption == null ? "" : caption.trim();
        if (!text.isEmpty()) {
            // Addressed as a text is (sendText), to the contact rather than to one of its devices.
            Message captionMessage = new Message(conversation, text, Message.ENCRYPTION_NONE);
            captionMessage.attachTo = message.getUuid();
            rememberCaption(captionMessage, message.getUuid(), "self", text);
            captionsAfter.put(randomId, captionMessage);
        }
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("cogram: sendFile " + message.getUuid() + " mime=" + mime + " size=" + file.length()
                    + " caption=" + (text.isEmpty() ? "none" : text.length() + " chars"));
        }
        // Read before the engine takes the file, since it deletes the upload once copied.
        TLRPC.MessageMedia media = sentMedia(id, date, file, mime, attributes, photo);
        storeSentMedia(id, media);
        snapshots.put(id, snapshot(message));
        boolean room = isRoom(conversation);
        long group = albumGroup(message);
        PendingSend send = track(message, randomId, () -> room ? roomSent(message, userId, randomId) : mediaSent(userId, id, date, media, randomId, text, group));
        whenEncryptionDecided(conversation, message, reason -> {
            file.delete();
            failSend(send, reason);
        }, () -> service.attachFile(message, Uri.fromFile(file), mime, file::delete, () -> failSend(send)));
        return send.reply;
    }

    /** The albums whose first file is out or going, so each later file is attached to it. */
    private final Set<String> startedAlbums = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Telegram's number for the album a file was sent in, or 0 for a file sent on its own. It is made from the
     * album and its sender, so a file someone else attaches to an album never joins it.
     */
    private long albumGroup(Message message) {
        String[] album = ids.albumOf(message.getUuid());
        if (album == null) {
            return 0;
        }
        long hash = 1125899906842597L;
        String key = album[1] + '\n' + album[0];
        for (int i = 0; i < key.length(); i++) {
            hash = 31 * hash + key.charAt(i);
        }
        return (hash & Long.MAX_VALUE) | 1;
    }

    /**
     * Telegram sends a picture it sent before by naming it instead of uploading it again; it goes out as a new copy
     * of the file this device already holds, as a forward does.
     */
    @Override
    public synchronized TLObject resendMedia(long userId, long mediaId, long randomId, String caption, String album) {
        PendingSend resumed = resumeSend(userId, randomId);
        if (resumed != null) {
            return resumed.reply;
        }
        Message original = service == null ? null : engineMessage((int) mediaId);
        if (original == null || !isMedia(original)) {
            FileLog.d("cogram: resend of media " + mediaId + " failed, " + (original == null ? "no such message" : "not a file"));
            return null;
        }
        File source = service.getFileBackend().getFile(original);
        if (!source.exists()) {
            FileLog.d("cogram: resend of media " + mediaId + " failed, its file is gone");
            return null;
        }
        File copy = new File(context.getCacheDir(), RESEND_COPY + original.getUuid() + "_" + Long.toHexString(randomId));
        try {
            copyFile(source, copy);
        } catch (Exception e) {
            FileLog.e(e);
            copy.delete();
            return null;
        }
        TLRPC.MessageMedia media = toTl(original, peerOf(original)).media;
        boolean photo = media instanceof TLRPC.TL_messageMediaPhoto;
        TLRPC.Document document = media instanceof TLRPC.TL_messageMediaDocument ? media.document : null;
        String mime = original.getMimeType();
        if (mime == null && document != null) {
            mime = document.mime_type;
        }
        if (mime == null || mime.isEmpty()) {
            mime = photo ? "image/jpeg" : "application/octet-stream";
        }
        List<TLRPC.DocumentAttribute> attributes = document != null ? document.attributes : new ArrayList<>();
        return sendFile(userId, copy, mime, attributes, photo, randomId, caption, album);
    }

    private static TLRPC.MessageMedia sentMedia(int messageId, int date, File file, String mime, List<TLRPC.DocumentAttribute> attributes, boolean photo) {
        long id = mediaId(messageId);
        TLRPC.MessageMedia media;
        if (photo) {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            TLRPC.TL_photo tlPhoto = new TLRPC.TL_photo();
            tlPhoto.id = id;
            tlPhoto.access_hash = id;
            tlPhoto.file_reference = new byte[0];
            tlPhoto.date = date;
            tlPhoto.dc_id = PHOTO_DC_ID;
            addPhotoSizes(tlPhoto, bounds.outWidth, bounds.outHeight, (int) file.length());
            TLRPC.TL_messageMediaPhoto photoMedia = new TLRPC.TL_messageMediaPhoto();
            photoMedia.photo = tlPhoto;
            photoMedia.flags = TLObject.FLAG_0;
            media = photoMedia;
        } else {
            TLRPC.TL_document document = new TLRPC.TL_document();
            document.id = id;
            document.access_hash = id;
            document.file_reference = new byte[0];
            document.date = date;
            document.mime_type = mime;
            document.size = file.length();
            document.dc_id = PHOTO_DC_ID;
            document.attributes.addAll(attributes);
            TLRPC.TL_messageMediaDocument documentMedia = new TLRPC.TL_messageMediaDocument();
            documentMedia.document = document;
            documentMedia.flags = TLObject.FLAG_0;
            media = documentMedia;
        }
        SerializedData data = serialize(media);
        return TLRPC.MessageMedia.TLdeserialize(data, data.readInt32(false), false);
    }

    @Override
    public synchronized TLRPC.UserFull fullUser(long userId) {
        TLRPC.TL_userFull full = new TLRPC.TL_userFull();
        full.id = userId;
        // Telegram saves these over what it loaded for the chat's bar, so they must be the same.
        full.settings = peerSettings(userId);
        full.notify_settings = new TLRPC.TL_peerNotifySettings();
        String avatar = avatarOf(userId);
        if (avatar != null && FileBackend.getAvatarFile(context, avatar).exists()) {
            full.profile_photo = photo(avatar);
            full.flags |= TLObject.FLAG_2;
        }
        // The profile's stories tab, shown once its owner keeps a story there.
        full.stories_pinned_available = !ids.storiesBefore(userId, true, 0, 1).isEmpty();
        personalChannel(full, userId);
        Contact contact = userId == selfId ? null : contact(userId);
        if (contact != null && calls != null) {
            // Telegram shows its call buttons only when the contact's client can answer.
            RtpCapability.Capability capability = XmppCalls.capability(contact);
            full.phone_calls_available = capability != RtpCapability.Capability.NONE;
            full.video_calls_available = capability == RtpCapability.Capability.VIDEO;
        }
        return full;
    }

    @Override
    public XmppCalls calls() {
        return calls;
    }

    @Override
    public synchronized List<TLRPC.Message> callHistory(int offsetId, int limit) {
        ArrayList<TLRPC.Message> history = new ArrayList<>();
        if (service == null) {
            return history;
        }
        for (Conversation conversation : chats()) {
            long peerId = peerId(conversation);
            List<Message> scanned = service.databaseBackend.getMessages(conversation, CALL_HISTORY_SCAN, -1);
            Map<String, Message> calls = callEntries(scanned);
            for (Message message : scanned) {
                if (message.getType() == Message.TYPE_RTP_SESSION && (!isLoggedCall(message) || isShownCall(message, calls))) {
                    TLRPC.Message call = toTl(message, peerId);
                    if (offsetId == 0 || call.id < offsetId) {
                        history.add(call);
                    }
                }
            }
        }
        Collections.sort(history, (a, b) -> Integer.compare(b.id, a.id));
        return history.size() > limit ? new ArrayList<>(history.subList(0, limit)) : history;
    }

    @Override
    public synchronized List<TLRPC.Photo> userPhotos(long userId) {
        ArrayList<TLRPC.Photo> photos = new ArrayList<>();
        String avatar = avatarOf(userId);
        if (avatar != null && FileBackend.getAvatarFile(context, avatar).exists()) {
            photos.add(photo(avatar));
        }
        return photos;
    }

    @Override
    public TLRPC.User updateName(String firstName, String lastName) {
        Account account;
        synchronized (this) {
            account = account();
        }
        if (account != null) {
            String name = ((firstName == null ? "" : firstName) + " " + (lastName == null ? "" : lastName)).trim();
            account.setDisplayName(name);
            service.databaseBackend.updateAccount(account);
            service.publishDisplayName(account);
        }
        return selfUser();
    }

    /** Publishes the photo as the account's avatar, and waits so Telegram receives the new photo. */
    @Override
    public TLRPC.Photo updatePhoto(byte[] image) {
        Account account;
        synchronized (this) {
            account = account();
        }
        if (account == null) {
            return null;
        }
        String previous = account.getAvatar();
        File file = new File(context.getCacheDir(), "cogram_profile_photo.jpg");
        boolean succeeded = false;
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(image);
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
        String avatar = null;
        try {
            // Published for those the user chose, on this device or another.
            syncPhotoPrivacy(account);
            try {
                account.getXmppConnection().getManager(AvatarManager.class)
                        .uploadAndPublish(Uri.fromFile(file), photoAccess(CogramGateway.photoPrivacy()))
                        .get(AVATAR_PUBLISH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                succeeded = true;
            } catch (ExecutionException | TimeoutException e) {
                FileLog.e("cogram: photo not published", e);
            }
            // The account takes the new avatar when the server echoes the publication back.
            for (int waited = 0; succeeded && waited < AVATAR_ECHO_WAIT_MS; waited += AVATAR_ECHO_POLL_MS) {
                avatar = account.getAvatar();
                if (avatar != null && !avatar.equals(previous)) {
                    break;
                }
                Thread.sleep(AVATAR_ECHO_POLL_MS);
            }
        } catch (InterruptedException e) {
            return null;
        } finally {
            file.delete();
        }
        if (!succeeded || avatar == null) {
            return null;
        }
        synchronized (this) {
            return photo(avatar);
        }
    }

    @Override
    public synchronized List<TLRPC.Dialog> dialogs() {
        ArrayList<TLRPC.Dialog> dialogs = new ArrayList<>();
        for (Conversation conversation : chats()) {
            List<Message> messages = loadedMessages(conversation);
            boolean room = isRoom(conversation);
            if (messages.isEmpty() && !room) {
                continue;
            }
            long peerId = peerId(conversation);
            int top = messages.isEmpty() ? roomCreatedMessage(conversation).id
                    : ids.messageId(messages.get(messages.size() - 1).getUuid(), messages.get(messages.size() - 1).getTimeSent());
            int readOutbox = room ? ids.roomReadMax(peerId) : 0;
            for (Message message : messages) {
                if (message.getStatus() == Message.STATUS_SEND_DISPLAYED) {
                    readOutbox = Math.max(readOutbox, ids.messageId(message.getUuid(), message.getTimeSent()));
                }
            }
            // Counted over what the chat shows, so story, vote and other hidden messages add no unread.
            Message firstUnread = null;
            int unread = 0;
            for (int i = messages.size() - 1; i >= 0; i--) {
                Message message = messages.get(i);
                if (message.isRead()) {
                    if (message.getType() == Message.TYPE_RTP_SESSION) {
                        continue;
                    }
                    break;
                }
                firstUnread = message;
                unread++;
            }
            TLRPC.TL_dialog dialog = new TLRPC.TL_dialog();
            dialog.id = room ? -peerId : peerId;
            dialog.peer = peerOf(peerId, room);
            if (room) {
                dialog.pts = channelPts(peerId);
                dialog.flags |= TLObject.FLAG_0;
            }
            dialog.top_message = top;
            dialog.read_inbox_max_id = firstUnread == null ? top : ids.messageId(firstUnread.getUuid(), firstUnread.getTimeSent()) - 1;
            dialog.read_outbox_max_id = readOutbox;
            dialog.unread_count = unread;
            dialog.notify_settings = new TLRPC.TL_peerNotifySettings();
            dialogs.add(dialog);
        }
        for (Contact contact : pendingRequestsWithoutChat()) {
            TLRPC.Message request = contactRequestMessage(contact);
            TLRPC.TL_dialog dialog = new TLRPC.TL_dialog();
            dialog.id = request.dialog_id;
            dialog.peer = peerUser(request.dialog_id);
            dialog.top_message = request.id;
            dialog.read_inbox_max_id = request.id - 1;
            dialog.unread_count = 1;
            dialog.notify_settings = new TLRPC.TL_peerNotifySettings();
            dialogs.add(dialog);
        }
        return dialogs;
    }

    /** People asking to be added who have not written yet, whose chat would otherwise not exist. */
    private List<Contact> pendingRequestsWithoutChat() {
        ArrayList<Contact> pending = new ArrayList<>();
        if (service == null) {
            return pending;
        }
        for (Contact contact : rosterContacts()) {
            if (!hasPendingRequest(contact)) {
                continue;
            }
            Conversation conversation = service.find(account(), contact.getAddress().asBareJid());
            if (conversation == null || loadedMessages(conversation).isEmpty()) {
                pending.add(contact);
            }
        }
        return pending;
    }

    @Override
    public synchronized List<TLRPC.Message> topMessages() {
        ArrayList<TLRPC.Message> tops = new ArrayList<>();
        for (Conversation conversation : chats()) {
            List<Message> messages = loadedMessages(conversation);
            if (!messages.isEmpty()) {
                tops.add(toTl(messages.get(messages.size() - 1), peerId(conversation)));
            } else if (isRoom(conversation)) {
                tops.add(roomCreatedMessage(conversation));
            }
        }
        for (Contact contact : pendingRequestsWithoutChat()) {
            tops.add(contactRequestMessage(contact));
        }
        return tops;
    }

    @Override
    public synchronized List<TLRPC.Message> history(long userId, int offsetId, int addOffset, int limit, int maxId, int minId) {
        ArrayList<TLRPC.Message> result = new ArrayList<>();
        Conversation conversation = conversation(userId);
        if (conversation == null) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("cogram: history has no chat for peer " + userId);
            }
            return result;
        }
        final long historyStarted = System.currentTimeMillis();
        try {
            return historyOf(conversation, userId, offsetId, addOffset, limit, maxId, minId, result);
        } finally {
            if (awaitingArchive.remove(userId)) {
                // The archive just fetched is old history, which Telegram reads through history
                // like this answer, never as new messages that ring and count as unread.
                ids.inTransaction(() -> {
                    for (Message message : loadedMessages(conversation)) {
                        if (ids.findMessage(message.getUuid()) == 0) {
                            snapshots.put(ids.messageId(message.getUuid(), message.getTimeSent()), snapshot(message));
                        }
                    }
                    return null;
                });
                scheduleSync();
            }
            UnlockTimings.took(UnlockTimings.HISTORY, System.currentTimeMillis() - historyStarted);
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("cogram: history inside backend took " + (System.currentTimeMillis() - historyStarted) + " ms");
            }
        }
    }

    private List<TLRPC.Message> historyOf(Conversation conversation, long userId, int offsetId, int addOffset, int limit, int maxId, int minId, ArrayList<TLRPC.Message> result) {
        boolean aroundOffset = addOffset < 0;
        long before = offsetId == 0 || aroundOffset ? -1 : ids.messageTime(offsetId) + 1;
        int scan = aroundOffset ? HISTORY_AROUND_LIMIT : limit * HISTORY_SCAN_FACTOR;
        ArrayList<TLRPC.Message> newestFirst = ids.inTransaction(() -> {
            ArrayList<TLRPC.Message> converted = new ArrayList<>();
            List<Message> scanned = service.databaseBackend.getMessages(conversation, scan, before);
            // Newest first, so a file comes before its marker here.
            rememberTimedMarkers(scanned);
            stories.note(scanned);
            Map<String, Message> calls = callEntries(scanned);
            for (Message message : scanned) {
                notePollChange(message);
            }
            for (Message message : scanned) {
                if (isShown(message) && !stories.isStoryPart(message) && (!isLoggedCall(message) || isShownCall(message, calls))) {
                    converted.add(toTl(message, userId));
                }
            }
            // Telegram pages through a history by id. The engine reads it by time, and an id taken
            // when a message was first seen can disagree with a time corrected later; ordering by id
            // keeps the pages free of gaps and repeats.
            Collections.sort(converted, (a, b) -> Integer.compare(b.id, a.id));
            return converted;
        });
        if (newestFirst.isEmpty() && isRoom(conversation)) {
            newestFirst.add(roomCreatedMessage(conversation));
        } else if (newestFirst.isEmpty() && hasPendingRequest(conversation.getContact())) {
            newestFirst.add(contactRequestMessage(conversation.getContact()));
        }
        int start = 0;
        if (offsetId != 0) {
            while (start < newestFirst.size() && newestFirst.get(start).id >= offsetId) {
                start++;
            }
            start = Math.max(0, start + addOffset);
        }
        for (int a = start; a < newestFirst.size() && result.size() < limit; a++) {
            TLRPC.Message message = newestFirst.get(a);
            if ((maxId == 0 || message.id <= maxId) && message.id > minId) {
                result.add(message);
            }
        }
        return result;
    }

    /**
     * A reply goes out the way Conversations writes one, with the replied text quoted above, which
     * every XMPP client shows and which turns back into Telegram's reply header here.
     */
    @Override
    public synchronized TLObject sendText(long userId, String text, int replyToId, long randomId) {
        return sendText(userId, text, replyToId, null, randomId);
    }

    /**
     * A reply to a contact's story: their chat shows it with the story above, as Telegram does. The story is named
     * only inside OMEMO and only to someone whose devices all read it; otherwise the text goes alone.
     */
    @Override
    public synchronized TLObject sendStoryReply(long userId, String text, int storyId, long randomId) {
        Conversation conversation = conversation(userId);
        Contact contact = conversation == null || isRoom(conversation) ? null : conversation.getContact();
        List<XmppIdMap.StoryRow> rows = contact == null || userId == selfId ? new ArrayList<>()
                : ids.storiesById(userId, java.util.Collections.singletonList(storyId));
        String line = !rows.isEmpty() && announcedEverywhere(contact, Stories.FEATURE, PREFERENCE_STORIES_PEER)
                ? Stories.replyLine(rows.get(0).story) : null;
        if (line == null && contact != null) {
            CogramGateway.showStoryReplyPlain();
        }
        return sendText(userId, text, 0, line, randomId);
    }

    private TLObject sendText(long userId, String text, int replyToId, String storyLine, long randomId) {
        PendingSend resumed = resumeSend(userId, randomId);
        if (resumed != null) {
            return resumed.reply;
        }
        Conversation conversation = conversation(userId);
        if (conversation == null) {
            return null;
        }
        Message replied = replyToId == 0 ? null : engineMessage(replyToId);
        String body = text;
        if (replied != null && replied.getType() == Message.TYPE_TEXT && shownText(replied) != null) {
            StringBuilder quoted = new StringBuilder();
            for (String line : shownText(replied).split("\n")) {
                quoted.append("> ").append(line).append('\n');
            }
            body = quoted + text;
        }
        Message message = new Message(conversation, body, Message.ENCRYPTION_NONE);
        int id = ids.messageId(message.getUuid(), message.getTimeSent());
        int date = (int) (message.getTimeSent() / 1000);
        boolean room = isRoom(conversation);
        PendingSend send = track(message, randomId, () -> room ? roomSent(message, userId, randomId) : textSent(id, date, text));
        whenEncryptionDecided(conversation, message, reason -> failSend(send, reason), () -> {
            if (storyLine != null && message.getEncryption() == Message.ENCRYPTION_AXOLOTL) {
                message.setBody(storyLine + message.getBody());
            }
            service.sendMessage(message);
        });
        return send.reply;
    }

    /** The engine's message behind a Telegram id, from memory or else the engine's database. */
    private Message engineMessage(int id) {
        String uuid = ids.messageUuid(id);
        return uuid == null ? null : messageWithUuid(uuid);
    }

    private Message messageWithUuid(String uuid) {
        Message message = findMessage(uuid);
        if (message != null || service == null) {
            return message;
        }
        // The chat a message was last found in is asked first: a file is read in many parts, each asking again.
        Conversation known = storedIn.get(uuid);
        message = known == null ? null : storedMessage(known, uuid);
        if (message != null) {
            return message;
        }
        for (Conversation conversation : chats()) {
            message = storedMessage(conversation, uuid);
            if (message != null) {
                storedIn.put(uuid, conversation);
                return message;
            }
        }
        return null;
    }

    private Message storedMessage(Conversation conversation, String uuid) {
        Message message = service.databaseBackend.getMessageWithUuidOrRemoteId(conversation, uuid);
        return message != null && uuid.equals(message.getUuid()) ? message : null;
    }

    private long peerOf(Message message) {
        return ids.peerId(message.getConversation().getAddress().asBareJid().toString());
    }

    // Posts (see Posts, XmppPosts): the feed and each person's own posts, answered as Telegram's requests for channels.

    private static final String PREFERENCE_POSTS_PTS = "posts_pts_";
    private static final String PREFERENCE_POSTS_PRIVATE = "posts_private";
    // The contacts we stopped following, by address, whom following contacts at once leaves alone.
    private static final String PREFERENCE_POSTS_UNFOLLOWED = "posts_unfollowed";
    private static final String PREFERENCE_POSTS_DECLINED = "posts_declined";
    // Our followers and those asking to follow our private account, as the server last said; fetched again whenever
    // Telegram asks for our channel's info.
    private volatile List<Long> followers = new ArrayList<>();
    private volatile List<Long> followRequests = new ArrayList<>();
    private final ExecutorService postsWork = Executors.newSingleThreadExecutor();
    // What the screen waits for (comments, older posts), apart from posts' longer work such as uploads.
    private final ExecutorService readsWork = Executors.newSingleThreadExecutor();
    // The posts whose comments the server sends us as they are written (see watchComments), oldest first.
    private static final String PREFERENCE_WATCHED = "posts_watched";
    private static final int MAX_WATCHED = 100;
    private static final int OLDER_ROUNDS = 5;
    private static final int SEARCH_SCAN = 2000;
    // When each person's posts were last fetched for their profile, so opening it often fetches them once.
    private final Map<Long, Long> postsFetched = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long POSTS_FETCH_MS = 5 * 60 * 1000;
    private static final long FEED_WAIT_MS = 6 * 1000;
    // When the feed was last fetched whole, and how long that does before the next quiet look does it again.
    private static final String PREFERENCE_POSTS_FETCHED = "posts_fetched_at";
    private static final long FEED_FETCH_MS = 60 * 60 * 1000;

    // Whether the comments of our posts still have to be brought in line with who may read the posts, and whom they
    // were last opened to: COMMENTS_OPEN, COMMENTS_FOLLOWERS, or nothing while some still differ.
    private static final String PREFERENCE_COMMENTS_BEHIND = "posts_comments_behind";
    private static final String PREFERENCE_COMMENTS_ACCESS = "posts_comments_access";
    private static final String COMMENTS_OPEN = "open";
    private static final String COMMENTS_FOLLOWERS = "followers";
    // Apart from posts' other work: it takes several requests for each of our posts.
    private final ExecutorService commentsWork = Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicInteger commentsChanges = new java.util.concurrent.atomic.AtomicInteger();

    /** Who may read our posts changed, so who may read their comments has to follow. */
    private void updateComments() {
        commentsChanges.incrementAndGet();
        preferences.edit().putBoolean(PREFERENCE_COMMENTS_BEHIND, true).apply();
        commentsWork.execute(this::updateCommentsNow);
    }

    /** Also run at each connection, for what was left undone and for posts of versions that kept all comments open. */
    private void updateCommentsNow() {
        int change = commentsChanges.get();
        String applied = preferences.getString(PREFERENCE_COMMENTS_ACCESS, COMMENTS_OPEN);
        String wanted = posts.privateAccount ? COMMENTS_FOLLOWERS : COMMENTS_OPEN;
        boolean reconfigure = !wanted.equals(applied);
        if (!reconfigure && !preferences.getBoolean(PREFERENCE_COMMENTS_BEHIND, true)) {
            return;
        }
        boolean done;
        try {
            done = !reconfigure && !preferences.contains(PREFERENCE_COMMENTS_BEHIND) && posts.openToAll();
            if (!done) {
                if (reconfigure) {
                    preferences.edit().putString(PREFERENCE_COMMENTS_ACCESS, "").apply();
                }
                done = posts.updateComments(reconfigure);
            }
        } catch (RuntimeException e) {
            FileLog.e("cogram: comments not updated", e);
            return;
        }
        if (done) {
            SharedPreferences.Editor editor = preferences.edit().putString(PREFERENCE_COMMENTS_ACCESS, wanted);
            if (change == commentsChanges.get()) {
                editor.putBoolean(PREFERENCE_COMMENTS_BEHIND, false);
            }
            editor.apply();
        }
    }

    @Override
    public TLObject posts(TLObject request) {
        if (isDiscussionRequest(request)) {
            synchronized (this) {
                return service == null ? null : discussion(request);
            }
        }
        long channelId = postsChannelOf(request);
        if (channelId == 0) {
            return null;
        }
        synchronized (this) {
            if (service == null) {
                return null;
            }
            long owner = Posts.ownerOf(channelId);
            if (request instanceof TLRPC.TL_messages_getHistory) {
                return postsHistory(channelId, owner, (TLRPC.TL_messages_getHistory) request);
            } else if (request instanceof TLRPC.TL_channels_getFullChannel) {
                return postsFull(channelId, owner);
            } else if (request instanceof TLRPC.TL_channels_getMessages) {
                return postsMessages(channelId, ((TLRPC.TL_channels_getMessages) request).id);
            } else if (request instanceof TLRPC.TL_updates_getChannelDifference) {
                TLRPC.TL_updates_channelDifferenceEmpty empty = new TLRPC.TL_updates_channelDifferenceEmpty();
                empty.pts = postsPts(channelId);
                empty.flags = TLObject.FLAG_0;
                empty.isFinal = true;
                return empty;
            } else if (request instanceof TLRPC.TL_channels_readHistory) {
                return new TLRPC.TL_boolTrue();
            } else if (request instanceof TLRPC.TL_channels_joinChannel || request instanceof TLRPC.TL_channels_leaveChannel) {
                return follow(channelId, owner, request instanceof TLRPC.TL_channels_joinChannel);
            } else if (owner == selfId && request instanceof TLRPC.TL_channels_toggleJoinRequest) {
                return setPrivate(channelId, ((TLRPC.TL_channels_toggleJoinRequest) request).enabled);
            } else if (owner == selfId && request instanceof TLRPC.TL_messages_getChatInviteImporters) {
                boolean requested = ((TLRPC.TL_messages_getChatInviteImporters) request).requested;
                // As the server says now: the lists change while no screen shows them.
                DeferredReply reply = new DeferredReply();
                postsWork.execute(() -> {
                    List<Long> people = posts.followers(requested);
                    synchronized (XmppBackend.this) {
                        if (people != null && requested) {
                            followRequests = people;
                        } else if (people != null) {
                            followers = people;
                        }
                        reply.complete(importers(requested), null);
                    }
                });
                return reply;
            } else if (owner == selfId && request instanceof TLRPC.TL_channels_getParticipants) {
                return subscribers();
            } else if (owner == 0 && request instanceof TLRPC.TL_channels_getParticipants) {
                return following();
            } else if (owner == selfId && request instanceof TLRPC.TL_channels_editBanned) {
                TLRPC.InputPeer follower = ((TLRPC.TL_channels_editBanned) request).participant;
                return removeFollower(channelId, follower == null ? 0 : follower.user_id);
            } else if (owner == selfId && request instanceof TLRPC.TL_messages_hideChatJoinRequest) {
                TLRPC.TL_messages_hideChatJoinRequest hide = (TLRPC.TL_messages_hideChatJoinRequest) request;
                return answerRequests(channelId, java.util.Collections.singletonList(hide.user_id.user_id), hide.approved);
            } else if (owner == selfId && request instanceof TLRPC.TL_messages_hideAllChatJoinRequests) {
                return answerRequests(channelId, followRequests, ((TLRPC.TL_messages_hideAllChatJoinRequests) request).approved);
            } else if (request instanceof TLRPC.TL_channels_deleteMessages) {
                return deletePosts(channelId, ((TLRPC.TL_channels_deleteMessages) request).id);
            } else if (request instanceof TLRPC.TL_messages_search) {
                return postsSearch(channelId, owner, (TLRPC.TL_messages_search) request);
            } else if (request instanceof TLRPC.TL_messages_getSearchCounters) {
                return postsCounters(owner, ((TLRPC.TL_messages_getSearchCounters) request).filters);
            } else if (request instanceof TLRPC.TL_channels_getChannels) {
                TLRPC.TL_messages_chats chats = new TLRPC.TL_messages_chats();
                chats.chats.addAll(roomChats());
                for (TLRPC.InputChannel channel : ((TLRPC.TL_channels_getChannels) request).id) {
                    if (channel != null && Posts.ownerOf(channel.channel_id) >= 0) {
                        chats.chats.add(postsChat(channel.channel_id));
                    }
                }
                return chats;
            }
            return null;
        }
    }

    // Comments (see XmppPosts#fetchComments): each post's comments are a thread of one discussion group, as Telegram
    // shows a channel post's comments. The thread's id is the post's own message id.

    /** Answers Telegram's requests about comments: a post's thread, its comments, and deleting them. */
    private TLObject discussion(TLObject request) {
        if (request instanceof TLRPC.TL_messages_getDiscussionMessage) {
            TLRPC.TL_messages_getDiscussionMessage get = (TLRPC.TL_messages_getDiscussionMessage) request;
            return discussionMessage(get.peer.channel_id, get.msg_id);
        } else if (request instanceof TLRPC.TL_messages_getReplies) {
            return replies((TLRPC.TL_messages_getReplies) request);
        } else if (request instanceof TLRPC.TL_channels_deleteMessages) {
            return deleteComments(((TLRPC.TL_channels_deleteMessages) request).id);
        } else if (request instanceof TLRPC.TL_channels_getFullChannel) {
            TLRPC.TL_channelFull full = new TLRPC.TL_channelFull();
            full.id = Posts.DISCUSSION_ID;
            full.about = "";
            full.chat_photo = new TLRPC.TL_photoEmpty();
            full.notify_settings = new TLRPC.TL_peerNotifySettings();
            full.pts = postsPts(Posts.DISCUSSION_ID);
            full.available_reactions = new TLRPC.TL_chatReactionsNone();
            full.flags = TLObject.FLAG_30;
            TLRPC.TL_messages_chatFull result = new TLRPC.TL_messages_chatFull();
            result.full_chat = full;
            result.chats.add(Posts.discussionChat());
            return result;
        } else if (request instanceof TLRPC.TL_messages_getHistory) {
            // The group is seen only through its threads.
            TLRPC.TL_messages_channelMessages empty = new TLRPC.TL_messages_channelMessages();
            empty.pts = postsPts(Posts.DISCUSSION_ID);
            empty.chats.add(Posts.discussionChat());
            return empty;
        } else if (request instanceof TLRPC.TL_messages_readDiscussion || request instanceof TLRPC.TL_channels_readHistory) {
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TLRPC.TL_updates_getChannelDifference) {
            TLRPC.TL_updates_channelDifferenceEmpty empty = new TLRPC.TL_updates_channelDifferenceEmpty();
            empty.pts = postsPts(Posts.DISCUSSION_ID);
            empty.flags = TLObject.FLAG_0;
            empty.isFinal = true;
            return empty;
        }
        return null;
    }

    /** Whether a request is about comments: the discussion group, or a post's thread asked of its channel. */
    private static boolean isDiscussionRequest(TLObject request) {
        if (request instanceof TLRPC.TL_messages_getDiscussionMessage) {
            TLRPC.InputPeer peer = ((TLRPC.TL_messages_getDiscussionMessage) request).peer;
            return peer instanceof TLRPC.TL_inputPeerChannel && Posts.ownerOf(peer.channel_id) >= 0;
        } else if (request instanceof TLRPC.TL_messages_readDiscussion) {
            TLRPC.InputPeer peer = ((TLRPC.TL_messages_readDiscussion) request).peer;
            return peer instanceof TLRPC.TL_inputPeerChannel && (Posts.ownerOf(peer.channel_id) >= 0 || peer.channel_id == Posts.DISCUSSION_ID);
        } else if (request instanceof TLRPC.TL_messages_getReplies) {
            return isDiscussion(((TLRPC.TL_messages_getReplies) request).peer);
        } else if (request instanceof TLRPC.TL_messages_getHistory) {
            return isDiscussion(((TLRPC.TL_messages_getHistory) request).peer);
        } else if (request instanceof TLRPC.TL_channels_deleteMessages) {
            return channelId(((TLRPC.TL_channels_deleteMessages) request).channel) == Posts.DISCUSSION_ID;
        } else if (request instanceof TLRPC.TL_channels_getFullChannel) {
            return channelId(((TLRPC.TL_channels_getFullChannel) request).channel) == Posts.DISCUSSION_ID;
        } else if (request instanceof TLRPC.TL_channels_readHistory) {
            return channelId(((TLRPC.TL_channels_readHistory) request).channel) == Posts.DISCUSSION_ID;
        } else if (request instanceof TLRPC.TL_updates_getChannelDifference) {
            return channelId(((TLRPC.TL_updates_getChannelDifference) request).channel) == Posts.DISCUSSION_ID;
        }
        return false;
    }

    private static boolean isDiscussion(TLRPC.InputPeer peer) {
        return peer instanceof TLRPC.TL_inputPeerChannel && peer.channel_id == Posts.DISCUSSION_ID;
    }

    /**
     * A post's thread: its first picture, with the caption, as the discussion group's message the thread starts at.
     * The comments are fetched first, so the thread opens with them.
     */
    private TLObject discussionMessage(long channelId, int messageId) {
        XmppIdMap.PostPart part = ids.postPart(messageId);
        Posts.Post post = part == null ? null : Posts.fromJson(part.row.body);
        DeferredReply reply = new DeferredReply();
        if (post == null || !post.comments) {
            reply.complete(null, roomError("MSG_ID_INVALID"));
            return reply;
        }
        XmppIdMap.PostRow row = part.row;
        // The thread opens at once with the comments kept here; the server's come after, as new comments do.
        refreshComments(row);
        TLRPC.TL_messages_discussionMessage result = new TLRPC.TL_messages_discussionMessage();
        List<TLRPC.Message> messages = postMessages(row, Posts.DISCUSSION_ID);
        // The first picture, with the caption, whose id is the post's and so the thread's.
        TLRPC.Message start = messages.get(messages.size() - 1);
        TLRPC.TL_messageFwdHeader from = new TLRPC.TL_messageFwdHeader();
        TLRPC.TL_peerChannel channel = new TLRPC.TL_peerChannel();
        channel.channel_id = channelId;
        from.from_id = channel;
        from.channel_post = row.id;
        from.date = start.date;
        from.saved_from_peer = channel;
        from.saved_from_msg_id = row.id;
        from.flags = TLObject.FLAG_0 | TLObject.FLAG_2 | TLObject.FLAG_4;
        start.fwd_from = from;
        start.flags |= TLObject.FLAG_2;
        result.messages.add(start);
        List<XmppIdMap.CommentRow> comments = ids.comments(row.owner, row.item);
        int newest = comments.isEmpty() ? 0 : comments.get(comments.size() - 1).id;
        result.max_id = newest;
        result.read_inbox_max_id = newest;
        result.read_outbox_max_id = newest;
        result.flags = TLObject.FLAG_0 | TLObject.FLAG_1 | TLObject.FLAG_2;
        result.chats.add(Posts.discussionChat());
        result.chats.add(postsChat(channelId));
        List<TLRPC.Message> all = new ArrayList<>(result.messages);
        all.addAll(commentMessages(row, comments));
        addAuthors(result.users, all);
        reply.complete(result, null);
        return reply;
    }

    /**
     * Fetches a post's comments from the server, on a thread of their own so they never wait behind an upload, and
     * has Telegram show those that are new here (see commentUpdates).
     */
    private void refreshComments(XmppIdMap.PostRow row) {
        watchComments(row.item);
        readsWork.execute(() -> {
            Set<Integer> known = new java.util.HashSet<>();
            for (XmppIdMap.CommentRow comment : ids.comments(row.owner, row.item)) {
                known.add(comment.id);
            }
            if (!posts.fetchComments(row.owner, row.item)) {
                return;
            }
            List<XmppIdMap.CommentRow> fresh = new ArrayList<>();
            for (XmppIdMap.CommentRow comment : ids.comments(row.owner, row.item)) {
                if (!known.contains(comment.id)) {
                    fresh.add(comment);
                }
            }
            if (fresh.isEmpty()) {
                return;
            }
            posts.commentsArrived.addAll(fresh);
            scheduleSync();
        });
    }

    /**
     * Has the server send us a post's comments as they are written: a post of ours, one we commented on or opened
     * the comments of. The newest {@link #MAX_WATCHED} are kept; the oldest is let go past that.
     */
    private void watchComments(String item) {
        readsWork.execute(() -> {
            List<String> watched = new ArrayList<>(java.util.Arrays.asList(preferences.getString(PREFERENCE_WATCHED, "").split(",")));
            watched.remove("");
            boolean known = watched.remove(item);
            if (!known && !posts.watchComments(item, true)) {
                return;
            }
            watched.add(item);
            while (watched.size() > MAX_WATCHED) {
                posts.watchComments(watched.remove(0), false);
            }
            preferences.edit().putString(PREFERENCE_WATCHED, TextUtils.join(",", watched)).apply();
        });
    }

    /** Telegram's updates for comments fetched since the last sync, so an open thread shows them; null when none. */
    private TLRPC.Updates commentUpdates() {
        if (posts.commentsArrived.isEmpty() && posts.commentsGone.isEmpty()) {
            return null;
        }
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.date = now();
        int pts = postsPts(Posts.DISCUSSION_ID);
        List<TLRPC.Message> shown = new ArrayList<>();
        for (XmppIdMap.CommentRow comment = posts.commentsArrived.poll(); comment != null; comment = posts.commentsArrived.poll()) {
            XmppIdMap.PostRow row = ids.post(comment.owner, comment.item);
            if (row == null) {
                continue;
            }
            TLRPC.Message message = commentMessages(row, java.util.Collections.singletonList(comment)).get(0);
            TL_update.TL_updateNewChannelMessage update = new TL_update.TL_updateNewChannelMessage();
            update.message = message;
            update.pts = ++pts;
            update.pts_count = 1;
            updates.updates.add(update);
            shown.add(message);
        }
        TL_update.TL_updateDeleteChannelMessages gone = new TL_update.TL_updateDeleteChannelMessages();
        gone.channel_id = Posts.DISCUSSION_ID;
        for (Integer id = posts.commentsGone.poll(); id != null; id = posts.commentsGone.poll()) {
            gone.messages.add(id);
        }
        if (!gone.messages.isEmpty()) {
            gone.pts = pts += gone.messages.size();
            gone.pts_count = gone.messages.size();
            updates.updates.add(gone);
        }
        savePostsPts(Posts.DISCUSSION_ID, pts);
        updates.chats.add(Posts.discussionChat());
        addAuthors(updates.users, shown);
        return updates;
    }

    /** A thread's comments, as Telegram pages them: below an id, or around it with a negative add_offset. */
    private TLRPC.TL_messages_channelMessages replies(TLRPC.TL_messages_getReplies request) {
        TLRPC.TL_messages_channelMessages result = new TLRPC.TL_messages_channelMessages();
        result.pts = postsPts(Posts.DISCUSSION_ID);
        result.chats.add(Posts.discussionChat());
        XmppIdMap.PostPart part = ids.postPart(request.msg_id);
        if (part == null) {
            return result;
        }
        List<TLRPC.Message> newestFirst = commentMessages(part.row, ids.comments(part.row.owner, part.row.item));
        java.util.Collections.reverse(newestFirst);
        int start = 0;
        while (request.offset_id != 0 && start < newestFirst.size() && newestFirst.get(start).id >= request.offset_id) {
            start++;
        }
        start = Math.max(0, start + request.add_offset);
        int end = Math.min(newestFirst.size(), start + Math.max(1, Math.min(request.limit, 100)));
        for (int i = start; i < end; i++) {
            TLRPC.Message message = newestFirst.get(i);
            if ((request.max_id == 0 || message.id < request.max_id) && message.id > request.min_id) {
                result.messages.add(message);
            }
        }
        result.count = newestFirst.size();
        addAuthors(result.users, result.messages);
        return result;
    }

    /** A post's comments as messages of its thread, oldest first. */
    private List<TLRPC.Message> commentMessages(XmppIdMap.PostRow row, List<XmppIdMap.CommentRow> comments) {
        ArrayList<TLRPC.Message> messages = new ArrayList<>();
        for (XmppIdMap.CommentRow comment : comments) {
            TLRPC.TL_message tl = new TLRPC.TL_message();
            tl.id = comment.id;
            TLRPC.TL_peerChannel group = new TLRPC.TL_peerChannel();
            group.channel_id = Posts.DISCUSSION_ID;
            tl.peer_id = group;
            tl.dialog_id = -Posts.DISCUSSION_ID;
            tl.from_id = peerUser(comment.author);
            tl.out = comment.author == selfId;
            tl.date = comment.published;
            tl.message = comment.body;
            tl.media = new TLRPC.TL_messageMediaEmpty();
            TLRPC.TL_messageReplyHeader header = new TLRPC.TL_messageReplyHeader();
            header.reply_to_msg_id = row.id;
            header.flags |= TLObject.FLAG_4;
            tl.reply_to = header;
            tl.flags = TLObject.FLAG_8 | TLObject.FLAG_3;
            messages.add(tl);
        }
        return messages;
    }

    /** What a post shows of its comments: how many, so Telegram puts its Comments button under it. */
    private TLRPC.TL_messageReplies postReplies(XmppIdMap.PostRow row) {
        List<XmppIdMap.CommentRow> comments = ids.comments(row.owner, row.item);
        TLRPC.TL_messageReplies replies = new TLRPC.TL_messageReplies();
        replies.comments = true;
        replies.replies = comments.size();
        replies.replies_pts = postsPts(Posts.DISCUSSION_ID);
        replies.channel_id = Posts.DISCUSSION_ID;
        if (!comments.isEmpty()) {
            replies.max_id = comments.get(comments.size() - 1).id;
            replies.read_max_id = replies.max_id;
            replies.flags |= TLObject.FLAG_2 | TLObject.FLAG_3;
        }
        return replies;
    }

    /** Writes a comment of ours in a post's thread; answers once the server took it. */
    @Override
    public synchronized TLObject sendComment(int threadId, String text, long randomId) {
        XmppIdMap.PostPart part = ids.postPart(threadId);
        DeferredReply reply = new DeferredReply();
        if (part == null || service == null) {
            reply.complete(null, roomError("MSG_ID_INVALID"));
            return reply;
        }
        XmppIdMap.PostRow row = part.row;
        watchComments(row.item);
        readsWork.execute(() -> {
            XmppIdMap.CommentRow comment = posts.comment(row.owner, row.item, text);
            synchronized (XmppBackend.this) {
                if (comment == null) {
                    reply.complete(null, roomError(ERROR_SEND_FAILED));
                    return;
                }
                TLRPC.Message message = commentMessages(row, java.util.Collections.singletonList(comment)).get(0);
                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                updates.date = now();
                TL_update.TL_updateMessageID sentId = new TL_update.TL_updateMessageID();
                sentId.id = message.id;
                sentId.random_id = randomId;
                updates.updates.add(sentId);
                TL_update.TL_updateNewChannelMessage sent = new TL_update.TL_updateNewChannelMessage();
                sent.message = message;
                int pts = postsPts(Posts.DISCUSSION_ID) + 1;
                savePostsPts(Posts.DISCUSSION_ID, pts);
                sent.pts = pts;
                sent.pts_count = 1;
                updates.updates.add(sent);
                updates.chats.add(Posts.discussionChat());
                addAuthors(updates.users, java.util.Collections.singletonList(message));
                reply.complete(updates, null);
            }
        });
        return reply;
    }

    /** Deletes comments: ours, and any on a post of ours. Answers once the server took them. */
    private TLObject deleteComments(List<Integer> messageIds) {
        List<XmppIdMap.CommentRow> comments = new ArrayList<>();
        for (int id : messageIds) {
            XmppIdMap.CommentRow comment = ids.commentById(id);
            if (comment != null && (comment.author == selfId || comment.owner == selfId)) {
                comments.add(comment);
            }
        }
        DeferredReply reply = new DeferredReply();
        postsWork.execute(() -> {
            TLRPC.TL_messages_affectedMessages affected = new TLRPC.TL_messages_affectedMessages();
            for (XmppIdMap.CommentRow comment : comments) {
                posts.deleteComment(comment);
            }
            synchronized (XmppBackend.this) {
                affected.pts = postsPts(Posts.DISCUSSION_ID);
                affected.pts_count = 0;
                reply.complete(affected, null);
            }
        });
        return reply;
    }

    /** The posts channel a request is about, or 0 when it is about none. */
    private static long postsChannelOf(TLObject request) {
        long channelId = 0;
        if (request instanceof TLRPC.TL_messages_getHistory) {
            channelId = channelId(((TLRPC.TL_messages_getHistory) request).peer);
        } else if (request instanceof TLRPC.TL_channels_getFullChannel) {
            channelId = channelId(((TLRPC.TL_channels_getFullChannel) request).channel);
        } else if (request instanceof TLRPC.TL_channels_getMessages) {
            channelId = channelId(((TLRPC.TL_channels_getMessages) request).channel);
        } else if (request instanceof TLRPC.TL_updates_getChannelDifference) {
            channelId = channelId(((TLRPC.TL_updates_getChannelDifference) request).channel);
        } else if (request instanceof TLRPC.TL_channels_readHistory) {
            channelId = channelId(((TLRPC.TL_channels_readHistory) request).channel);
        } else if (request instanceof TLRPC.TL_channels_joinChannel) {
            channelId = channelId(((TLRPC.TL_channels_joinChannel) request).channel);
        } else if (request instanceof TLRPC.TL_channels_leaveChannel) {
            channelId = channelId(((TLRPC.TL_channels_leaveChannel) request).channel);
        } else if (request instanceof TLRPC.TL_messages_search) {
            channelId = channelId(((TLRPC.TL_messages_search) request).peer);
        } else if (request instanceof TLRPC.TL_messages_getSearchCounters) {
            channelId = channelId(((TLRPC.TL_messages_getSearchCounters) request).peer);
        } else if (request instanceof TLRPC.TL_channels_toggleJoinRequest) {
            channelId = channelId(((TLRPC.TL_channels_toggleJoinRequest) request).channel);
        } else if (request instanceof TLRPC.TL_channels_getParticipants) {
            channelId = channelId(((TLRPC.TL_channels_getParticipants) request).channel);
        } else if (request instanceof TLRPC.TL_messages_getChatInviteImporters) {
            channelId = channelId(((TLRPC.TL_messages_getChatInviteImporters) request).peer);
        } else if (request instanceof TLRPC.TL_messages_hideChatJoinRequest) {
            channelId = channelId(((TLRPC.TL_messages_hideChatJoinRequest) request).peer);
        } else if (request instanceof TLRPC.TL_messages_hideAllChatJoinRequests) {
            channelId = channelId(((TLRPC.TL_messages_hideAllChatJoinRequests) request).peer);
        } else if (request instanceof TLRPC.TL_channels_deleteMessages) {
            channelId = channelId(((TLRPC.TL_channels_deleteMessages) request).channel);
        } else if (request instanceof TLRPC.TL_channels_editBanned) {
            channelId = channelId(((TLRPC.TL_channels_editBanned) request).channel);
        } else if (request instanceof TLRPC.TL_channels_getChannels) {
            for (TLRPC.InputChannel channel : ((TLRPC.TL_channels_getChannels) request).id) {
                if (Posts.ownerOf(channelId(channel)) >= 0) {
                    return channelId(channel);
                }
            }
        }
        return Posts.ownerOf(channelId) >= 0 ? channelId : 0;
    }

    private static long channelId(TLRPC.InputChannel channel) {
        return channel == null ? 0 : channel.channel_id;
    }

    private static long channelId(TLRPC.InputPeer peer) {
        return peer instanceof TLRPC.TL_inputPeerChannel ? peer.channel_id : 0;
    }

    /** A posts channel: the feed, or a person's own posts, named after them; ours is where we post. */
    private TLRPC.TL_channel postsChat(long channelId) {
        long owner = Posts.ownerOf(channelId);
        if (owner == 0) {
            return Posts.feedChat();
        }
        TLRPC.User user = user(owner);
        String jid = ids.peerJid(owner);
        String name = user != null && user.first_name != null ? user.first_name
                : jid == null ? "" : jid.substring(0, Math.max(0, jid.indexOf('@')));
        Boolean requested = ids.follows().get(owner);
        // A private account, as far as we know: ours made private, or one that answered our follow with a request.
        if (owner == selfId ? posts.privateAccount : Boolean.TRUE.equals(requested)) {
            name = name + " \uD83D\uDD12";
        }
        TLRPC.TL_channel chat = Posts.chat(channelId, name, owner == selfId);
        // Someone's channel is joined while we follow them: Telegram's Join and Leave follow and unfollow. Joining
        // asks first where we asked (a private account), as ours does once we made it private.
        chat.left = owner != selfId && !Boolean.FALSE.equals(requested);
        chat.join_request = owner == selfId ? posts.privateAccount : Boolean.TRUE.equals(requested);
        chat.participants_count = owner == selfId ? followers.size() : 0;
        return chat;
    }

    @Override
    public synchronized TLRPC.Chat postsChannel(long channelId) {
        return service == null || Posts.ownerOf(channelId) < 0 ? null : postsChat(channelId);
    }

    /**
     * Follows or unfollows the owner of a posts channel, as Telegram joins or leaves it; answers once the server
     * took it, with the channel as it now is.
     */
    private TLObject follow(long channelId, long owner, boolean join) {
        DeferredReply reply = new DeferredReply();
        if (owner <= 0 || owner == selfId) {
            reply.complete(null, roomError("CHANNEL_INVALID"));
            return reply;
        }
        postsWork.execute(() -> {
            boolean done = join ? posts.follow(owner) : posts.unfollow(owner);
            synchronized (XmppBackend.this) {
                if (!done) {
                    reply.complete(null, roomError("CHANNEL_PRIVATE"));
                    return;
                }
                String jid = ids.peerJid(owner);
                if (jid != null) {
                    Set<String> unfollowed = new HashSet<>(preferences.getStringSet(PREFERENCE_POSTS_UNFOLLOWED, Collections.emptySet()));
                    if (join ? unfollowed.remove(jid) : unfollowed.add(jid)) {
                        preferences.edit().putStringSet(PREFERENCE_POSTS_UNFOLLOWED, unfollowed).apply();
                    }
                }
                if (join && Boolean.TRUE.equals(ids.follows().get(owner))) {
                    // A private account: Telegram says the request was sent, as for a channel that approves members.
                    reply.complete(null, roomError("INVITE_REQUEST_SENT"));
                    return;
                }
                reply.complete(channelUpdate(channelId), null);
            }
        });
        return reply;
    }

    /** Makes our account private (Telegram's "approve new members" on our channel) or public. */
    private TLObject setPrivate(long channelId, boolean enabled) {
        DeferredReply reply = new DeferredReply();
        postsWork.execute(() -> {
            // Kept, and applied to the comments too, through PostsHost.privacyChanged.
            boolean done = posts.setPrivate(enabled);
            if (done && !enabled) {
                // Public again: who asked to follow while it was private follows now.
                posts.approveRequests(true, Collections.emptySet());
                followRequests = new ArrayList<>();
            }
            synchronized (XmppBackend.this) {
                if (!done) {
                    reply.complete(null, roomError(ERROR_SEND_FAILED));
                    return;
                }
                reply.complete(channelUpdate(channelId), null);
            }
        });
        return reply;
    }

    /** Telegram's update for a posts channel that changed, with the channel as it now is. */
    private TLRPC.TL_updates channelUpdate(long channelId) {
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.date = now();
        TL_update.TL_updateChannel changed = new TL_update.TL_updateChannel();
        changed.channel_id = channelId;
        updates.updates.add(changed);
        updates.chats.add(postsChat(channelId));
        return updates;
    }

    /** Fetches our followers and the requests to follow us again, for the next time our channel's info is asked. */
    private void refreshFollowers() {
        postsWork.execute(() -> {
            List<Long> subscribed = posts.followers(false);
            List<Long> pending = posts.followers(true);
            if (subscribed != null) {
                followers = subscribed;
            }
            if (pending != null) {
                followRequests = pending;
            }
        });
    }

    /** The requests to follow our private account ({@code requested}), or our followers, for Telegram's lists of them. */
    private TLRPC.TL_messages_chatInviteImporters importers(boolean requested) {
        TLRPC.TL_messages_chatInviteImporters result = new TLRPC.TL_messages_chatInviteImporters();
        for (long peer : requested ? followRequests : followers) {
            TLRPC.User user = user(peer);
            if (user == null) {
                continue;
            }
            TLRPC.TL_chatInviteImporter importer = new TLRPC.TL_chatInviteImporter();
            importer.user_id = peer;
            importer.date = now();
            importer.requested = requested;
            result.importers.add(importer);
            result.users.add(user);
        }
        result.count = result.importers.size();
        return result;
    }

    /** Our followers, as the subscribers of our channel. */
    private TLRPC.TL_channels_channelParticipants subscribers() {
        TLRPC.TL_channels_channelParticipants result = new TLRPC.TL_channels_channelParticipants();
        for (long peer : followers) {
            TLRPC.User user = user(peer);
            if (user != null) {
                TLRPC.TL_channelParticipant participant = new TLRPC.TL_channelParticipant();
                participant.peer = peerUser(peer);
                participant.date = now();
                result.participants.add(participant);
                result.users.add(user);
            }
        }
        result.count = result.participants.size();
        return result;
    }

    /** The people we follow, as the members of the feed. */
    private TLRPC.TL_channels_channelParticipants following() {
        TLRPC.TL_channels_channelParticipants result = new TLRPC.TL_channels_channelParticipants();
        for (Map.Entry<Long, Boolean> follow : ids.follows().entrySet()) {
            TLRPC.User user = follow.getValue() ? null : user(follow.getKey());
            if (user != null) {
                TLRPC.TL_channelParticipant participant = new TLRPC.TL_channelParticipant();
                participant.peer = peerUser(follow.getKey());
                participant.date = now();
                result.participants.add(participant);
                result.users.add(user);
            }
        }
        result.count = result.participants.size();
        return result;
    }

    /** Stops someone following us, as Telegram removes a subscriber; answers once the server took it. */
    private TLObject removeFollower(long channelId, long peer) {
        DeferredReply reply = new DeferredReply();
        postsWork.execute(() -> {
            boolean done = peer != 0 && posts.removeFollower(peer);
            if (done) {
                rememberDeclined(java.util.Collections.singletonList(peer), true);
            }
            if (done && posts.privateAccount) {
                updateComments();
            }
            synchronized (XmppBackend.this) {
                if (!done) {
                    reply.complete(null, roomError(ERROR_SEND_FAILED));
                    return;
                }
                List<Long> left = new ArrayList<>(followers);
                left.remove(peer);
                followers = left;
                reply.complete(channelUpdate(channelId), null);
            }
        });
        return reply;
    }

    /** Whom we took off our followers or declined is not approved again by itself, though a contact, until we approve them. */
    private void rememberDeclined(List<Long> people, boolean declined) {
        Set<String> kept = new HashSet<>(preferences.getStringSet(PREFERENCE_POSTS_DECLINED, Collections.emptySet()));
        for (long peer : people) {
            String jid = ids.peerJid(peer);
            if (jid != null && declined) {
                kept.add(jid);
            } else if (jid != null) {
                kept.remove(jid);
            }
        }
        preferences.edit().putStringSet(PREFERENCE_POSTS_DECLINED, kept).apply();
    }

    /** Approves or declines requests to follow our private account; answers once the server took them. */
    private TLObject answerRequests(long channelId, List<Long> people, boolean approved) {
        List<Long> answered = new ArrayList<>(people);
        DeferredReply reply = new DeferredReply();
        postsWork.execute(() -> {
            for (long peer : answered) {
                posts.answerRequest(peer, approved);
            }
            rememberDeclined(answered, !approved);
            if (approved) {
                updateComments();
            }
            synchronized (XmppBackend.this) {
                List<Long> left = new ArrayList<>(followRequests);
                left.removeAll(answered);
                followRequests = left;
                if (approved) {
                    List<Long> grown = new ArrayList<>(followers);
                    grown.addAll(answered);
                    followers = grown;
                }
                reply.complete(channelUpdate(channelId), null);
            }
        });
        return reply;
    }

    /**
     * The search of a posts channel: a text finds the posts kept here that have it (see postsText); a kind of media
     * is Telegram's grid of them, which is the channel's history; any other kind finds nothing.
     */
    private TLRPC.TL_messages_channelMessages postsSearch(long channelId, long owner, TLRPC.TL_messages_search request) {
        TLRPC.MessagesFilter filter = request.filter;
        if (!TextUtils.isEmpty(request.q) && (filter == null || filter instanceof TLRPC.TL_inputMessagesFilterEmpty)) {
            return postsText(channelId, owner, request.q.trim(), request.offset_id, request.limit);
        }
        boolean media = filter instanceof TLRPC.TL_inputMessagesFilterPhotoVideo || filter instanceof TLRPC.TL_inputMessagesFilterPhotos
                || filter instanceof TLRPC.TL_inputMessagesFilterVideo;
        return postsPage(channelId, owner, request.offset_id, media && TextUtils.isEmpty(request.q) ? request.limit : 0,
                message -> filter instanceof TLRPC.TL_inputMessagesFilterPhotoVideo
                        || message.media instanceof TLRPC.TL_messageMediaDocument == filter instanceof TLRPC.TL_inputMessagesFilterVideo);
    }

    /**
     * The posts kept here whose text has this (in any case), newest first, below an id: each with all its messages.
     * At most {@link #SEARCH_SCAN} posts are read, so a search never runs long.
     */
    private TLRPC.TL_messages_channelMessages postsText(long channelId, long owner, String text, int offsetId, int limit) {
        TLRPC.TL_messages_channelMessages result = new TLRPC.TL_messages_channelMessages();
        result.pts = postsPts(channelId);
        String wanted = text.toLowerCase(java.util.Locale.ROOT);
        int max = Math.max(1, Math.min(limit, 100));
        int read = 0;
        for (List<XmppIdMap.PostRow> page = wanted.isEmpty() ? new ArrayList<XmppIdMap.PostRow>() : ids.posts(owner, selfId, 0, 100);
             !page.isEmpty() && result.messages.size() < max && read < SEARCH_SCAN;
             page = ids.posts(owner, selfId, page.get(page.size() - 1).id, 100)) {
            for (XmppIdMap.PostRow row : page) {
                read++;
                Posts.Post post = Posts.fromJson(row.body);
                if (post == null || !post.text.toLowerCase(java.util.Locale.ROOT).contains(wanted)) {
                    continue;
                }
                for (TLRPC.Message message : postMessages(row, channelId)) {
                    if (offsetId == 0 || message.id < offsetId) {
                        result.messages.add(message);
                    }
                }
            }
        }
        result.count = result.messages.size();
        result.chats.add(postsChat(channelId));
        addAuthors(result.users, result.messages);
        return result;
    }

    /** A page of a posts channel's messages below an id, newest first, those {@code wanted}; none for limit 0. */
    private TLRPC.TL_messages_channelMessages postsPage(long channelId, long owner, int offsetId, int limit,
                                                        java.util.function.Predicate<TLRPC.Message> wanted) {
        TLRPC.TL_messages_channelMessages result = new TLRPC.TL_messages_channelMessages();
        result.pts = postsPts(channelId);
        int max = Math.min(limit, 100);
        for (XmppIdMap.PostRow row : max <= 0 ? new ArrayList<XmppIdMap.PostRow>() : ids.posts(owner, selfId, offsetId, max)) {
            for (TLRPC.Message message : postMessages(row, channelId)) {
                if ((offsetId == 0 || message.id < offsetId) && result.messages.size() < max && wanted.test(message)) {
                    result.messages.add(message);
                }
            }
        }
        result.count = result.messages.size();
        result.chats.add(postsChat(channelId));
        addAuthors(result.users, result.messages);
        return result;
    }

    /** How many pictures and videos a posts channel has, for the counters over Telegram's media tabs. */
    private Vector<TLRPC.TL_messages_searchCounter> postsCounters(long owner, List<TLRPC.MessagesFilter> filters) {
        int photos = 0;
        int videos = 0;
        for (List<XmppIdMap.PostRow> page = ids.posts(owner, selfId, 0, 100); !page.isEmpty();
             page = ids.posts(owner, selfId, page.get(page.size() - 1).id, 100)) {
            for (XmppIdMap.PostRow row : page) {
                Posts.Post post = Posts.fromJson(row.body);
                for (Posts.Media media : post == null ? new ArrayList<Posts.Media>() : post.media) {
                    if (media.isVideo()) {
                        videos++;
                    } else {
                        photos++;
                    }
                }
            }
        }
        Vector<TLRPC.TL_messages_searchCounter> result = new Vector<>(TLRPC.TL_messages_searchCounter::TLdeserialize);
        for (TLRPC.MessagesFilter filter : filters) {
            TLRPC.TL_messages_searchCounter counter = new TLRPC.TL_messages_searchCounter();
            counter.filter = filter;
            counter.count = filter instanceof TLRPC.TL_inputMessagesFilterPhotoVideo ? photos + videos
                    : filter instanceof TLRPC.TL_inputMessagesFilterPhotos ? photos
                    : filter instanceof TLRPC.TL_inputMessagesFilterVideo ? videos : 0;
            result.objects.add(counter);
        }
        return result;
    }

    /**
     * Shows a person's posts on their profile as Telegram shows a personal channel: its newest post, opening the
     * channel of their posts. Their newest posts are fetched now and then, for the next time the profile opens.
     */
    private void personalChannel(TLRPC.UserFull full, long userId) {
        Long fetched = postsFetched.get(userId);
        if (userId != selfId && (fetched == null || System.currentTimeMillis() - fetched > POSTS_FETCH_MS)) {
            postsFetched.put(userId, System.currentTimeMillis());
            postsWork.execute(() -> posts.fetch(userId, null));
        }
        long channelId = Posts.channelOf(userId);
        for (XmppIdMap.PostRow row : ids.posts(userId, selfId, 0, 1)) {
            for (TLRPC.Message message : postMessages(row, channelId)) {
                full.personal_channel_message = Math.max(full.personal_channel_message, message.id);
            }
        }
        if (full.personal_channel_message != 0) {
            full.personal_channel_id = channelId;
            full.flags2 |= TLObject.FLAG_6;
        }
    }

    /**
     * Telegram's updates for the posts the server pushed since the last sync: new or changed ones, and deleted ones,
     * in the feed, so a feed already open shows them. Null when there are none.
     */
    private TLRPC.Updates feedUpdates() {
        if (posts.arrived.isEmpty() && posts.deleted.isEmpty()) {
            return null;
        }
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.date = now();
        int pts = postsPts(Posts.FEED_ID);
        List<TLRPC.Message> shown = new ArrayList<>();
        for (XmppIdMap.PostRow row = posts.arrived.poll(); row != null; row = posts.arrived.poll()) {
            for (TLRPC.Message message : postMessages(row, Posts.FEED_ID)) {
                TL_update.TL_updateNewChannelMessage update = new TL_update.TL_updateNewChannelMessage();
                update.message = message;
                update.pts = ++pts;
                update.pts_count = 1;
                updates.updates.add(update);
                shown.add(message);
            }
        }
        for (XmppIdMap.PostRow row = posts.deleted.poll(); row != null; row = posts.deleted.poll()) {
            Posts.Post post = Posts.fromJson(row.body);
            TL_update.TL_updateDeleteChannelMessages gone = new TL_update.TL_updateDeleteChannelMessages();
            gone.channel_id = Posts.FEED_ID;
            for (int index = 0; post != null && index < post.media.size(); index++) {
                gone.messages.add(ids.postMessageId(row, index));
            }
            gone.pts = pts += gone.messages.size();
            gone.pts_count = gone.messages.size();
            if (!gone.messages.isEmpty()) {
                updates.updates.add(gone);
            }
        }
        savePostsPts(Posts.FEED_ID, pts);
        updates.chats.add(Posts.feedChat());
        addAuthors(updates.users, shown);
        return updates.updates.isEmpty() ? null : updates;
    }

    /**
     * The pts of a posts channel (the feed, a person's own, or the comments' group), which moves once for each message
     * Telegram is told of there; each channel counts its own, as Telegram expects, so none sees a gap.
     */
    private int postsPts(long channelId) {
        return preferences.getInt(PREFERENCE_POSTS_PTS + channelId, 1);
    }

    private void savePostsPts(long channelId, int pts) {
        preferences.edit().putInt(PREFERENCE_POSTS_PTS + channelId, pts).apply();
    }

    /**
     * A channel's posts below the id Telegram gives, newest first: the feed's (ours and those of the people we
     * follow) or one person's. Each picture or video of a post is a message of an album, with the caption on the
     * first.
     */
    private TLObject postsHistory(long channelId, long owner, TLRPC.TL_messages_getHistory request) {
        // Newer than an id is asked for only after a jump into the channel, which it does not offer.
        int limit = request.add_offset >= 0 ? Math.max(1, request.limit) : 0;
        boolean refresh = owner == 0 && request.offset_id == 0 && (request.hash == Posts.REFRESH || request.hash == Posts.CHECK);
        if (!refresh) {
            // What is kept here, at once; below it, older posts from the server.
            TLRPC.TL_messages_channelMessages page = postsPage(channelId, owner, request.offset_id, limit, message -> true);
            return request.offset_id == 0 || page.messages.size() >= limit ? page : postsOlder(channelId, owner, request.offset_id, limit);
        }
        // The feed refreshed (see PostsActivity#refresh): our list of followed people and their newest posts are
        // fetched first (another of our devices may have changed the list), on the reads' thread, never behind an
        // upload.
        // The feed is answered once, when that is done or after a few seconds with what is here, whatever the server
        // does; it would stay loading otherwise.
        DeferredReply reply = new DeferredReply();
        AtomicBoolean answered = new AtomicBoolean();
        Runnable answer = () -> {
            if (!answered.compareAndSet(false, true)) {
                return;
            }
            synchronized (XmppBackend.this) {
                try {
                    reply.complete(postsPage(channelId, owner, 0, limit, message -> true), null);
                } catch (RuntimeException e) {
                    FileLog.e("cogram: feed not read", e);
                    reply.complete(null, roomError("POSTS_UNAVAILABLE"));
                }
            }
        };
        Utilities.globalQueue.postRunnable(answer, FEED_WAIT_MS);
        readsWork.execute(() -> {
            try {
                posts.syncPrivacy();
                posts.syncFollowing();
                if (preferences.getBoolean(Posts.AUTO_FOLLOW, true)) {
                    posts.followContacts(new HashSet<>(preferences.getStringSet(PREFERENCE_POSTS_UNFOLLOWED, Collections.emptySet())));
                }
                if (posts.privateAccount) {
                    if (posts.approveRequests(false, preferences.getStringSet(PREFERENCE_POSTS_DECLINED, Collections.emptySet()))) {
                        updateComments();
                    }
                }
                // A quick look misses posts from while we were away that newer ones here hide, and edits of older ones.
                long since = System.currentTimeMillis() - preferences.getLong(PREFERENCE_POSTS_FETCHED, 0);
                boolean quick = request.hash == Posts.CHECK && since >= 0 && since < FEED_FETCH_MS;
                posts.catchUp(quick);
                Account signedIn = account();
                if (!quick && signedIn != null && signedIn.isOnlineAndConnected()) {
                    preferences.edit().putLong(PREFERENCE_POSTS_FETCHED, System.currentTimeMillis()).apply();
                }
            } catch (RuntimeException e) {
                FileLog.e("cogram: feed not synced", e);
            }
            answer.run();
        });
        return reply;
    }

    /**
     * A page below what is kept here, after fetching the next older page of the people the channel shows (the feed:
     * ourselves and whom we follow) from the server; those whose posts are all read are not asked again.
     */
    private TLObject postsOlder(long channelId, long owner, int offsetId, int limit) {
        List<Long> people = new ArrayList<>();
        if (owner != 0) {
            people.add(owner);
        } else {
            people.add(selfId);
            for (Map.Entry<Long, Boolean> follow : ids.follows().entrySet()) {
                if (!follow.getValue()) {
                    people.add(follow.getKey());
                }
            }
        }
        DeferredReply reply = new DeferredReply();
        readsWork.execute(() -> {
            TLRPC.TL_messages_channelMessages page = null;
            try {
                // A page fetched may hold only posts already shown, so it goes on (a few pages at most) until there
                // are enough below or nobody has older ones.
                for (int round = 0; round < OLDER_ROUNDS; round++) {
                    boolean more = false;
                    for (long person : people) {
                        more |= posts.fetchOlder(person);
                    }
                    synchronized (XmppBackend.this) {
                        page = postsPage(channelId, owner, offsetId, limit, message -> true);
                    }
                    if (!more || page.messages.size() >= limit) {
                        break;
                    }
                }
            } catch (RuntimeException e) {
                FileLog.e("cogram: older posts not fetched", e);
            }
            synchronized (XmppBackend.this) {
                reply.complete(page != null ? page : postsPage(channelId, owner, offsetId, limit, message -> true), null);
            }
        });
        return reply;
    }

    private TLRPC.TL_messages_messages postsMessages(long channelId, List<Integer> messageIds) {
        TLRPC.TL_messages_messages result = new TLRPC.TL_messages_messages();
        for (int id : messageIds) {
            XmppIdMap.PostPart part = ids.postPart(id);
            if (part == null) {
                continue;
            }
            for (TLRPC.Message message : postMessages(part.row, channelId)) {
                if (message.id == id) {
                    result.messages.add(message);
                }
            }
        }
        result.chats.add(postsChat(channelId));
        addAuthors(result.users, result.messages);
        return result;
    }

    private TLRPC.TL_messages_chatFull postsFull(long channelId, long owner) {
        TLRPC.TL_channelFull full = new TLRPC.TL_channelFull();
        full.id = channelId;
        full.about = "";
        // Everything in it counts as read: posts are no chat to catch up on.
        for (XmppIdMap.PostRow row : ids.posts(owner, selfId, 0, 1)) {
            for (TLRPC.Message message : postMessages(row, channelId)) {
                full.read_inbox_max_id = Math.max(full.read_inbox_max_id, message.id);
            }
        }
        full.read_outbox_max_id = full.read_inbox_max_id;
        full.chat_photo = new TLRPC.TL_photoEmpty();
        full.notify_settings = new TLRPC.TL_peerNotifySettings();
        full.pts = postsPts(channelId);
        full.available_reactions = new TLRPC.TL_chatReactionsNone();
        // Its posts' comments are threads of the discussion group.
        full.linked_chat_id = Posts.DISCUSSION_ID;
        full.flags = TLObject.FLAG_30 | TLObject.FLAG_14;
        if (owner == selfId) {
            // Our followers, and the requests to follow our private account, as Telegram shows a channel's.
            refreshFollowers();
            full.participants_count = followers.size();
            full.flags |= TLObject.FLAG_0;
            if (posts.privateAccount && !followRequests.isEmpty()) {
                full.requests_pending = followRequests.size();
                full.recent_requesters.addAll(followRequests.subList(0, Math.min(3, followRequests.size())));
                full.flags |= TLObject.FLAG_28;
            }
        }
        TLRPC.TL_messages_chatFull result = new TLRPC.TL_messages_chatFull();
        result.full_chat = full;
        result.chats.add(postsChat(channelId));
        result.chats.add(Posts.discussionChat());
        return result;
    }

    /**
     * Deletes the posts of ours these messages are of, in the feed or our channel: a post goes as a whole, from the
     * server first. Answers once the server took it; Telegram has already taken the messages off the screen.
     */
    private TLObject deletePosts(long channelId, List<Integer> messageIds) {
        Set<String> items = new java.util.LinkedHashSet<>();
        for (int id : messageIds) {
            XmppIdMap.PostPart part = ids.postPart(id);
            if (part != null && part.row.owner == selfId) {
                items.add(part.row.item);
            }
        }
        DeferredReply reply = new DeferredReply();
        postsWork.execute(() -> {
            boolean deleted = true;
            for (String item : items) {
                deleted &= posts.delete(item);
            }
            synchronized (XmppBackend.this) {
                if (!deleted) {
                    reply.complete(null, roomError(CogramGateway.ERROR_POST_UNAVAILABLE));
                    return;
                }
                int pts = postsPts(channelId) + messageIds.size();
                savePostsPts(channelId, pts);
                TLRPC.TL_messages_affectedMessages affected = new TLRPC.TL_messages_affectedMessages();
                affected.pts = pts;
                affected.pts_count = messageIds.size();
                reply.complete(affected, null);
            }
        });
        return reply;
    }

    /** A post's messages in a channel, newest (the last picture) first; none when the kept post no longer reads. */
    private List<TLRPC.Message> postMessages(XmppIdMap.PostRow row, long channelId) {
        ArrayList<TLRPC.Message> messages = new ArrayList<>();
        Posts.Post post = Posts.fromJson(row.body);
        if (post == null) {
            return messages;
        }
        // A post of text alone is one message without media.
        for (int index = Math.max(post.media.size(), 1) - 1; index >= 0; index--) {
            TLRPC.TL_message tl = new TLRPC.TL_message();
            tl.id = ids.postMessageId(row, index);
            TLRPC.TL_peerChannel channel = new TLRPC.TL_peerChannel();
            channel.channel_id = channelId;
            tl.peer_id = channel;
            tl.dialog_id = -channelId;
            tl.from_id = peerUser(row.owner);
            tl.post = true;
            tl.out = row.owner == selfId;
            tl.date = post.published;
            tl.message = index == 0 ? post.text : "";
            tl.media = post.media.isEmpty() ? new TLRPC.TL_messageMediaEmpty() : postMedia(tl.id, post.media.get(index), post.published);
            tl.flags = TLObject.FLAG_8 | TLObject.FLAG_9;
            if (index == 0 && !post.entities.isEmpty()) {
                tl.entities.addAll(post.entities);
                tl.flags |= TLObject.FLAG_7;
            }
            if (post.media.size() > 1) {
                tl.grouped_id = row.id;
                tl.flags |= TLObject.FLAG_17;
            }
            if (post.updated > post.published) {
                tl.edit_date = post.updated;
                tl.flags |= TLObject.FLAG_15;
            }
            if (post.comments && channelId != Posts.DISCUSSION_ID) {
                tl.replies = postReplies(row);
                tl.flags |= TLObject.FLAG_23;
            }
            messages.add(tl);
        }
        return messages;
    }

    /**
     * Publishes a post of ours from what Telegram's composer sent to our posts channel: up to {@link Posts#MAX_MEDIA}
     * pictures and videos, each uploaded encrypted, and the caption. Answers once the server has the post, as
     * Telegram's server answers a channel post; returns null, deleting the files, when the post is not one Phogram
     * publishes.
     */
    @Override
    public synchronized TLObject publishPost(List<Posts.Upload> uploads, String caption, List<TLRPC.MessageEntity> entities, long randomId) {
        Posts.Post post = new Posts.Post();
        post.id = Stories.newId();
        post.text = caption == null ? "" : caption;
        if (entities != null) {
            post.entities.addAll(entities);
        }
        for (Posts.Upload upload : uploads) {
            Posts.Media media = postMediaOf(upload);
            if (media == null) {
                break;
            }
            post.media.add(media);
        }
        if (service == null || post.media.isEmpty() && post.text.trim().isEmpty() || post.media.size() != uploads.size()
                || post.media.size() > Posts.MAX_MEDIA || post.text.length() > Posts.MAX_TEXT) {
            for (Posts.Upload upload : uploads) {
                upload.file.delete();
            }
            return null;
        }
        Account account = account();
        DeferredReply reply = new DeferredReply();
        // Uploads take a while, so they run off the gateway's threads and this object's lock.
        postsWork.execute(() -> {
            boolean uploaded = true;
            long total = 0;
            for (Posts.Upload upload : uploads) {
                total += upload.file.length();
            }
            PostMedia.Batch batch = PostMedia.begin(total);
            // The screen going off does not stop a long video on its way.
            PowerManager power = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            PowerManager.WakeLock awake = power == null ? null : power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phogram:post");
            if (awake != null) {
                awake.acquire(POST_WAKE_LOCK_MS);
            }
            try {
                for (int i = 0; i < uploads.size() && uploaded; i++) {
                    Posts.Media media = post.media.get(i);
                    media.thumb = PostMedia.thumb(uploads.get(i).file, media.isVideo());
                    uploaded = PostMedia.upload(context, account, uploads.get(i).file, media, batch);
                }
                post.published = now();
                post.updated = post.published;
                uploaded = uploaded && posts.publish(post);
            } finally {
                PostMedia.end(batch);
                if (awake != null && awake.isHeld()) {
                    awake.release();
                }
            }
            if (!uploaded) {
                for (Posts.Upload upload : uploads) {
                    upload.file.delete();
                }
                CogramGateway.showPostNotSent();
                reply.complete(null, roomError(CogramGateway.ERROR_POST_UNAVAILABLE));
                return;
            }
            watchComments(post.id);
            synchronized (XmppBackend.this) {
                reply.complete(postSent(post, uploads, randomId), null);
            }
        });
        return reply;
    }

    /** A picture or video Telegram uploaded, as a post describes it; null for one a post does not carry. */
    private static Posts.Media postMediaOf(Posts.Upload upload) {
        Posts.Media media = new Posts.Media();
        media.size = upload.file.length();
        if (upload.photo) {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(upload.file.getAbsolutePath(), bounds);
            media.mime = "image/jpeg";
            media.width = bounds.outWidth;
            media.height = bounds.outHeight;
        } else {
            media.mime = upload.mime == null ? "" : upload.mime.toLowerCase(java.util.Locale.ROOT);
            for (TLRPC.DocumentAttribute attribute : upload.attributes) {
                if (attribute instanceof TLRPC.TL_documentAttributeVideo) {
                    media.width = attribute.w;
                    media.height = attribute.h;
                    media.durationMs = (int) Math.round(attribute.duration * 1000);
                }
            }
            if (!media.isVideo()) {
                return null;
            }
        }
        // The same limits as a post read from the server: a size, a length, and a picture's or video's kind.
        if (media.width <= 0 || media.height <= 0 || media.size <= 0 || media.size > Posts.MAX_FILE_BYTES
                || media.durationMs > Posts.MAX_VIDEO_MS || !Posts.isMediaType(media.mime)) {
            return null;
        }
        return media;
    }

    /** Telegram's answer to our new post: each message's id for its random id, and the messages, in our channel. */
    private TLRPC.TL_updates postSent(Posts.Post post, List<Posts.Upload> uploads, long randomId) {
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.date = now();
        XmppIdMap.PostRow row = ids.post(selfId, post.id);
        if (row == null) {
            return updates;
        }
        long channelId = Posts.channelOf(selfId);
        List<TLRPC.Message> messages = postMessages(row, channelId);
        int pts = postsPts(channelId);
        for (int i = 0; i < messages.size(); i++) {
            TLRPC.Message message = messages.get(i);
            // The messages come newest first: the last picture first.
            int index = messages.size() - 1 - i;
            TL_update.TL_updateMessageID sentId = new TL_update.TL_updateMessageID();
            sentId.id = message.id;
            sentId.random_id = uploads.isEmpty() ? randomId : uploads.get(index).randomId;
            updates.updates.add(sentId);
            TL_update.TL_updateNewChannelMessage sent = new TL_update.TL_updateNewChannelMessage();
            sent.message = message;
            sent.pts = ++pts;
            sent.pts_count = 1;
            updates.updates.add(sent);
        }
        savePostsPts(channelId, pts);
        updates.chats.add(postsChat(channelId));
        addAuthors(updates.users, messages);
        return updates;
    }

    /**
     * A post's picture or video as Telegram's media, sized from the post so it lays out before it is fetched. Telegram
     * fetches the file by this id (see mediaFile), which the posts' downloads answer.
     */
    private static TLRPC.MessageMedia postMedia(int messageId, Posts.Media media, int date) {
        long id = mediaId(messageId) | POST_MEDIA;
        TLRPC.MessageMedia result;
        if (media.isVideo()) {
            TLRPC.TL_document document = new TLRPC.TL_document();
            document.id = id;
            document.access_hash = id;
            document.file_reference = new byte[0];
            document.date = date;
            document.mime_type = media.mime;
            document.size = media.size;
            document.dc_id = PHOTO_DC_ID;
            TLRPC.TL_documentAttributeVideo video = new TLRPC.TL_documentAttributeVideo();
            video.w = media.width;
            video.h = media.height;
            video.duration = media.durationMs / 1000.0;
            // Played as it downloads (see PostMedia#file); Telegram streams only a video marked so.
            video.supports_streaming = true;
            document.attributes.add(video);
            TLRPC.TL_documentAttributeFilename name = new TLRPC.TL_documentAttributeFilename();
            name.file_name = "post.mp4";
            document.attributes.add(name);
            TLRPC.TL_messageMediaDocument documentMedia = new TLRPC.TL_messageMediaDocument();
            documentMedia.document = document;
            documentMedia.flags = TLObject.FLAG_0;
            result = documentMedia;
        } else {
            TLRPC.TL_photo photo = new TLRPC.TL_photo();
            photo.id = id;
            photo.access_hash = id;
            photo.file_reference = new byte[0];
            photo.date = date;
            photo.dc_id = PHOTO_DC_ID;
            addPhotoSizes(photo, media.width, media.height, (int) Math.min(Integer.MAX_VALUE, media.size));
            TLRPC.TL_messageMediaPhoto photoMedia = new TLRPC.TL_messageMediaPhoto();
            photoMedia.photo = photo;
            photoMedia.flags = TLObject.FLAG_0;
            result = photoMedia;
        }
        // Telegram's parser fills in the file locations its loaders use.
        SerializedData data = serialize(result);
        TLRPC.MessageMedia parsed = TLRPC.MessageMedia.TLdeserialize(data, data.readInt32(false), false);
        TLRPC.PhotoSize thumb = postThumb(messageId, media);
        // Last among a picture's sizes, so Telegram never takes it for the picture itself.
        if (thumb != null && parsed != null && parsed.photo != null) {
            parsed.photo.sizes.add(thumb);
        } else if (thumb != null && parsed != null && parsed.document != null) {
            parsed.document.thumbs.add(thumb);
            parsed.document.flags |= TLObject.FLAG_0;
        }
        return parsed;
    }

    /**
     * A post's preview of a picture or video, which Telegram shows (blurred) while the file comes; null without one.
     * Its file is in Telegram's cache, written once under a name of its own.
     */
    private static TLRPC.PhotoSize postThumb(int messageId, Posts.Media media) {
        if (media.thumb == null) {
            return null;
        }
        float scale = PostMedia.THUMB_SIDE / (float) Math.max(media.width, media.height);
        TLRPC.TL_photoSize size = new TLRPC.TL_photoSize();
        size.type = Posts.THUMB_TYPE;
        size.w = Math.max(1, Math.round(media.width * scale));
        size.h = Math.max(1, Math.round(media.height * scale));
        size.size = media.thumb.length;
        size.location = new TLRPC.TL_fileLocationToBeDeprecated();
        size.location.volume_id = POST_THUMB_VOLUME;
        size.location.local_id = messageId;
        File file = org.telegram.messenger.FileLoader.getInstance(org.telegram.messenger.UserConfig.selectedAccount).getPathToAttach(size, true);
        if (!file.exists()) {
            // Written aside and moved in whole, so no reader ever sees half of it.
            File written = new File(file.getPath() + "." + Thread.currentThread().getId());
            try (FileOutputStream out = new FileOutputStream(written)) {
                out.write(media.thumb);
            } catch (java.io.IOException e) {
                FileLog.e("cogram: post preview not kept", e);
            }
            if (!written.renameTo(file)) {
                written.delete();
            }
        }
        return file.exists() ? size : null;
    }

    /** The authors of these messages, for Telegram to show each post's name and picture. */
    private void addAuthors(List<TLRPC.User> users, List<TLRPC.Message> messages) {
        Set<Long> added = new java.util.HashSet<>();
        for (TLRPC.Message message : messages) {
            long author = message.from_id == null ? 0 : message.from_id.user_id;
            if (author != 0 && added.add(author)) {
                TLRPC.User user = user(author);
                if (user != null) {
                    users.add(user);
                }
            }
        }
    }

    // Stories between contacts, read from their messages by XmppStories; see Stories.

    @Override
    public TLObject stories(TLObject request) {
        if (request instanceof TL_stories.TL_stories_editStory) {
            return editStory((TL_stories.TL_stories_editStory) request);
        } else if (request instanceof TL_stories.togglePinned) {
            return togglePinned((TL_stories.togglePinned) request);
        } else if (request instanceof TLRPC.TL_editCloseFriends) {
            return putStoryPeople(PREFERENCE_CLOSE_FRIENDS, ((TLRPC.TL_editCloseFriends) request).id, true)
                    ? new TLRPC.TL_boolTrue() : new TLRPC.TL_boolFalse();
        } else if (request instanceof TL_stories.TL_stories_togglePeerStoriesHidden) {
            TL_stories.TL_stories_togglePeerStoriesHidden toggle = (TL_stories.TL_stories_togglePeerStoriesHidden) request;
            if (toggle.peer instanceof TLRPC.TL_inputPeerUser) {
                Set<Long> hidden = storyPeople(PREFERENCE_STORIES_HIDDEN);
                if (toggle.hidden) {
                    hidden.add(toggle.peer.user_id);
                } else {
                    hidden.remove(toggle.peer.user_id);
                }
                putStoryPeople(PREFERENCE_STORIES_HIDDEN, hidden, false);
            }
            return new TLRPC.TL_boolTrue();
        }
        // Every request is asked, so only a story request waits for the lock.
        if (!XmppStories.handles(request)) {
            return null;
        }
        synchronized (this) {
            return service == null ? null : stories.handle(request);
        }
    }

    /** People kept for stories under a preference: close friends, or those whose stories are hidden. */
    private Set<Long> storyPeople(String key) {
        Set<Long> people = new java.util.HashSet<>();
        for (String id : preferences.getStringSet(key, java.util.Collections.emptySet())) {
            try {
                people.add(Long.parseLong(id));
            } catch (NumberFormatException ignored) {
                // Not one this app wrote.
            }
        }
        return people;
    }

    /**
     * Keeps these people under a preference; close friends only while they are our contacts, so not at all, returning
     * false, while the engine that knows them is not running.
     */
    private synchronized boolean putStoryPeople(String key, java.util.Collection<Long> people, boolean contactsOnly) {
        if (contactsOnly && service == null) {
            return false;
        }
        Set<String> kept = new java.util.HashSet<>();
        for (long id : people) {
            Contact contact = contactsOnly ? contact(id) : null;
            if (id != selfId && (!contactsOnly || contact != null && contact.showInContactList())) {
                kept.add(String.valueOf(id));
            }
        }
        preferences.edit().putStringSet(key, kept).apply();
        return true;
    }

    private final class PostsHost implements XmppPosts.Host {
        @Override
        public Account account() {
            synchronized (XmppBackend.this) {
                return service == null ? null : XmppBackend.this.account();
            }
        }

        @Override
        public long selfId() {
            return selfId;
        }

        @Override
        public long peerId(String bareJid) {
            return ids.peerId(bareJid);
        }

        @Override
        public String jid(long peerId) {
            return ids.peerJid(peerId);
        }

        @Override
        public int now() {
            return XmppBackend.now();
        }

        @Override
        public void postsChanged() {
            scheduleSync();
        }

        @Override
        public void privacyChanged(boolean isPrivate) {
            preferences.edit().putBoolean(PREFERENCE_POSTS_PRIVATE, isPrivate).apply();
            updateComments();
        }

        @Override
        public void commentsBehind() {
            updateComments();
        }
    }

    private final class StoriesHost implements XmppStories.Host {
        @Override
        public long selfId() {
            return selfId;
        }

        @Override
        public long ownerOf(Message message) {
            if (!(message.getConversation() instanceof Conversation) || isRoom(message) || isFromDistrusted(message)) {
                return 0;
            }
            return message.getStatus() == Message.STATUS_RECEIVED ? peerOf(message) : selfId;
        }

        @Override
        public long peerOf(Message message) {
            return message.getConversation() instanceof Conversation && !isRoom(message) ? XmppBackend.this.peerOf(message) : 0;
        }

        @Override
        public void sendSeen(long owner, String body) {
            Conversation conversation = conversation(owner);
            Contact contact = conversation == null || isRoom(conversation) ? null : conversation.getContact();
            if (contact == null || !announcedEverywhere(contact, Stories.FEATURE, PREFERENCE_STORIES_PEER)) {
                return;
            }
            Message seen = new Message(conversation, body, Message.ENCRYPTION_NONE);
            whenEncryptionDecided(conversation, seen, false, reason -> FileLog.e("cogram: story seen not sent: " + reason), () -> {
                if (seen.getEncryption() == Message.ENCRYPTION_AXOLOTL) {
                    service.sendMessage(seen);
                }
            });
        }

        @Override
        public void deleteLocally(List<String> uuids) {
            Account account = account();
            ModerationManager moderation = account == null ? null : account.getXmppConnection().getManager(ModerationManager.class);
            for (String uuid : uuids) {
                Message message = moderation == null ? null : messageWithUuid(uuid);
                if (message != null) {
                    moderation.deleteLocally(message);
                }
            }
        }

        @Override
        public boolean storiesHidden(long userId) {
            return storyPeople(PREFERENCE_STORIES_HIDDEN).contains(userId);
        }

        @Override
        public boolean takesStoriesFrom(long userId) {
            if (userId == selfId) {
                return true;
            }
            Contact contact = contact(userId);
            return contact != null && contact.showInContactList() && !contact.isBlocked();
        }

        @Override
        public boolean isMedia(Message message) {
            return XmppBackend.isMedia(message);
        }

        @Override
        public boolean isFileOut(Message message) {
            int status = message.getStatus();
            return (status == Message.STATUS_UNSEND || status == Message.STATUS_WAITING)
                    && message.hasFileOnRemoteHost() && message.getTransferable() == null && !isStoryPending(message);
        }

        @Override
        public TLRPC.User user(long userId) {
            return XmppBackend.this.user(userId);
        }

        @Override
        public TLRPC.MessageMedia storyMedia(long owner, String fileUuid, Stories.Story story, int date) {
            return XmppBackend.this.storyMedia(owner, fileUuid, story, date);
        }

        @Override
        public int now() {
            return XmppBackend.now();
        }

        @Override
        public void retractOwn(List<String> uuids) {
            XmppBackend.this.retractOwn(uuids);
        }
    }

    /** Deletes these messages of ours for everyone who got them (XEP-0424), and here. */
    private void retractOwn(List<String> uuids) {
        Account account = account();
        ModerationManager moderation = account == null ? null : account.getXmppConnection().getManager(ModerationManager.class);
        for (String uuid : uuids) {
            Message message = moderation == null ? null : messageWithUuid(uuid);
            if (message != null && message.getStatus() != Message.STATUS_RECEIVED) {
                moderation.retractOwn(message);
            }
        }
    }

    /**
     * Posts a story: a marker and the file to each contact the privacy names who takes stories (Phogram on all their
     * devices), always with OMEMO. The file is uploaded once, with the first copy; Telegram is answered when that is
     * out, and the others then get the same upload, so the server keeps a single encrypted copy.
     */
    @Override
    public synchronized TLObject sendStory(File file, String mime, boolean photo, List<TLRPC.DocumentAttribute> attributes,
                                           TL_stories.TL_stories_sendStory request) {
        PendingSend running = pendingSends.get(request.random_id);
        if (running != null) {
            file.delete();
            return running.reply;
        }
        ArrayList<Conversation> recipients = new ArrayList<>();
        int[] skipped = {0};
        String[] people = {null};
        boolean ours = request.peer instanceof TLRPC.TL_inputPeerSelf
                || request.peer instanceof TLRPC.TL_inputPeerUser && request.peer.user_id == selfId;
        String audience = ours ? storyAudience(request.privacy_rules, recipients, skipped, people) : null;
        Stories.Story story = audience == null ? null : storyOf(request, audience, file, photo, attributes);
        ArrayList<Message[]> copies = new ArrayList<>();
        for (int i = 0; story != null && i < recipients.size(); i++) {
            Message[] copy = storyCopy(recipients.get(i), story);
            if (copy == null) {
                copies.clear();
                break;
            }
            copies.add(copy);
        }
        if (copies.isEmpty()) {
            file.delete();
            return storyRefused();
        }
        if (skipped[0] > 0) {
            CogramGateway.showStorySkipped(skipped[0]);
        }
        long randomId = request.random_id;
        // Who carries the upload; the others get its link and key once it is out.
        Message[][] lead = {copies.get(0)};
        List<Message[]> others = new ArrayList<>(copies);
        // Run when the file is out, under this object's lock.
        PendingSend send = track(lead[0][1], randomId, () -> {
            others.remove(lead[0]);
            sendStoryCopies(lead[0][1].getBody(), others);
            return stories.sent(story.id, randomId, lead[0][0], lead[0][1], people[0]);
        });
        send.story = true;
        uploadStory(send, lead, others, 0, file, mime);
        return send.reply;
    }

    /** How many viewers a story's upload is tried through before it is given up, so a bad network waits little. */
    private static final int STORY_UPLOAD_TRIES = 3;

    /**
     * Uploads a story through the viewer in {@code lead}. One whose OMEMO is not ready is left out and the next is
     * tried, so a single viewer never keeps the story from the others; it is never sent to anyone without OMEMO.
     */
    private void uploadStory(PendingSend send, Message[][] lead, List<Message[]> others, int tries, File file, String mime) {
        Message[] copy = lead[0];
        java.util.function.Consumer<String> next = reason -> {
            Message[] after;
            synchronized (this) {
                others.remove(copy);
                after = tries + 1 < STORY_UPLOAD_TRIES && !others.isEmpty() ? others.get(0) : null;
                if (after != null) {
                    lead[0] = after;
                    send.message = after[1];
                    ids.rememberSend(send.randomId, after[1].getUuid());
                }
            }
            FileLog.e("cogram: story not sent to a contact: " + reason);
            if (after == null) {
                file.delete();
                failSend(send, reason);
            } else {
                uploadStory(send, lead, others, tries + 1, file, mime);
            }
        };
        whenEncryptionDecided((Conversation) copy[0].getConversation(), copy[0], false, next, () -> {
            if (copy[0].getEncryption() != Message.ENCRYPTION_AXOLOTL) {
                // Never without OMEMO, even where the user agreed to write unencrypted.
                next.accept(CogramGateway.ERROR_STORY_UNAVAILABLE);
                return;
            }
            // The marker goes first, so the file is never shown as an ordinary one.
            service.sendMessage(copy[0]);
            copy[1].setEncryption(Message.ENCRYPTION_AXOLOTL);
            service.attachFile(copy[1], Uri.fromFile(file), mime, file::delete, () -> failSend(send));
        });
    }

    /** A story's marker and an empty file message for one person, or null when the marker would not be read back. */
    private static Message[] storyCopy(Conversation conversation, Stories.Story story) {
        Message copy = new Message(conversation, "", Message.ENCRYPTION_NONE);
        // It keeps the viewer's address it was made with: only an upload would set it again, and just the first has one.
        copy.setType(story.video ? Message.TYPE_FILE : Message.TYPE_IMAGE);
        String body = Stories.body(story, copy.getUuid());
        return body == null ? null : new Message[]{new Message(conversation, body, Message.ENCRYPTION_NONE), copy};
    }

    private static DeferredReply storyRefused() {
        CogramGateway.showStoryUnavailable();
        DeferredReply refused = new DeferredReply();
        refused.complete(null, roomError(CogramGateway.ERROR_STORY_UNAVAILABLE));
        return refused;
    }

    /**
     * Edits our story: its caption, formatting and areas, and who sees it. A new picture or music is not offered.
     */
    private synchronized TLObject editStory(TL_stories.TL_stories_editStory request) {
        XmppIdMap.StoryRow row = ourStory(request.peer, request.id);
        Stories.Story before = row == null ? null : Stories.parse(row.body);
        boolean music = (request.flags & TLObject.FLAG_4) != 0 && request.music != null
                && !(request.music instanceof TLRPC.TL_inputDocumentEmpty);
        if (before == null || (request.flags & TLObject.FLAG_0) != 0 || music) {
            return storyRefused();
        }
        LinkedHashMap<Conversation, List<Message>> holders = storyHolders(row);
        ArrayList<Conversation> recipients = new ArrayList<>();
        int[] skipped = {0};
        String[] people = {row.people};
        String audience;
        if ((request.flags & TLObject.FLAG_2) != 0) {
            audience = storyAudience(request.privacy_rules, recipients, skipped, people);
        } else {
            audience = before.audience;
            recipients.addAll(keptHolders(holders));
            if (Stories.AUDIENCE_CLOSE_FRIENDS.equals(audience)) {
                // Someone no longer a close friend loses the story, as in Telegram.
                Set<Long> friends = storyPeople(PREFERENCE_CLOSE_FRIENDS);
                recipients.removeIf(conversation -> !friends.contains(peerId(conversation)));
            }
        }
        Stories.Story story = audience == null ? null : Stories.edited(before, request, audience, row.date);
        if (story == null || !reviseStory(row, before, story, holders, recipients, false)) {
            return storyRefused();
        }
        ids.putStoryPeople(selfId, row.story, people[0]);
        if (skipped[0] > 0) {
            CogramGateway.showStorySkipped(skipped[0]);
        }
        return stories.edited(row.story);
    }

    /**
     * Keeps our stories on our profile after they are over, or stops. Everyone who has one is told; one already over
     * goes to them again with its file, since their devices let it go when it ended.
     */
    private synchronized TLObject togglePinned(TL_stories.togglePinned request) {
        Vector<Vector.Int> result = new Vector<>(Vector.Int::TLDeserialize);
        for (int id : request.id) {
            XmppIdMap.StoryRow row = ourStory(request.peer, id);
            Stories.Story before = row == null ? null : Stories.parse(row.body);
            Stories.Story story = before == null ? null : Stories.pinned(before, request.pinned, row.date);
            if (story == null) {
                continue;
            }
            LinkedHashMap<Conversation, List<Message>> holders = storyHolders(row);
            boolean resend = request.pinned && row.expire <= now();
            if (reviseStory(row, before, story, holders, keptHolders(holders), resend)) {
                result.objects.add(new Vector.Int(id));
            }
        }
        return result;
    }

    /** One of our stories, with its file here, or null. */
    private XmppIdMap.StoryRow ourStory(TLRPC.InputPeer peer, int id) {
        boolean ours = peer instanceof TLRPC.TL_inputPeerSelf || peer instanceof TLRPC.TL_inputPeerUser && peer.user_id == selfId;
        List<XmppIdMap.StoryRow> rows = service == null || !ours ? new ArrayList<>()
                : ids.storiesById(selfId, java.util.Collections.singletonList(id));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * Who has our story now: each chat a copy went to, with what of it is there. Someone an earlier edit left out has
     * no marker any more, though the file we show may be in their chat, and is not counted.
     */
    private LinkedHashMap<Conversation, List<Message>> storyHolders(XmppIdMap.StoryRow row) {
        LinkedHashMap<Conversation, List<Message>> holders = new LinkedHashMap<>();
        for (String uuid : ids.storyPartUuids(selfId, row.story)) {
            Message part = messageWithUuid(uuid);
            if (part != null && part.getStatus() != Message.STATUS_RECEIVED && part.getConversation() instanceof Conversation) {
                Conversation conversation = (Conversation) part.getConversation();
                List<Message> held = holders.get(conversation);
                if (held == null) {
                    held = new ArrayList<>();
                    holders.put(conversation, held);
                }
                held.add(part);
            }
        }
        holders.values().removeIf(held -> {
            for (Message part : held) {
                if (!isMedia(part)) {
                    return false;
                }
            }
            return true;
        });
        return holders;
    }

    /** The same people as before, less anyone since blocked or removed from our contacts. */
    private static List<Conversation> keptHolders(Map<Conversation, List<Message>> holders) {
        ArrayList<Conversation> kept = new ArrayList<>();
        for (Conversation conversation : holders.keySet()) {
            Contact contact = conversation.getContact();
            if (contact != null && contact.showInContactList() && !contact.isBlocked()) {
                kept.add(conversation);
            }
        }
        return kept;
    }

    /**
     * Sends our story's change: everyone kept gets a marker with it (and the file again when {@code resend}); someone
     * added gets the marker and the file, as with a new story; someone left out has the story retracted. Returns false,
     * having sent nothing, when a marker cannot be written or the file's upload is not known here.
     */
    private boolean reviseStory(XmppIdMap.StoryRow row, Stories.Story before, Stories.Story story,
                                Map<Conversation, List<Message>> holders, List<Conversation> recipients, boolean resend) {
        Message uploaded = messageWithUuid(row.file);
        String upload = uploaded == null ? null : uploaded.getBody();
        ArrayList<Message[]> sends = new ArrayList<>();
        ArrayList<String> retracted = new ArrayList<>();
        ArrayList<Conversation> added = new ArrayList<>(recipients);
        if (!resend && story == before && addsSomeone(holders, recipients)) {
            story = Stories.next(before, row.date);
        }
        for (Map.Entry<Conversation, List<Message>> holder : holders.entrySet()) {
            Message file = null;
            for (Message part : holder.getValue()) {
                if (isMedia(part)) {
                    file = part;
                }
            }
            // Someone kept gets the change; one whose file is gone here gets the story again, after what is left goes.
            if (file != null && added.remove(holder.getKey())) {
                if (resend) {
                    added.add(holder.getKey());
                } else if (story != before) {
                    String body = Stories.body(story, file.getUuid());
                    if (body == null) {
                        return false;
                    }
                    sends.add(new Message[]{new Message(holder.getKey(), body, Message.ENCRYPTION_NONE), null});
                }
                continue;
            }
            for (Message part : holder.getValue()) {
                // The file we show the story from stays here; its marker going is enough for the viewer to lose it.
                if (!part.getUuid().equals(row.file)) {
                    retracted.add(part.getUuid());
                }
            }
        }
        // Whoever is left gets the marker and the file uploaded with the first copy.
        for (Conversation conversation : added) {
            Message[] copy = TextUtils.isEmpty(upload) ? null : storyCopy(conversation, story);
            if (copy == null) {
                return false;
            }
            sends.add(copy);
        }
        if (story != before) {
            ids.putStoryBody(selfId, row.story, Stories.body(story, before.file), story.pinned);
        }
        retractOwn(retracted);
        sendStoryCopies(upload, sends);
        return true;
    }

    /** Whether a story goes to someone who has no file of it now. */
    private static boolean addsSomeone(Map<Conversation, List<Message>> holders, List<Conversation> recipients) {
        for (Conversation conversation : recipients) {
            boolean hasFile = false;
            for (Message part : holders.containsKey(conversation) ? holders.get(conversation) : java.util.Collections.<Message>emptyList()) {
                hasFile |= isMedia(part);
            }
            if (!hasFile) {
                return true;
            }
        }
        return false;
    }

    /**
     * Who a story goes to, from Telegram's privacy rules: our contacts, less those left out, our close friends, or the
     * people chosen. Fills {@code recipients} with the chats of those who take stories and counts the others in
     * {@code skipped}, and puts who the rules named in {@code people} (see {@link Stories#people}). Returns the
     * audience, or null for one Phogram does not post to: everyone, or a chat's members.
     */
    private String storyAudience(List<TLRPC.InputPrivacyRule> rules, List<Conversation> recipients, int[] skipped, String[] people) {
        String audience = null;
        Set<Long> chosen = new java.util.HashSet<>();
        Set<Long> excluded = new java.util.HashSet<>();
        for (TLRPC.InputPrivacyRule rule : rules) {
            if (rule instanceof TLRPC.TL_inputPrivacyValueAllowContacts && audience == null) {
                audience = Stories.AUDIENCE_CONTACTS;
            } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowCloseFriends && audience == null) {
                // Only the kind goes in the marker; who is a close friend stays on this device.
                audience = Stories.AUDIENCE_CLOSE_FRIENDS;
                chosen.addAll(storyPeople(PREFERENCE_CLOSE_FRIENDS));
            } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowUsers && audience == null) {
                audience = Stories.AUDIENCE_SELECTED;
                chosen.addAll(userIds(((TLRPC.TL_inputPrivacyValueAllowUsers) rule).users));
            } else if (rule instanceof TLRPC.TL_inputPrivacyValueDisallowUsers) {
                excluded.addAll(userIds(((TLRPC.TL_inputPrivacyValueDisallowUsers) rule).users));
            } else {
                return null;
            }
        }
        if (audience == null) {
            return null;
        }
        // Kept here only, so Telegram's privacy screen shows them again; close friends are a list of their own.
        people[0] = Stories.people(Stories.AUDIENCE_SELECTED.equals(audience) ? chosen : java.util.Collections.emptySet(),
                Stories.AUDIENCE_CONTACTS.equals(audience) ? excluded : java.util.Collections.emptySet());
        List<Contact> candidates = new ArrayList<>();
        for (Contact contact : rosterContacts()) {
            long peerId = peerId(contact);
            // Someone blocked never gets our stories, as in Telegram.
            if (contact.showInContactList() && !contact.isBlocked() && !excluded.contains(peerId)
                    && (Stories.AUDIENCE_CONTACTS.equals(audience) || chosen.contains(peerId))) {
                candidates.add(contact);
            }
        }
        for (Contact contact : candidates) {
            Conversation conversation = announcedEverywhere(contact, Stories.FEATURE, PREFERENCE_STORIES_PEER)
                    ? conversation(peerId(contact)) : null;
            if (conversation != null) {
                recipients.add(conversation);
            } else {
                skipped[0]++;
            }
        }
        return audience;
    }

    private List<Long> userIds(List<TLRPC.InputUser> users) {
        ArrayList<Long> result = new ArrayList<>();
        for (TLRPC.InputUser user : users) {
            if (user instanceof TLRPC.TL_inputUser) {
                result.add(user.user_id);
            }
        }
        return result;
    }

    /** The story's marker for this picture or video, taking its size from the file or Telegram's attributes. */
    private static Stories.Story storyOf(TL_stories.TL_stories_sendStory request, String audience, File file, boolean photo,
                                         List<TLRPC.DocumentAttribute> attributes) {
        if (photo) {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            return Stories.of(request, audience, false, bounds.outWidth, bounds.outHeight, 0);
        }
        for (TLRPC.DocumentAttribute attribute : attributes) {
            if (attribute instanceof TLRPC.TL_documentAttributeVideo) {
                return Stories.of(request, audience, true, attribute.w, attribute.h, (int) Math.round(attribute.duration * 1000));
            }
        }
        return null;
    }

    /**
     * Sends a story to everyone after the first, once the first file is uploaded: each gets its marker, then a file
     * message carrying the same encrypted upload and key; an edit's marker alone has no file message. Someone whose
     * keys cannot be had is left out, never sent to without OMEMO. The copies keep no file of their own here, so
     * deleting a chat with one viewer leaves the story.
     */
    private void sendStoryCopies(String upload, List<Message[]> copies) {
        for (Message[] copy : copies) {
            Conversation conversation = (Conversation) copy[0].getConversation();
            whenEncryptionDecided(conversation, copy[0], false, reason -> FileLog.e("cogram: story not sent to a contact: " + reason), () -> {
                if (copy[0].getEncryption() != Message.ENCRYPTION_AXOLOTL) {
                    return;
                }
                service.sendMessage(copy[0]);
                if (copy[1] == null) {
                    return;
                }
                copy[1].setBody(upload);
                copy[1].setEncryption(Message.ENCRYPTION_AXOLOTL);
                service.sendMessage(copy[1]);
            });
        }
    }

    /** A story's file message: looked for in its owner's chat alone, or, for one of ours, in every chat. */
    private Message storyFile(long owner, String uuid) {
        Message file = findMessage(uuid);
        if (file != null || owner == selfId) {
            return file != null ? file : messageWithUuid(uuid);
        }
        String jid = ids.peerJid(owner);
        Account account = account();
        Conversation conversation = jid == null || account == null ? null : service.find(account, Jid.of(jid));
        Message stored = conversation == null ? null : service.databaseBackend.getMessageWithUuidOrRemoteId(conversation, uuid);
        return stored != null && uuid.equals(stored.getUuid()) ? stored : null;
    }

    /**
     * A story's file as Telegram's media. The marker gives the size and length, so a picture shows as a photo and a
     * video lays out before either is downloaded.
     */
    private TLRPC.MessageMedia storyMedia(long owner, String fileUuid, Stories.Story story, int date) {
        Message file = storyFile(owner, fileUuid);
        if (file == null) {
            return null;
        }
        int messageId = ids.messageId(file.getUuid(), file.getTimeSent());
        TLRPC.MessageMedia media = media(file, messageId, date);
        if (story.video) {
            if (media.document == null) {
                return null;
            }
            TLRPC.DocumentAttribute video = null;
            for (TLRPC.DocumentAttribute attribute : media.document.attributes) {
                if (attribute instanceof TLRPC.TL_documentAttributeVideo) {
                    video = attribute;
                }
            }
            if (video == null) {
                // A file whose type the link did not tell is still played as the video the marker says it is.
                video = new TLRPC.TL_documentAttributeVideo();
                media.document.attributes.add(video);
                media.document.mime_type = "video/mp4";
            }
            video.w = story.width;
            video.h = story.height;
            if (story.durationMs > 0) {
                video.duration = story.durationMs / 1000.0;
            }
            return media;
        }
        if (media.photo != null) {
            return media;
        }
        long id = mediaId(messageId);
        TLRPC.TL_photo photo = new TLRPC.TL_photo();
        photo.id = id;
        photo.access_hash = id;
        photo.file_reference = new byte[0];
        photo.date = date;
        photo.dc_id = PHOTO_DC_ID;
        addPhotoSizes(photo, story.width, story.height, (int) Math.min(Integer.MAX_VALUE, media.document != null ? media.document.size : 0));
        TLRPC.TL_messageMediaPhoto photoMedia = new TLRPC.TL_messageMediaPhoto();
        photoMedia.photo = photo;
        photoMedia.flags = TLObject.FLAG_0;
        // Telegram's parser fills in the file locations its loaders use.
        SerializedData data = serialize(photoMedia);
        return TLRPC.MessageMedia.TLdeserialize(data, data.readInt32(false), false);
    }

    /** Corrects one of our text messages (XEP-0308), which the other side shows as edited. */
    @Override
    public synchronized TLRPC.Updates editText(long userId, int id, String text) {
        Message message = engineMessage(id);
        if (message == null || message.getStatus() == Message.STATUS_RECEIVED || message.getType() != Message.TYPE_TEXT
                || !(message.getConversation() instanceof Conversation)) {
            return null;
        }
        if (message.getEncryption() == Message.ENCRYPTION_NONE && !mayGoUnencrypted((Conversation) message.getConversation())) {
            // Sent open when the user had agreed to it, which has ended since: the new text does not follow it.
            return null;
        }
        if (message.getEncryption() == Message.ENCRYPTION_AXOLOTL && awaitsDeviceAnswer((Conversation) message.getConversation())) {
            throw new CogramGateway.GatewayError(CogramGateway.ERROR_DEVICE_NEW);
        }
        Quote quote = Quote.of(message.getBody());
        String body = text;
        if (quote != null && quotedMessageId(message, quote) != 0) {
            // A reply keeps its quote, which is what marks it as a reply.
            body = message.getBody().substring(0, message.getBody().length() - quote.text.length()) + text;
        }
        String previousUuid = message.getUuid();
        message.putEdited(new Message.BodyVersion(body, message.getEncryption(), null));
        service.updateMessage(message, previousUuid);
        service.sendMessage(message);
        snapshots.put(id, snapshot(message));
        TLRPC.Message tl = toTl(message, userId);
        tl.edit_date = now();
        return editUpdate(tl);
    }

    /** Sets our reactions to a message (XEP-0444), replacing the ones we gave it before. */
    @Override
    public synchronized TLRPC.Updates react(long userId, int id, List<String> emojis) {
        Message message = engineMessage(id);
        Account account = account();
        if (message == null || account == null) {
            return null;
        }
        account.getXmppConnection().getManager(ReactionManager.class).sendReactions(message, emojis);
        snapshots.put(id, snapshot(message));
        TL_update.TL_updateMessageReactions reactions = new TL_update.TL_updateMessageReactions();
        reactions.peer = peerOf(userId, isRoom(message));
        reactions.msg_id = id;
        reactions.reactions = reactionsOf(message);
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(reactions);
        updates.date = now();
        return updates;
    }

    /**
     * Deletes messages here, and for our own messages also on the other side when Telegram asks to
     * delete for both (XEP-0424). XMPP lets no one retract a message someone else sent.
     */
    @Override
    public synchronized TLRPC.TL_messages_affectedMessages deleteMessages(List<Integer> messageIds, boolean revoke) {
        deleteEngineMessages(messageIds, revoke);
        pts += messageIds.size();
        savePts();
        TLRPC.TL_messages_affectedMessages affected = new TLRPC.TL_messages_affectedMessages();
        affected.pts = pts;
        affected.pts_count = messageIds.size();
        return affected;
    }

    private void deleteEngineMessages(List<Integer> messageIds, boolean revoke) {
        Account account = account();
        ModerationManager moderation = account == null ? null : account.getXmppConnection().getManager(ModerationManager.class);
        for (int id : messageIds) {
            Message message = engineMessage(id);
            if (message == null || moderation == null) {
                continue;
            }
            if (revoke && message.getStatus() != Message.STATUS_RECEIVED) {
                moderation.retractOwn(message);
            } else if (revoke && isRoom(message) && canModerate((Conversation) message.getConversation())
                    && message.getServerMsgId() != null) {
                moderation.moderate(message);
            } else {
                moderation.deleteLocally(message);
            }
            snapshots.remove(id);
        }
        // Telegram removes them itself once this returns.
        pendingDeletes.removeAll(messageIds);
    }

    private static boolean canModerate(Conversation room) {
        MucOptions options = room.getMucOptions();
        return options.moderation() && isAdmin(options.getSelf().getAffiliation());
    }

    @Override
    public synchronized TLRPC.TL_messages_affectedMessages deleteRoomMessages(long channelId, List<Integer> messageIds) {
        deleteEngineMessages(messageIds, true);
        int channelPts = channelPts(channelId);
        for (int a = 0; a < messageIds.size(); a++) {
            channelPts = nextChannelPts(channelId);
        }
        TLRPC.TL_messages_affectedMessages affected = new TLRPC.TL_messages_affectedMessages();
        affected.pts = channelPts;
        affected.pts_count = messageIds.size();
        return affected;
    }

    @Override
    public synchronized List<TLRPC.Chat> roomChats() {
        ArrayList<TLRPC.Chat> rooms = new ArrayList<>();
        if (service != null) {
            for (Conversation conversation : chats()) {
                if (isRoom(conversation)) {
                    rooms.add(roomChat(conversation));
                }
            }
        }
        return rooms;
    }

    private Conversation room(long channelId) {
        Conversation conversation = conversation(channelId);
        return conversation != null && isRoom(conversation) ? conversation : null;
    }

    @Override
    public synchronized TLRPC.TL_messages_chatFull fullRoom(long channelId) {
        Conversation room = room(channelId);
        if (room == null) {
            return null;
        }
        prepareKeys(room, true);
        MucOptions options = room.getMucOptions();
        List<MucOptions.User> members = roomMembers(room);
        int admins = 0;
        for (MucOptions.User member : members) {
            if (isAdmin(member.getAffiliation())) {
                admins++;
            }
        }
        List<Message> messages = loadedMessages(room);
        int top = messages.isEmpty() ? 0 : ids.messageId(messages.get(messages.size() - 1).getUuid(), messages.get(messages.size() - 1).getTimeSent());
        Message firstUnread = room.getFirstUnreadMessage();
        TLRPC.TL_channelFull full = new TLRPC.TL_channelFull();
        full.id = channelId;
        // The subject is what XMPP clients show atop a room, and admins may change it.
        String about = options.getSubject();
        full.about = about == null ? "" : about;
        full.participants_count = members.size();
        full.admins_count = admins;
        full.read_inbox_max_id = firstUnread == null ? top : ids.messageId(firstUnread.getUuid(), firstUnread.getTimeSent()) - 1;
        // As in Telegram's groups, our message counts as read once any other member has read it.
        full.read_outbox_max_id = ids.roomReadMax(channelId);
        full.unread_count = room.unreadCount();
        full.chat_photo = new TLRPC.TL_photoEmpty();
        String avatar = options.getAvatar();
        if (avatar != null && FileBackend.getAvatarFile(context, avatar).exists()) {
            full.chat_photo = photo(avatar);
        }
        full.notify_settings = new TLRPC.TL_peerNotifySettings();
        full.pts = channelPts(channelId);
        full.can_view_participants = true;
        full.available_reactions = new TLRPC.TL_chatReactionsAll();
        full.flags = TLObject.FLAG_0 | TLObject.FLAG_1 | TLObject.FLAG_3 | TLObject.FLAG_30;
        TLRPC.TL_messages_chatFull result = new TLRPC.TL_messages_chatFull();
        result.full_chat = full;
        result.chats.add(roomChat(room));
        result.users.addAll(users());
        return result;
    }

    private TLRPC.ChannelParticipant participant(MucOptions.User member, boolean selfOwner, boolean moderation) {
        boolean self = isSelf(member);
        long id = self ? selfId : memberUser(member).id;
        TLRPC.ChannelParticipant participant;
        if (member.getAffiliation() == Affiliation.OWNER) {
            participant = new TLRPC.TL_channelParticipantCreator();
            participant.admin_rights = adminRights(true, moderation);
        } else if (member.getAffiliation() == Affiliation.ADMIN) {
            participant = new TLRPC.TL_channelParticipantAdmin();
            participant.admin_rights = adminRights(false, moderation);
            participant.can_edit = selfOwner;
            participant.promoted_by = selfId;
            participant.self = self;
            participant.date = now();
        } else if (self) {
            participant = new TLRPC.TL_channelParticipantSelf();
            participant.date = now();
        } else {
            participant = new TLRPC.TL_channelParticipant();
            participant.date = now();
        }
        participant.user_id = id;
        participant.peer = peerUser(id);
        return participant;
    }

    @Override
    public synchronized TLRPC.TL_channels_channelParticipants roomParticipants(long channelId, TLRPC.ChannelParticipantsFilter filter, int offset, int limit) {
        TLRPC.TL_channels_channelParticipants result = new TLRPC.TL_channels_channelParticipants();
        Conversation room = room(channelId);
        // Banned people come from roomBanned, which asks the server.
        if (room == null || filter instanceof TLRPC.TL_channelParticipantsKicked || filter instanceof TLRPC.TL_channelParticipantsBanned) {
            return result;
        }
        String query = filter instanceof TLRPC.TL_channelParticipantsSearch ? filter.q.toLowerCase(Locale.ROOT) : null;
        boolean selfOwner = room.getMucOptions().getSelf().getAffiliation() == Affiliation.OWNER;
        ArrayList<TLRPC.ChannelParticipant> matching = new ArrayList<>();
        for (MucOptions.User member : roomMembers(room)) {
            if (filter instanceof TLRPC.TL_channelParticipantsAdmins && !isAdmin(member.getAffiliation())) {
                continue;
            }
            TLRPC.ChannelParticipant participant = participant(member, selfOwner, room.getMucOptions().moderation());
            if (query != null) {
                TLRPC.User user = user(participant.user_id);
                if (user == null || !(user.first_name + " " + user.username).toLowerCase(Locale.ROOT).contains(query)) {
                    continue;
                }
            }
            matching.add(participant);
        }
        result.count = matching.size();
        result.participants.addAll(matching.subList(Math.min(offset, matching.size()), Math.min(offset + limit, matching.size())));
        result.users.addAll(users());
        return result;
    }

    @Override
    public synchronized TLRPC.TL_channels_channelParticipant roomParticipant(long channelId, long userId) {
        Conversation room = room(channelId);
        if (room == null) {
            return null;
        }
        boolean selfOwner = room.getMucOptions().getSelf().getAffiliation() == Affiliation.OWNER;
        for (MucOptions.User member : roomMembers(room)) {
            TLRPC.ChannelParticipant participant = participant(member, selfOwner, room.getMucOptions().moderation());
            if (participant.user_id == userId) {
                TLRPC.TL_channels_channelParticipant result = new TLRPC.TL_channels_channelParticipant();
                result.participant = participant;
                result.users.addAll(users());
                return result;
            }
        }
        return null;
    }

    @Override
    public synchronized TLObject roomDifference(long channelId, int fromPts) {
        Conversation room = room(channelId);
        int current = channelPts(channelId);
        if (room == null || fromPts >= current) {
            TLRPC.TL_updates_channelDifferenceEmpty empty = new TLRPC.TL_updates_channelDifferenceEmpty();
            empty.pts = current;
            empty.flags = TLObject.FLAG_0;
            empty.isFinal = true;
            return empty;
        }
        TLRPC.TL_updates_channelDifference difference = new TLRPC.TL_updates_channelDifference();
        difference.pts = current;
        difference.flags = TLObject.FLAG_0;
        difference.isFinal = true;
        Set<String> uuids = ids.channelMessagesAfterPts(channelId, fromPts);
        for (Message message : loadedMessages(room)) {
            if (uuids.contains(message.getUuid())) {
                difference.new_messages.add(toTl(message, channelId));
            }
        }
        difference.chats.add(roomChat(room));
        difference.users.addAll(users());
        return difference;
    }

    private static TLRPC.TL_error roomError(String text) {
        TLRPC.TL_error error = new TLRPC.TL_error();
        error.code = 400;
        error.text = text;
        return error;
    }

    private Jid addressOf(long userId) {
        String jid = ids.peerJid(userId);
        return jid == null ? null : Jid.of(jid);
    }

    /** An encrypted room can't include someone who has no keys, or they would read nothing. */
    private boolean allHaveOmemo(Account account, List<Jid> members) {
        AxolotlService axolotl = account.getAxolotlService();
        for (Jid member : members) {
            if (!axolotl.publishesOmemo(member, SESSION_TIMEOUT_MS)) {
                return false;
            }
        }
        return true;
    }

    private static <T> void whenDone(ListenableFuture<T> future, java.util.function.Consumer<T> done, Runnable failed) {
        Futures.addCallback(future, new FutureCallback<T>() {
            @Override
            public void onSuccess(T result) {
                done.accept(result);
            }

            @Override
            public void onFailure(Throwable t) {
                FileLog.e(t);
                failed.run();
            }
        }, MoreExecutors.directExecutor());
    }

    /** The room's banned people as Telegram's removed users, which an admin can unban there. */
    @Override
    public synchronized TLObject roomBanned(long channelId, int offset, int limit) {
        Conversation room = room(channelId);
        Account account = account();
        if (room == null || account == null || !isAdmin(room.getMucOptions().getSelf().getAffiliation())) {
            return new TLRPC.TL_channels_channelParticipants();
        }
        DeferredReply reply = new DeferredReply();
        whenDone(account.getXmppConnection().getManager(MultiUserChatManager.class).fetchOutcasts(room),
                outcasts -> events.execute(() -> {
                    TLRPC.TL_channels_channelParticipants result = new TLRPC.TL_channels_channelParticipants();
                    synchronized (this) {
                        ArrayList<TLRPC.ChannelParticipant> banned = new ArrayList<>();
                        for (MucOptions.User outcast : outcasts) {
                            Jid real = outcast.getRealJid();
                            if (real == null) {
                                continue;
                            }
                            TLRPC.User user = memberUser(real.asBareJid(), null, false);
                            roomUsers.put(user.id, user);
                            TLRPC.TL_channelParticipantBanned participant = new TLRPC.TL_channelParticipantBanned();
                            participant.peer = peerUser(user.id);
                            participant.kicked_by = selfId;
                            participant.date = now();
                            participant.left = true;
                            participant.banned_rights = new TLRPC.TL_chatBannedRights();
                            participant.banned_rights.view_messages = true;
                            banned.add(participant);
                        }
                        result.count = banned.size();
                        result.participants.addAll(banned.subList(Math.min(offset, banned.size()), Math.min(offset + limit, banned.size())));
                        result.users.addAll(users());
                    }
                    reply.complete(result, null);
                }),
                () -> reply.complete(new TLRPC.TL_channels_channelParticipants(), null));
        return reply;
    }

    private void finishWithRoom(DeferredReply reply, long channelId) {
        events.execute(() -> {
            TLRPC.TL_updates updates;
            synchronized (this) {
                updates = emptyRoomUpdates(channelId);
            }
            reply.complete(updates, null);
        });
    }

    private TLRPC.TL_updates emptyRoomUpdates(long channelId) {
        TL_update.TL_updateChannel update = new TL_update.TL_updateChannel();
        update.channel_id = channelId;
        TLRPC.TL_updates updates = roomUpdates(channelId, update);
        updates.users.addAll(users());
        return updates;
    }

    @Override
    public synchronized TLObject createRoom(String title, List<Long> userIds) {
        DeferredReply reply = new DeferredReply();
        Account account = account();
        if (account == null) {
            return null;
        }
        ArrayList<Jid> members = new ArrayList<>();
        for (long userId : userIds) {
            Jid address = addressOf(userId);
            if (address != null) {
                members.add(address.asBareJid());
            }
        }
        outbox.execute(NEW_ROOM_QUEUE, () -> {
            if (!allHaveOmemo(account, members)) {
                reply.complete(null, roomError(ERROR_NO_OMEMO));
                return;
            }
            whenDone(account.getXmppConnection().getManager(MultiUserChatManager.class).createPrivateGroupChat(title, members),
                    created -> events.execute(() -> {
                        TLRPC.TL_messages_invitedUsers result = new TLRPC.TL_messages_invitedUsers();
                        synchronized (this) {
                            long channelId = peerId(created);
                            boolean announced = ids.findMessage(ROOM_CREATED_PREFIX + created.getAddress().asBareJid()) != 0;
                            result.updates = announced ? emptyRoomUpdates(channelId) : channelMessageUpdate(roomCreatedMessage(created));
                            result.updates.users.addAll(users());
                        }
                        reply.complete(result, null);
                    }),
                    () -> reply.complete(null, roomError(ERROR_ROOM_FAILED)));
        });
        return reply;
    }

    @Override
    public synchronized TLObject inviteToRoom(long channelId, List<Long> userIds) {
        Conversation room = room(channelId);
        Account account = account();
        if (room == null || account == null) {
            return null;
        }
        DeferredReply reply = new DeferredReply();
        ArrayList<Jid> members = new ArrayList<>();
        for (long userId : userIds) {
            Jid address = addressOf(userId);
            if (address != null) {
                members.add(address.asBareJid());
            }
        }
        outbox.execute(room.getUuid(), () -> {
            if (room.getNextEncryption() == Message.ENCRYPTION_AXOLOTL && !allHaveOmemo(account, members)) {
                reply.complete(null, roomError(ERROR_NO_OMEMO));
                return;
            }
            for (Jid member : members) {
                service.invite(room, member);
            }
            events.execute(() -> {
                TLRPC.TL_messages_invitedUsers result = new TLRPC.TL_messages_invitedUsers();
                synchronized (this) {
                    result.updates = emptyRoomUpdates(channelId);
                }
                reply.complete(result, null);
            });
        });
        return reply;
    }

    private TLObject changeAffiliation(long channelId, long userId, Affiliation affiliation) {
        Conversation room = room(channelId);
        Jid address = addressOf(userId);
        Account account = account();
        if (room == null || address == null || account == null) {
            return null;
        }
        DeferredReply reply = new DeferredReply();
        whenDone(account.getXmppConnection().getManager(MultiUserChatManager.class).setAffiliation(room, affiliation, address.asBareJid()),
                done -> finishWithRoom(reply, channelId),
                () -> reply.complete(null, roomError(ERROR_NOT_ADMIN)));
        return reply;
    }

    /** XMPP can only remove someone or let them back, so finer restrictions have no meaning here. */
    @Override
    public synchronized TLObject banFromRoom(long channelId, long userId, boolean banned) {
        if (!banned) {
            Conversation room = room(channelId);
            Jid address = addressOf(userId);
            if (room == null || address == null) {
                return null;
            }
            for (MucOptions.User member : roomMembers(room)) {
                Jid real = member.getRealJid();
                if (real != null && real.asBareJid().equals(address.asBareJid()) && member.getAffiliation() != Affiliation.OUTCAST) {
                    // Lifting a ban sets no affiliation, which for a member would end their membership.
                    return emptyRoomUpdates(channelId);
                }
            }
        }
        return changeAffiliation(channelId, userId, banned ? Affiliation.OUTCAST : Affiliation.NONE);
    }

    @Override
    public synchronized TLObject setRoomAdmin(long channelId, long userId, boolean admin) {
        return changeAffiliation(channelId, userId, admin ? Affiliation.ADMIN : Affiliation.MEMBER);
    }

    @Override
    public synchronized TLObject leaveRoom(long channelId) {
        Conversation room = room(channelId);
        if (room == null) {
            return null;
        }
        TLRPC.TL_updates updates = emptyRoomUpdates(channelId);
        for (TLRPC.Chat chat : updates.chats) {
            chat.left = true;
        }
        service.archiveConversation(room);
        return updates;
    }

    @Override
    public synchronized TLObject destroyRoom(long channelId) {
        Conversation room = room(channelId);
        Account account = account();
        if (room == null || account == null) {
            return null;
        }
        DeferredReply reply = new DeferredReply();
        TLRPC.TL_updates updates = emptyRoomUpdates(channelId);
        whenDone(account.getXmppConnection().getManager(MultiUserChatManager.class).destroy(room.getAddress().asBareJid()),
                done -> {
                    service.archiveConversation(room);
                    reply.complete(updates, null);
                },
                () -> reply.complete(null, roomError(ERROR_NOT_ADMIN)));
        return reply;
    }

    private TLObject configureRoom(long channelId, String field, String value, TLObject success) {
        Conversation room = room(channelId);
        Account account = account();
        if (room == null || account == null) {
            return null;
        }
        DeferredReply reply = new DeferredReply();
        Map<String, Object> configuration = new HashMap<>();
        configuration.put(field, value);
        whenDone(account.getXmppConnection().getManager(MultiUserChatManager.class).pushConfiguration(room, configuration),
                done -> {
                    if (success != null) {
                        reply.complete(success, null);
                    } else {
                        finishWithRoom(reply, channelId);
                    }
                },
                () -> reply.complete(null, roomError(ERROR_NOT_ADMIN)));
        return reply;
    }

    @Override
    public synchronized TLObject renameRoom(long channelId, String title) {
        return configureRoom(channelId, "muc#roomconfig_roomname", title, null);
    }

    @Override
    public synchronized TLObject describeRoom(long channelId, String about) {
        Conversation room = room(channelId);
        if (room == null) {
            return null;
        }
        DeferredReply reply = new DeferredReply();
        if (room.getMucOptions().canChangeSubject()) {
            service.pushSubjectToConference(room, about);
            reply.complete(new TLRPC.TL_boolTrue(), null);
        } else {
            reply.complete(null, roomError(ERROR_NOT_ADMIN));
        }
        return reply;
    }

    @Override
    public synchronized TLObject setRoomPhoto(long channelId, File image) {
        Conversation room = room(channelId);
        if (room == null) {
            image.delete();
            return null;
        }
        DeferredReply reply = new DeferredReply();
        service.publishMucAvatar(room, Uri.fromFile(image), new OnAvatarPublication() {
            @Override
            public void onAvatarPublicationSucceeded() {
                image.delete();
                finishWithRoom(reply, channelId);
            }

            @Override
            public void onAvatarPublicationFailed(int res) {
                image.delete();
                reply.complete(null, roomError(ERROR_NOT_ADMIN));
            }
        });
        return reply;
    }

    /**
     * XMPP has no forwarding, so a forwarded message goes out as a copy. Telegram still shows it
     * with the forward header, and a file keeps pointing at the original's copy on this device. Telegram
     * is answered only once the chat's encryption is decided, so what cannot go out is shown as failed.
     */
    @Override
    public synchronized TLObject forward(List<Integer> messageIds, List<Long> randomIds, long toUserId) {
        Conversation conversation = conversation(toUserId);
        if (conversation == null) {
            return null;
        }
        DeferredReply reply = new DeferredReply();
        Message probe = new Message(conversation, "", Message.ENCRYPTION_NONE);
        whenEncryptionDecided(conversation, probe, reason -> reply.complete(null, roomError(reason)), () -> {
            ArrayList<Runnable> sends = new ArrayList<>();
            TLRPC.Updates updates;
            try {
                updates = forwardCopies(conversation, messageIds, randomIds, toUserId, probe.getEncryption(), sends);
            } catch (RuntimeException e) {
                FileLog.e(e);
                reply.complete(null, roomError(ERROR_SEND_FAILED));
                return;
            }
            // Here already, without queueing again, so what the user sends next stays after them.
            for (Runnable send : sends) {
                send.run();
            }
            reply.complete(updates, null);
        });
        return reply;
    }

    /** Makes the copies and tells Telegram about them; sending them is left to the caller, without the lock. */
    private synchronized TLRPC.Updates forwardCopies(Conversation conversation, List<Integer> messageIds, List<Long> randomIds,
                                                     long toUserId, int encryption, List<Runnable> sends) {
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        for (int a = 0; a < messageIds.size() && a < randomIds.size(); a++) {
            Message original = engineMessage(messageIds.get(a));
            if (original == null) {
                continue;
            }
            TLRPC.Message originalTl = toTl(original, peerOf(original));
            Message copy;
            if (isMedia(original)) {
                File source = service.getFileBackend().getFile(original);
                if (!source.exists()) {
                    continue;
                }
                File upload = new File(context.getCacheDir(), FORWARD_COPY + java.util.UUID.randomUUID());
                try {
                    copyFile(source, upload);
                } catch (Exception e) {
                    FileLog.e(e);
                    upload.delete();
                    continue;
                }
                Message file = new Message(conversation, "", encryption);
                file.setCounterpart(conversation.getNextCounterpart());
                file.setType(original.getType() == Message.TYPE_IMAGE ? Message.TYPE_IMAGE : Message.TYPE_FILE);
                ids.messageId(file.getUuid(), file.getTimeSent());
                String mime = original.getMimeType();
                sends.add(() -> service.attachFile(file, Uri.fromFile(upload), mime, upload::delete, () -> FileLog.e("cogram: could not forward a file")));
                copy = file;
            } else {
                String text = shownText(original);
                if (text == null || TEXT_UNREADABLE.equals(textOf(original)) || isForeignFile(original)) {
                    continue;
                }
                Message message = new Message(conversation, text, encryption);
                ids.messageId(message.getUuid(), message.getTimeSent());
                sends.add(() -> service.sendMessage(message));
                copy = message;
            }
            int id = ids.messageId(copy.getUuid(), copy.getTimeSent());
            TLRPC.TL_message tl = new TLRPC.TL_message();
            tl.id = id;
            tl.out = true;
            tl.date = (int) (copy.getTimeSent() / 1000);
            tl.message = originalTl.message;
            tl.media = originalTl.media;
            boolean room = isRoom(conversation);
            tl.peer_id = peerOf(toUserId, room);
            tl.from_id = peerUser(selfId);
            tl.dialog_id = room ? -toUserId : toUserId;
            TLRPC.TL_messageFwdHeader header = new TLRPC.TL_messageFwdHeader();
            header.from_id = originalTl.from_id;
            header.date = originalTl.date;
            header.flags |= TLObject.FLAG_0;
            tl.fwd_from = header;
            tl.flags = TLObject.FLAG_8 | TLObject.FLAG_9 | TLObject.FLAG_2;
            snapshots.put(id, snapshot(copy));
            if (!(tl.media instanceof TLRPC.TL_messageMediaEmpty)) {
                storeSentMedia(id, tl.media);
            }
            TL_update.TL_updateMessageID messageId = new TL_update.TL_updateMessageID();
            messageId.id = id;
            messageId.random_id = randomIds.get(a);
            if (room) {
                TLRPC.TL_updates channelUpdates = channelMessageUpdate(tl);
                updates.updates.add(messageId);
                updates.updates.addAll(channelUpdates.updates);
                if (updates.chats.isEmpty()) {
                    updates.chats.addAll(channelUpdates.chats);
                }
                continue;
            }
            pts++;
            savePts();
            ids.setMessagePts(id, pts);
            TL_update.TL_updateNewMessage newMessage = new TL_update.TL_updateNewMessage();
            newMessage.message = tl;
            newMessage.pts = pts;
            newMessage.pts_count = 1;
            updates.updates.add(messageId);
            updates.updates.add(newMessage);
        }
        updates.date = now();
        return updates;
    }

    private static void copyFile(File source, File target) throws java.io.IOException {
        // The plain content, so a file kept encrypted is not sent as its encrypted bytes.
        try (java.io.InputStream in = eu.siacs.conversations.persistance.FileCodec.openForRead(source);
             java.io.OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
    }

    /** Returns when the contact read the message, or 0 when it happened while the app was closed. */
    @Override
    public synchronized int readDate(long userId, int id) {
        return ids.readDate(userId, id);
    }

    /** Telegram fetches replied messages it has not loaded, to show them in reply headers. */
    @Override
    public synchronized List<TLRPC.Message> messages(List<Integer> messageIds) {
        ArrayList<TLRPC.Message> result = new ArrayList<>();
        for (int id : messageIds) {
            Message message = engineMessage(id);
            if (message != null && message.getConversation() instanceof Conversation) {
                result.add(toTl(message, peerOf(message)));
            }
        }
        return result;
    }

    @Override
    public void setTyping(long userId, TLRPC.SendMessageAction action) {
        chatStates.send(userId, action);
    }

    @Override
    public synchronized void writingInRoom(long channelId) {
        Conversation room = room(channelId);
        if (room != null) {
            prepareKeys(room, false);
        }
    }

    /**
     * Gets the members' keys before the user sends, so the first message to a large room does not wait for them.
     * With refresh, also looks for devices members added, which stops while a message is being sent.
     */
    private void prepareKeys(Conversation room, boolean refresh) {
        room.getAccount().getAxolotlService().prepareInBackground(room, () -> refresh && !sendTimings.isSending());
    }

    @Override
    public synchronized TLRPC.TL_messages_affectedMessages markRead(long userId, int maxId) {
        Conversation conversation = conversation(userId);
        if (conversation != null) {
            service.sendReadMarker(conversation, null);
        }
        TLRPC.TL_messages_affectedMessages affected = new TLRPC.TL_messages_affectedMessages();
        if (conversation != null && isRoom(conversation)) {
            // Telegram answers a group read with no pts, so moving the chats' pts here left a gap
            // that held back every later message until something asked for the difference.
            affected.pts = pts;
            affected.pts_count = 0;
            return affected;
        }
        pts++;
        savePts();
        affected.pts = pts;
        affected.pts_count = 1;
        return affected;
    }

    @Override
    public synchronized List<TLRPC.Message> messagesAfter(int afterPts) {
        ArrayList<TLRPC.Message> result = new ArrayList<>();
        Set<String> uuids = ids.messagesAfterPts(afterPts);
        for (Conversation conversation : chats()) {
            for (Message message : loadedMessages(conversation)) {
                if (uuids.contains(message.getUuid())) {
                    result.add(toTl(message, peerId(conversation)));
                }
            }
        }
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("cogram: difference after pts " + afterPts + " current = " + pts + " messages = " + result.size());
        }
        return result;
    }

    @Override
    public synchronized int pts() {
        return pts;
    }

    @Override
    public synchronized int nextPts() {
        pts++;
        savePts();
        return pts;
    }

    @Override
    public int reserveMessageId(String key, long timeMillis) {
        // The key never matches an engine message's uuid, so history and updates leave these ids alone.
        return ids.messageId(key, timeMillis);
    }

    @Override
    public synchronized void signOut() {
        signedOut = true;
        outbox.stop();
        listener = null;
        if (service != null && calls != null) {
            service.removeRtpConnectionUpdateListener(calls);
            calls = null;
        }
        if (service != null) {
            for (Account account : new ArrayList<>(service.getAccounts())) {
                service.deleteAccount(account);
            }
            // The engine lives on, and would go on calling this backend beside the one of the next sign-in.
            service.removeOnConversationListChangedListener(conversationListener);
            service.removeOnRosterUpdateListener(rosterListener);
            service.setOnMessageChangeListener(null);
            DisplayedManager.roomReadListener = null;
            eu.siacs.conversations.xmpp.manager.ChatStateManager.incomingListener = null;
            PubSubManager.appEvents = null;
            eu.siacs.conversations.utils.MessageAttachments.setListener(null);
            context.unbindService(connection);
            service = null;
        }
        preferences.edit().clear().apply();
        ids.erase(context);
    }
}
