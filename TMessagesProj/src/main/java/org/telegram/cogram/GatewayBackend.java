package org.telegram.cogram;

import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stories;

import java.util.Collections;
import java.util.List;

/**
 * Source of chat data behind {@link CogramGateway}. The demo backend proves the Telegram UI runs
 * without its network layer, and {@link XmppBackend} serves real chats.
 */
public interface GatewayBackend {

    interface UpdatesListener {
        void onUpdates(TLRPC.Updates updates);
    }

    /** Runs the task once the backend can answer requests. */
    void whenReady(Runnable runnable);

    /**
     * Runs a task that reads no stored text, such as a call's, once the backend is connected, also while the app's
     * lock keeps that text shut.
     */
    default void whenConnected(Runnable runnable) {
        whenReady(runnable);
    }

    void setUpdatesListener(UpdatesListener listener);

    TLRPC.User selfUser();

    List<TLRPC.User> users();

    List<TLRPC.Dialog> dialogs();

    List<TLRPC.Message> topMessages();

    /** Returns messages of a chat, newest first. A zero offsetId starts from the newest message. */
    List<TLRPC.Message> history(long userId, int offsetId, int addOffset, int limit, int maxId, int minId);

    /** Returns the response, which may be a {@link DeferredReply} that completes once the message is really sent. */
    TLObject sendText(long userId, String text, int replyToId, long randomId);

    /** A reply to one of this person's stories; a backend without stories sends the text alone. */
    default TLObject sendStoryReply(long userId, String text, int storyId, long randomId) {
        return sendText(userId, text, 0, randomId);
    }

    TLRPC.TL_messages_affectedMessages markRead(long userId, int maxId);

    /** What the user is doing in a private chat (typing, recording, sending a file), for the other side to see. */
    default void setTyping(long userId, TLRPC.SendMessageAction action) {
    }

    /** The user began to write in a room; the others are not told, but its keys can be got ready. */
    default void writingInRoom(long channelId) {
    }

    int pts();

    /**
     * Takes the next pts for an update the gateway makes itself (the assistant's messages). Private chats share
     * one pts sequence in Telegram, so it comes from the same counter as the backend's own updates.
     */
    int nextPts();

    /** A message id for a message the gateway keeps itself, from the backend's id space so ids never collide. */
    int reserveMessageId(String key, long timeMillis);

    /** Returns messages already sent as updates after the given pts, for an app that missed them. */
    default List<TLRPC.Message> messagesAfter(int pts) {
        return Collections.emptyList();
    }

    /** Removes the account and everything kept for it, after the user logs out. */
    default void signOut() {
    }

    /**
     * Publishes a post of ours with these files and caption, or text alone (no files, sent with randomId); returns
     * null, deleting the files, when this backend has no posts or the post is not one it publishes.
     */
    default TLObject publishPost(List<Posts.Upload> uploads, String caption, List<TLRPC.MessageEntity> entities, long randomId) {
        for (Posts.Upload upload : uploads) {
            upload.file.delete();
        }
        return null;
    }

    /** Writes a comment in a post's thread, or returns null when this backend has no posts. */
    default TLObject sendComment(int threadId, String text, long randomId) {
        return null;
    }

    /** A posts channel (the feed, or a person's own posts) as Telegram is given it, or null for any other id. */
    default TLRPC.Chat postsChannel(long channelId) {
        return null;
    }

    /** Answers Telegram's requests for the feed of posts, or returns null for any other request. */
    default TLObject posts(TLObject request) {
        return null;
    }

    /** Answers one of Telegram's story requests, or returns null when this backend has no answer for it. */
    default TLObject stories(TLObject request) {
        return null;
    }

    /** Telegram's devices page (sessions), answered from our own account's devices; null for other requests. */
    default TLObject devices(TLObject request) {
        return null;
    }

    /** Posts a story with an uploaded picture or video, or returns null when this backend has no stories. */
    default TLObject sendStory(java.io.File file, String mime, boolean photo, List<TLRPC.DocumentAttribute> attributes,
                               TL_stories.TL_stories_sendStory request) {
        file.delete();
        return null;
    }

    default TLRPC.User user(long userId) {
        for (TLRPC.User user : users()) {
            if (user.id == userId) {
                return user;
            }
        }
        return null;
    }

    /** Returns part of a profile photo's file, or null when the photo is unknown. */
    default TLRPC.TL_upload_file photoFile(long photoId, long offset, int limit) {
        return null;
    }

    default TLRPC.UserFull fullUser(long userId) {
        TLRPC.TL_userFull full = new TLRPC.TL_userFull();
        full.id = userId;
        full.settings = new TLRPC.TL_peerSettings();
        full.notify_settings = new TLRPC.TL_peerNotifySettings();
        return full;
    }

    default List<TLRPC.Photo> userPhotos(long userId) {
        return Collections.emptyList();
    }

    default TLRPC.User updateName(String firstName, String lastName) {
        return selfUser();
    }

    /** Sets the account's profile photo, and returns it, or null when it could not be published. */
    default TLRPC.Photo updatePhoto(byte[] image) {
        return null;
    }

    /**
     * Makes the server show the profile photo only to those chosen (CogramGateway.PRIVACY_*), then answers with
     * {@code applied}; with an error when it could not.
     */
    default TLObject setPhotoPrivacy(int mode, java.util.function.Supplier<TLObject> applied) {
        return applied.get();
    }

    /** Returns the user's full user@server address, or null for a user the backend does not know. */
    default String address(long userId) {
        return null;
    }

    default List<TLRPC.TL_contact> contacts() {
        return Collections.emptyList();
    }

    default List<TLRPC.User> search(String query) {
        return Collections.emptyList();
    }

    /** Returns the user with this username or address, or null when there is none. */
    default TLRPC.User resolve(String username) {
        return null;
    }

    default TLRPC.User addContact(long userId, String firstName, String lastName) {
        return null;
    }

    default void deleteContact(long userId) {
    }

    default void setBlocked(long userId, boolean blocked) {
    }

    default TLRPC.PeerSettings peerSettings(long userId) {
        return new TLRPC.TL_peerSettings();
    }

    /** Returns call entries across all chats, newest first, older than offsetId when it is not zero. */
    default List<TLRPC.Message> callHistory(int offsetId, int limit) {
        return Collections.emptyList();
    }

    default TLRPC.Updates editText(long userId, int id, String text) {
        return null;
    }

    default TLRPC.Updates react(long userId, int id, List<String> emojis) {
        return null;
    }

    default TLRPC.TL_messages_affectedMessages deleteMessages(List<Integer> ids, boolean revoke) {
        return null;
    }

    default TLObject forward(List<Integer> ids, List<Long> randomIds, long toUserId) {
        return null;
    }

    /** Returns when the other side read a message of ours, or 0 when that is not known. */
    default int readDate(long userId, int id) {
        return 0;
    }

    /** Who read a message of ours in a room, with when; Telegram shows them under "Seen by". */
    default List<TLRPC.TL_readParticipantDate> roomReaders(long channelId, int id) {
        return Collections.emptyList();
    }

    /** Who reacted to a message, with which emoji (all of them when {@code only} is null). */
    default TLObject reactionsList(long peerId, int id, String only) {
        return null;
    }

    /** Sends a photo or video to be seen once ({@code seconds} is Telegram's view-once value) or for some seconds. */
    default TLObject sendTimedFile(long userId, java.io.File file, String mime, List<TLRPC.DocumentAttribute> attributes,
                                   boolean photo, long randomId, String caption, int seconds) {
        file.delete();
        return null;
    }

    /** Telegram opened these messages' content: a voice message played, a timed file seen. */
    default TLObject readContents(List<Integer> messageIds) {
        return null;
    }

    default TLObject sendTodo(long userId, TLRPC.TodoList todo, long randomId) {
        return null;
    }

    /** Marks tasks of a checklist done or undone. */
    default TLObject toggleTodo(int listId, List<Integer> done, List<Integer> undone) {
        return null;
    }

    default TLObject appendTodo(int listId, List<TLRPC.TodoItem> added) {
        return null;
    }

    default TLObject sendPoll(long peerId, TLRPC.Poll poll, List<Integer> correct, String solution, String description, long randomId) {
        return null;
    }

    /** Votes in a poll, or takes the vote back when no answer is given. */
    default TLObject votePoll(int messageId, List<byte[]> options) {
        return null;
    }

    /** Stops a poll of ours, after which nobody can vote. */
    default TLObject closePoll(int messageId) {
        return null;
    }

    /** A poll's results as they are now, as an update. */
    default TLObject pollResults(int messageId) {
        return null;
    }

    /** Who voted in a poll, for one answer or for any, a page at a time. */
    default TLObject pollVotes(int messageId, byte[] option, String offset, int limit) {
        return null;
    }

    /** The user agrees to send to the devices a contact has now, the new ones too. */
    default void acceptNewDevices(long userId) {
    }

    /** Lets messages to this contact or room go unencrypted for as long as they cannot be encrypted. */
    default void allowUnencrypted(long dialogId) {
    }

    /** A device messages to someone are encrypted for, by its key's fingerprint. */
    final class DeviceKey {
        /** The user compared the fingerprint. */
        static final int VERIFIED = 0;
        /** Encrypted for without that, as a first device is. */
        static final int TRUSTED = 1;
        static final int REFUSED = 2;

        static final int SCAN_VERIFIED = 0;
        /** The code's devices are verified, and we encrypt for others that it does not name. */
        static final int SCAN_OTHERS_LEFT = 1;
        /** None of the devices we encrypt for is in the code, as when someone stands between. */
        static final int SCAN_NO_MATCH = 2;
        static final int SCAN_WRONG_PERSON = 3;
        static final int SCAN_NOT_CODE = 4;
        /** Kept for the first encrypted message, as no device of theirs is known yet. */
        static final int SCAN_SAVED = 5;

        final String fingerprint;
        final boolean verified;
        final boolean trusted;
        final boolean thisDevice;

        DeviceKey(String fingerprint, boolean verified, boolean trusted, boolean thisDevice) {
            this.fingerprint = fingerprint;
            this.verified = verified;
            this.trusted = trusted;
            this.thisDevice = thisDevice;
        }
    }

    /** The devices in use of a contact, or of our account with this one first. */
    default List<DeviceKey> deviceKeys(long userId) {
        return java.util.Collections.emptyList();
    }

    default void trustDevice(String fingerprint, int trust) {
    }

    /** What our QR code says: our address and the fingerprints of our devices; null when not known. */
    default String ownDevicesCode() {
        return null;
    }

    /** Verifies someone's devices by the QR code their phone shows, and returns what came of it. */
    default int verifyDevices(long userId, String code) {
        return DeviceKey.SCAN_NOT_CODE;
    }

    /** Whether a room keeps its members' addresses hidden, so its readers cannot be known. */
    default boolean roomReadersUnknown(long channelId) {
        return false;
    }

    default List<TLRPC.Message> messages(List<Integer> ids) {
        return Collections.emptyList();
    }

    /**
     * Returns part of a file in a chat, a {@link DeferredReply} when the file must be fetched first, or
     * null when there is no such file.
     */
    default TLObject mediaFile(long mediaId, long offset, int limit) {
        return null;
    }

    /**
     * Sends a file Telegram uploaded with its caption (or none), and returns the updates that tell Telegram it was
     * sent. album names the album the file is sent in, the same for each of its files, or is null for a file alone.
     */
    default TLObject sendFile(long userId, java.io.File file, String mime, List<TLRPC.DocumentAttribute> attributes, boolean photo, long randomId, String caption, String album) {
        file.delete();
        return null;
    }

    /** Sends again a file Telegram already has from a chat, which it names by its media id instead of uploading it. */
    default TLObject resendMedia(long userId, long mediaId, long randomId, String caption, String album) {
        return null;
    }

    /** XMPP rooms, each shown as a supergroup. */
    default List<TLRPC.Chat> roomChats() {
        return Collections.emptyList();
    }

    default TLRPC.TL_messages_chatFull fullRoom(long channelId) {
        return null;
    }

    default TLRPC.TL_channels_channelParticipants roomParticipants(long channelId, TLRPC.ChannelParticipantsFilter filter, int offset, int limit) {
        return null;
    }

    default TLRPC.TL_channels_channelParticipant roomParticipant(long channelId, long userId) {
        return null;
    }

    default TLObject roomDifference(long channelId, int fromPts) {
        return null;
    }

    default TLRPC.TL_messages_affectedMessages deleteRoomMessages(long channelId, List<Integer> ids) {
        return null;
    }

    default TLObject createRoom(String title, List<Long> userIds) {
        return null;
    }

    default TLObject inviteToRoom(long channelId, List<Long> userIds) {
        return null;
    }

    default TLObject banFromRoom(long channelId, long userId, boolean banned) {
        return null;
    }

    default TLObject setRoomAdmin(long channelId, long userId, boolean admin) {
        return null;
    }

    default TLObject leaveRoom(long channelId) {
        return null;
    }

    default TLObject destroyRoom(long channelId) {
        return null;
    }

    default TLObject renameRoom(long channelId, String title) {
        return null;
    }

    default TLObject describeRoom(long channelId, String about) {
        return null;
    }

    default TLObject setRoomPhoto(long channelId, java.io.File image) {
        return null;
    }

    /** Returns the engine's call handling, or null when the backend has no calls. */
    default XmppCalls calls() {
        return null;
    }

    /** Runs once a chat's history is there to read, which may first need fetching from the server. */
    default void whenHistoryReady(long peerId, Runnable ready) {
        ready.run();
    }

    /** Whether this peer is someone Telegram may open a chat with even before any message exists. */
    default boolean isKnownUser(long peerId) {
        return false;
    }

    /** People banned from a room, shown as the room's removed users. */
    default TLObject roomBanned(long channelId, int offset, int limit) {
        return new TLRPC.TL_channels_channelParticipants();
    }
}
