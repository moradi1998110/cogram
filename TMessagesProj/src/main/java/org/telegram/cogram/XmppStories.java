package org.telegram.cogram;

import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import eu.siacs.conversations.entities.Message;

/**
 * Telegram's stories from the XMPP chats: finds the stories' messages (see {@link Stories}), keeps them in
 * {@link XmppIdMap}, keeps them out of the chats and answers Telegram's story requests with them.
 */
final class XmppStories {

    /** What the backend knows that stories need. */
    interface Host {
        long selfId();

        /** Whose story a message of a one-to-one chat would be: the contact's or ours. 0 for any other message. */
        long ownerOf(Message message);

        /** The contact of the one-to-one chat a message is in, or 0. */
        long peerOf(Message message);

        /** Sends a seen message to a story's owner, with OMEMO only, and only when all their devices take it. */
        void sendSeen(long owner, String body);

        /** Whether the user hid this person's stories, which Telegram then lists apart. */
        boolean storiesHidden(long userId);

        /** Whether stories from this person are taken: ours, and those of people in our contacts. */
        boolean takesStoriesFrom(long userId);

        boolean isMedia(Message message);

        TLRPC.User user(long userId);

        /** Telegram's media for a story's file message, or null when the engine does not have it. */
        TLRPC.MessageMedia storyMedia(long owner, String fileUuid, Stories.Story story, int date);

        int now();

        /** Deletes these messages of ours for everyone who got them (XEP-0424), and here. */
        void retractOwn(List<String> uuids);

        /** Deletes these messages on this device only, with their files. */
        void deleteLocally(List<String> uuids);
    }

    private final XmppIdMap ids;
    private final Host host;
    // Loaded on first use, then kept up to date here; both are read on every sync.
    private volatile Set<String> parts;
    // Files of our stories still uploading: hidden from their chat, and taken as the story's once they are out.
    private final Set<String> uploading = ConcurrentHashMap.newKeySet();
    // The ids senders gave the files their markers announced.
    private volatile Set<String> fileRefs;
    /** Stories whose file just came or that their owner edited, which Telegram is told about on the next sync. */
    private final ConcurrentLinkedQueue<XmppIdMap.StoryRow> arrived = new ConcurrentLinkedQueue<>();
    /** Stories deleted by their owner, which Telegram is told about on the next sync. */
    private final ConcurrentLinkedQueue<XmppIdMap.StoryRow> deleted = new ConcurrentLinkedQueue<>();
    // Seen messages already counted since the app started; one whose story is not here yet is tried again on each sync,
    // and each is counted again once after a restart or a clean-up, harmlessly.
    private final Set<String> seenCounted = ConcurrentHashMap.newKeySet();
    private static final int CLEAN_UP_SECONDS = 10 * 60;
    private int lastCleanUp;

    XmppStories(XmppIdMap ids, Host host) {
        this.ids = ids;
        this.host = host;
    }

    private void load() {
        if (parts != null) {
            return;
        }
        synchronized (this) {
            if (parts == null) {
                Set<String> refs = ConcurrentHashMap.newKeySet();
                refs.addAll(ids.storyFileRefs());
                fileRefs = refs;
                Set<String> known = ConcurrentHashMap.newKeySet();
                known.addAll(ids.storyParts());
                parts = known;
            }
        }
    }

    /** Whether a message is part of a story, which the chat does not show. */
    boolean isStoryPart(Message message) {
        load();
        return parts.contains(message.getUuid()) || uploading.contains(message.getUuid());
    }

    /**
     * Notes the stories among a chat's messages. Markers go first, so a file found in the same batch, which a history
     * read newest first puts before its marker, still finds its story.
     */
    void note(List<Message> messages) {
        load();
        for (Message message : messages) {
            noteMarker(message);
        }
        for (Message message : messages) {
            noteFile(message);
            noteSeen(message);
        }
    }

    /**
     * Counts a seen message: a viewer's of our story, or ours of a contact's, which our other devices sent too. The
     * story must be one here, so no one can count a view of a story they never got, whose random id they do not know.
     */
    private void noteSeen(Message message) {
        Stories.Seen seen = message.getType() == Message.TYPE_TEXT ? Stories.parseSeen(message.getBody()) : null;
        if (seen == null || message.getEncryption() != Message.ENCRYPTION_AXOLOTL || seenCounted.contains(message.getUuid())) {
            return;
        }
        long self = host.selfId();
        long sender = host.ownerOf(message);
        long peer = host.peerOf(message);
        if (sender == 0 || peer == 0 || !host.takesStoriesFrom(peer)) {
            return;
        }
        long owner = sender == self ? peer : self;
        XmppIdMap.StoryRow row = ids.story(owner, seen.story);
        if (row == null || row.body.isEmpty()) {
            return;
        }
        seenCounted.add(message.getUuid());
        int date = (int) Math.min(message.getTimeSent() / 1000, host.now());
        ids.putStoryView(owner, seen.story, sender, Math.max(date, row.date), seen.reaction);
    }

    /** Tells the owners of these stories they were seen, once each, as Telegram counts a view. */
    private void markSeen(long owner, List<XmppIdMap.StoryRow> rows) {
        long self = host.selfId();
        if (owner == 0 || owner == self) {
            return;
        }
        for (XmppIdMap.StoryRow row : rows) {
            if (ids.storyView(owner, row.story, self) == null) {
                ids.putStoryView(owner, row.story, self, host.now(), null);
                host.sendSeen(owner, Stories.seenBody(row.story, null));
            }
        }
    }

    /** Our reaction to a contact's story, sent to its owner; seeing it comes with it. */
    private TLObject react(TL_stories.TL_stories_sendReaction request) {
        long owner = ownerId(request.peer);
        String reaction = request.reaction instanceof TLRPC.TL_reactionEmoji ? ((TLRPC.TL_reactionEmoji) request.reaction).emoticon
                : request.reaction instanceof TLRPC.TL_reactionEmpty ? "" : null;
        List<XmppIdMap.StoryRow> rows = owner == 0 || owner == host.selfId() ? new ArrayList<>()
                : ids.storiesById(owner, java.util.Collections.singletonList(request.story_id));
        // A custom emoji is a sticker of Telegram's servers, which a contact's Phogram could not show.
        if (!rows.isEmpty() && reaction != null && (reaction.isEmpty() || Stories.isReaction(reaction))) {
            ids.putStoryView(owner, rows.get(0).story, host.selfId(), host.now(), reaction);
            host.sendSeen(owner, Stories.seenBody(rows.get(0).story, reaction));
        }
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.date = host.now();
        return updates;
    }

    /** What Telegram shows under one of our stories: how many saw it, the latest of them, and the reactions. */
    private TL_stories.TL_storyViews views(XmppIdMap.StoryRow row) {
        TL_stories.TL_storyViews result = new TL_stories.TL_storyViews();
        LinkedHashMap<String, Integer> counts = new LinkedHashMap<>();
        for (XmppIdMap.StoryView view : ids.storyViews(row.owner, row.story)) {
            result.views_count++;
            if (!view.reaction.isEmpty()) {
                result.reactions_count++;
                Integer count = counts.get(view.reaction);
                counts.put(view.reaction, count == null ? 1 : count + 1);
            }
            if (result.recent_viewers.size() < 3) {
                result.recent_viewers.add(view.viewer);
            }
        }
        for (Map.Entry<String, Integer> count : counts.entrySet()) {
            TLRPC.TL_reactionEmoji emoji = new TLRPC.TL_reactionEmoji();
            emoji.emoticon = count.getKey();
            TLRPC.TL_reactionCount reaction = new TLRPC.TL_reactionCount();
            reaction.reaction = emoji;
            reaction.count = count.getValue();
            result.reactions.add(reaction);
        }
        result.has_viewers = result.views_count > 0;
        result.flags = TLObject.FLAG_4 | (result.recent_viewers.isEmpty() ? 0 : TLObject.FLAG_0)
                | (result.reactions.isEmpty() ? 0 : TLObject.FLAG_3);
        return result;
    }

    /** The people who saw one of our stories, for Telegram's list under it, filtered by name as asked. */
    private TL_stories.TL_storyViewsList viewsList(TL_stories.TL_stories_getStoryViewsList request) {
        TL_stories.TL_storyViewsList result = new TL_stories.TL_storyViewsList();
        long self = host.selfId();
        List<XmppIdMap.StoryRow> rows = ownerId(request.peer) == self && (request.offset == null || request.offset.isEmpty())
                ? ids.storiesById(self, java.util.Collections.singletonList(request.id)) : new ArrayList<>();
        String query = request.q == null ? "" : request.q.trim().toLowerCase(java.util.Locale.ROOT);
        for (XmppIdMap.StoryRow row : rows) {
            for (XmppIdMap.StoryView view : ids.storyViews(self, row.story)) {
                result.views_count++;
                if (!view.reaction.isEmpty()) {
                    result.reactions_count++;
                }
                TLRPC.User user = host.user(view.viewer);
                if (user == null || !query.isEmpty() && !nameOf(user).contains(query)) {
                    continue;
                }
                TL_stories.TL_storyView item = new TL_stories.TL_storyView();
                item.user_id = view.viewer;
                item.date = view.date;
                if (!view.reaction.isEmpty()) {
                    TLRPC.TL_reactionEmoji emoji = new TLRPC.TL_reactionEmoji();
                    emoji.emoticon = view.reaction;
                    item.reaction = emoji;
                    item.flags |= TLObject.FLAG_2;
                }
                result.views.add(item);
                addUser(result.users, view.viewer);
            }
        }
        // Everyone in one page: a story reaches only our contacts.
        result.count = result.views.size();
        return result;
    }

    private static String nameOf(TLRPC.User user) {
        return ((user.first_name == null ? "" : user.first_name) + " " + (user.last_name == null ? "" : user.last_name)
                + " " + (user.username == null ? "" : user.username)).toLowerCase(java.util.Locale.ROOT);
    }

    private void noteMarker(Message message) {
        String body = message.getType() == Message.TYPE_TEXT ? message.getBody() : null;
        if (!Stories.isMarker(body) || parts.contains(message.getUuid())) {
            return;
        }
        // A story is only taken from an encrypted message; any other stays an ordinary text in the chat.
        if (message.getEncryption() != Message.ENCRYPTION_AXOLOTL) {
            if (BuildVars.LOGS_ENABLED) FileLog.d("cogram: diag marker " + message.getUuid() + " not encrypted: " + message.getEncryption());
            return;
        }
        long owner = host.ownerOf(message);
        if (owner == 0 || !host.takesStoriesFrom(owner)) {
            if (BuildVars.LOGS_ENABLED) FileLog.d("cogram: diag marker " + message.getUuid() + " owner " + owner + " not taken");
            return;
        }
        Stories.Story story = Stories.parse(body);
        if (story == null) {
            if (BuildVars.LOGS_ENABLED) FileLog.d("cogram: diag marker " + message.getUuid() + " does not parse, length " + body.length());
            return;
        }
        // The time a message carries can be set by its sender; one in the future must not keep a story up longer,
        // nor can an edit's marker: it keeps the time the story was posted.
        int date = (int) Math.min(message.getTimeSent() / 1000, host.now());
        if (story.start > 0) {
            date = Math.min(date, story.start);
        }
        XmppIdMap.StoryRow known = story.revision > 0 ? ids.story(owner, story.id) : null;
        ids.putStoryMarker(owner, story.id, date, date + story.period, story.pinned, body, story.revision, message.getUuid(), story.file);
        parts.add(message.getUuid());
        fileRefs.add(story.file);
        if (known != null) {
            noteEdit(known, story, body);
        }
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("cogram: story " + story.id + " of " + owner + " announced by " + message.getUuid());
        }
    }

    /** Takes an edit of a story already here, when it is a later one; a deleted story stays deleted. */
    private void noteEdit(XmppIdMap.StoryRow known, Stories.Story edit, String body) {
        Stories.Story current = Stories.parse(known.body);
        if (current == null || !Stories.isEdit(current, edit)) {
            return;
        }
        ids.putStoryBody(known.owner, known.story, body, edit.pinned);
        XmppIdMap.StoryRow row = ids.story(known.owner, known.story);
        if (row != null && row.file != null) {
            arrived.add(row);
        }
    }

    private void noteFile(Message message) {
        String ref = message.getMessageId();
        if (ref == null || !fileRefs.contains(ref) || parts.contains(message.getUuid())) {
            return;
        }
        if (message.getEncryption() != Message.ENCRYPTION_AXOLOTL || !host.isMedia(message)) {
            if (BuildVars.LOGS_ENABLED) FileLog.d("cogram: diag file " + message.getUuid() + " for a story not taken: encryption " + message.getEncryption() + " media " + host.isMedia(message) + " status " + message.getStatus());
            return;
        }
        // Only a file from the marker's own sender belongs to the story.
        long owner = host.ownerOf(message);
        if (owner == host.selfId() && !isOut(message)) {
            // Ours shows once its file is out, not while it uploads, so Telegram's progress stays until then and a
            // failed upload is never taken for a posted story.
            uploading.add(message.getUuid());
            if (BuildVars.LOGS_ENABLED) FileLog.d("cogram: diag own story file " + message.getUuid() + " still uploading, status " + message.getStatus());
            return;
        }
        uploading.remove(message.getUuid());
        XmppIdMap.StoryRow story = owner == 0 ? null : ids.putStoryFile(owner, ref, message.getUuid());
        if (BuildVars.LOGS_ENABLED) FileLog.d("cogram: diag file " + message.getUuid() + " of " + owner + " story " + (story == null ? "none" : story.story + " id " + story.id + " file " + story.file));
        if (story == null) {
            return;
        }
        parts.add(message.getUuid());
        // Another copy of a story already shown, such as one we sent to someone else, is only hidden.
        if (message.getUuid().equals(story.file)) {
            arrived.add(story);
        }
    }

    /** Whether a message of ours reached the server: sent from here, or from our other device. */
    private static boolean isOut(Message message) {
        int status = message.getStatus();
        return status == Message.STATUS_SEND || status == Message.STATUS_SEND_RECEIVED || status == Message.STATUS_SEND_DISPLAYED;
    }

    /**
     * A message of a story was deleted here. A contact's story goes with any of its messages, as its owner deleted it;
     * one of ours only with the file it shows, since a copy goes when a chat with one of its viewers is deleted.
     * Returns whether a story went.
     */
    boolean onDeleted(String uuid) {
        load();
        if (!parts.contains(uuid)) {
            return false;
        }
        XmppIdMap.StoryRow story = ids.storyOfPart(uuid);
        if (story == null || story.owner == host.selfId() && !uuid.equals(story.file)) {
            return false;
        }
        ids.deleteStory(story.owner, story.story, revisionOf(story));
        deleted.add(story);
        return true;
    }

    /**
     * Takes contacts' stories that are over, and not kept on their profile, off this device: their messages go with
     * the file. Done at most every few minutes, from the sync.
     */
    void cleanUp() {
        int now = host.now();
        if (now - lastCleanUp < CLEAN_UP_SECONDS) {
            return;
        }
        lastCleanUp = now;
        // Counting a seen message again changes nothing, so the set is let go here rather than growing for as long
        // as the app runs.
        seenCounted.clear();
        load();
        for (XmppIdMap.StoryRow row : ids.expiredStories(host.selfId(), now)) {
            List<String> uuids = ids.storyPartUuids(row.owner, row.story);
            // Forgotten first, so their deletion is not taken for the owner deleting the story.
            ids.forgetStoryParts(row.owner, row.story);
            parts.removeAll(uuids);
            host.deleteLocally(uuids);
        }
    }

    /** Telegram's updates for the stories that came or went since the last call. */
    List<TLRPC.Updates> takeUpdates() {
        ArrayList<TLRPC.Updates> updates = new ArrayList<>();
        int now = host.now();
        for (XmppIdMap.StoryRow row = deleted.poll(); row != null; row = deleted.poll()) {
            TL_stories.TL_storyItemDeleted gone = new TL_stories.TL_storyItemDeleted();
            gone.id = row.id;
            updates.add(storyUpdate(row.owner, gone, now));
        }
        for (XmppIdMap.StoryRow row = arrived.poll(); row != null; row = arrived.poll()) {
            // One that is already over shows only on its owner's profile, which asks for it there.
            if (row.expire <= now) {
                continue;
            }
            TL_stories.StoryItem item = toTl(row);
            if (BuildVars.LOGS_ENABLED) FileLog.d("cogram: diag announce story " + row.story + " of " + row.owner + " id " + row.id + (item == null ? " without media" : ""));
            if (item == null) {
                continue;
            }
            updates.add(storyUpdate(row.owner, item, now));
        }
        return updates;
    }

    private TLRPC.TL_updates storyUpdate(long owner, TL_stories.StoryItem item, int now) {
        TL_stories.TL_updateStory update = new TL_stories.TL_updateStory();
        update.peer = peer(owner);
        update.story = item;
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(update);
        addUser(updates.users, owner);
        updates.date = now;
        return updates;
    }

    /**
     * Telegram's answer to our new story, once its file is out: its id and the story. Its first marker and file are
     * noted here at once rather than at the next sync, so the answer can carry them, with who its privacy named.
     */
    TLRPC.Updates sent(String story, long randomId, Message marker, Message file, String people) {
        ArrayList<Message> messages = new ArrayList<>();
        messages.add(marker);
        messages.add(file);
        note(messages);
        long self = host.selfId();
        ids.putStoryPeople(self, story, people);
        // The sync that follows announces it too: Telegram may not take it from the answer alone (it adds a new story
        // there only for someone it counts as a contact), and one it already has is only updated.
        XmppIdMap.StoryRow row = ids.story(self, story);
        if (row == null) {
            return null;
        }
        TL_update.TL_updateStoryID storyId = new TL_update.TL_updateStoryID();
        storyId.id = row.id;
        storyId.random_id = randomId;
        // Without the story itself, Telegram builds it from what it sent.
        TL_stories.StoryItem item = toTl(row);
        TLRPC.TL_updates updates = item != null ? storyUpdate(self, item, host.now()) : new TLRPC.TL_updates();
        updates.updates.add(0, storyId);
        return updates;
    }

    /** Telegram's answer to an edit of our story: the story as it now is. */
    TLRPC.Updates edited(String story) {
        long self = host.selfId();
        int now = host.now();
        XmppIdMap.StoryRow row = ids.story(self, story);
        TL_stories.StoryItem item = row == null ? null : toTl(row);
        if (item == null) {
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            updates.date = now;
            return updates;
        }
        return storyUpdate(self, item, now);
    }

    /** Whether {@link #handle} answers a request, which the backend asks before taking its lock. */
    static boolean handles(TLObject request) {
        return request instanceof TL_stories.TL_stories_getAllStories
                || request instanceof TL_stories.TL_stories_getPeerStories
                || request instanceof TL_stories.TL_stories_getPeerMaxIDs
                || request instanceof TL_stories.TL_stories_getStoriesByID
                || request instanceof TL_stories.TL_stories_getPinnedStories
                || request instanceof TL_stories.TL_stories_getStoriesArchive
                || request instanceof TL_stories.TL_stories_readStories
                || request instanceof TL_stories.TL_stories_incrementStoryViews
                || request instanceof TL_stories.TL_stories_getStoriesViews
                || request instanceof TL_stories.TL_stories_getStoryViewsList
                || request instanceof TL_stories.TL_stories_sendReaction
                || request instanceof TL_stories.TL_stories_getAllReadPeerStories
                || request instanceof TL_stories.TL_stories_getChatsToSend
                || request instanceof TL_stories.TL_getAlbums
                || request instanceof TL_stories.TL_stories_canSendStory
                || request instanceof TL_stories.TL_stories_deleteStories;
    }

    /** Answers Telegram's story requests, or returns null for a request that is not about stories. */
    TLObject handle(TLObject request) {
        if (request instanceof TL_stories.TL_stories_getAllStories) {
            return allStories((TL_stories.TL_stories_getAllStories) request);
        } else if (request instanceof TL_stories.TL_stories_getPeerStories) {
            long owner = ownerId(((TL_stories.TL_stories_getPeerStories) request).peer);
            TL_stories.TL_stories_peerStories result = new TL_stories.TL_stories_peerStories();
            result.stories = peerStories(owner, ids.activeStories(owner, host.now()));
            addUser(result.users, owner);
            return result;
        } else if (request instanceof TL_stories.TL_stories_getPeerMaxIDs) {
            Vector<TLRPC.TL_recentStory> result = new Vector<>(TLRPC.TL_recentStory::TLdeserialize);
            int now = host.now();
            for (TLRPC.InputPeer peer : ((TL_stories.TL_stories_getPeerMaxIDs) request).id) {
                TLRPC.TL_recentStory recent = new TLRPC.TL_recentStory();
                long owner = ownerId(peer);
                List<XmppIdMap.StoryRow> active = owner == 0 ? new ArrayList<>() : ids.activeStories(owner, now);
                if (!active.isEmpty()) {
                    recent.max_id = active.get(active.size() - 1).id;
                    recent.flags |= TLObject.FLAG_1;
                }
                result.objects.add(recent);
            }
            return result;
        } else if (request instanceof TL_stories.TL_stories_getStoriesByID) {
            TL_stories.TL_stories_getStoriesByID byId = (TL_stories.TL_stories_getStoriesByID) request;
            long owner = ownerId(byId.peer);
            return stories(owner, owner == 0 ? new ArrayList<>() : ids.storiesById(owner, byId.id));
        } else if (request instanceof TL_stories.TL_stories_getPinnedStories) {
            TL_stories.TL_stories_getPinnedStories pinned = (TL_stories.TL_stories_getPinnedStories) request;
            long owner = ownerId(pinned.peer);
            return stories(owner, owner == 0 ? new ArrayList<>() : ids.storiesBefore(owner, true, pinned.offset_id, pinned.limit));
        } else if (request instanceof TL_stories.TL_stories_getStoriesArchive) {
            // Only our own stories have an archive, which is every story we posted.
            TL_stories.TL_stories_getStoriesArchive archive = (TL_stories.TL_stories_getStoriesArchive) request;
            long self = host.selfId();
            return stories(self, ids.storiesBefore(self, false, archive.offset_id, archive.limit));
        } else if (request instanceof TL_stories.TL_stories_readStories) {
            TL_stories.TL_stories_readStories readStories = (TL_stories.TL_stories_readStories) request;
            long owner = ownerId(readStories.peer);
            if (owner != 0) {
                ids.putStoryReadMax(owner, readStories.max_id);
                List<XmppIdMap.StoryRow> read = new ArrayList<>();
                for (XmppIdMap.StoryRow row : ids.activeStories(owner, host.now())) {
                    if (row.id <= readStories.max_id) {
                        read.add(row);
                    }
                }
                markSeen(owner, read);
            }
            return new Vector<Vector.Int>(Vector.Int::TLDeserialize);
        } else if (request instanceof TL_stories.TL_stories_incrementStoryViews) {
            TL_stories.TL_stories_incrementStoryViews increment = (TL_stories.TL_stories_incrementStoryViews) request;
            long owner = ownerId(increment.peer);
            if (owner != 0) {
                markSeen(owner, ids.storiesById(owner, increment.id));
            }
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TL_stories.TL_stories_getStoriesViews) {
            TL_stories.TL_stories_getStoriesViews views = (TL_stories.TL_stories_getStoriesViews) request;
            TL_stories.TL_stories_storyViews result = new TL_stories.TL_stories_storyViews();
            long self = host.selfId();
            boolean ours = ownerId(views.peer) == self;
            for (int storyId : views.id) {
                List<XmppIdMap.StoryRow> rows = ours ? ids.storiesById(self, java.util.Collections.singletonList(storyId)) : new ArrayList<>();
                TL_stories.TL_storyViews counted = rows.isEmpty() ? new TL_stories.TL_storyViews() : views(rows.get(0));
                for (long viewer : counted.recent_viewers) {
                    addUser(result.users, viewer);
                }
                result.views.add(counted);
            }
            return result;
        } else if (request instanceof TL_stories.TL_stories_getStoryViewsList) {
            return viewsList((TL_stories.TL_stories_getStoryViewsList) request);
        } else if (request instanceof TL_stories.TL_stories_sendReaction) {
            return react((TL_stories.TL_stories_sendReaction) request);
        } else if (request instanceof TL_stories.TL_stories_getAllReadPeerStories) {
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            updates.date = host.now();
            return updates;
        } else if (request instanceof TL_stories.TL_stories_getChatsToSend) {
            // Stories go out as ourselves only, never as a group or a channel.
            return new TLRPC.TL_messages_chats();
        } else if (request instanceof TL_stories.TL_stories_canSendStory) {
            // No limit on how many stories are posted: Phogram has no Premium tiers.
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TL_stories.TL_stories_deleteStories) {
            return delete((TL_stories.TL_stories_deleteStories) request);
        } else if (request instanceof TL_stories.TL_getAlbums) {
            // Albums of stories are not offered yet.
            TL_stories.TL_albums albums = new TL_stories.TL_albums();
            albums.albums = new ArrayList<>();
            return albums;
        }
        return null;
    }

    /** Deletes our own stories, for everyone who got them. A contact's story is only deleted by its owner. */
    private Vector<Vector.Int> delete(TL_stories.TL_stories_deleteStories request) {
        Vector<Vector.Int> result = new Vector<>(Vector.Int::TLDeserialize);
        long self = host.selfId();
        if (ownerId(request.peer) != self) {
            return result;
        }
        for (XmppIdMap.StoryRow row : ids.storiesById(self, request.id)) {
            List<String> uuids = ids.storyPartUuids(self, row.story);
            // Forgotten first, so the messages' deletion that follows is not taken for another one.
            ids.deleteStory(self, row.story, revisionOf(row));
            host.retractOwn(uuids);
            result.objects.add(new Vector.Int(row.id));
        }
        return result;
    }

    private TL_stories.TL_stories_allStories allStories(TL_stories.TL_stories_getAllStories request) {
        TL_stories.TL_stories_allStories result = new TL_stories.TL_stories_allStories();
        result.state = "";
        result.stealth_mode = new TL_stories.TL_storiesStealthMode();
        LinkedHashMap<Long, List<XmppIdMap.StoryRow>> byOwner = new LinkedHashMap<>();
        for (XmppIdMap.StoryRow row : ids.activeStories(0, host.now())) {
            List<XmppIdMap.StoryRow> rows = byOwner.get(row.owner);
            if (rows == null) {
                rows = new ArrayList<>();
                byOwner.put(row.owner, rows);
            }
            rows.add(row);
        }
        for (Map.Entry<Long, List<XmppIdMap.StoryRow>> entry : byOwner.entrySet()) {
            // Someone no longer in our contacts drops out of the list; those hidden are listed only when asked for.
            long owner = entry.getKey();
            boolean listed = owner == host.selfId() ? !request.include_hidden : host.storiesHidden(owner) == request.include_hidden;
            if (!listed || !host.takesStoriesFrom(owner)) {
                continue;
            }
            TL_stories.PeerStories peerStories = peerStories(entry.getKey(), entry.getValue());
            if (!peerStories.stories.isEmpty()) {
                result.peer_stories.add(peerStories);
                addUser(result.users, entry.getKey());
            }
        }
        addUser(result.users, host.selfId());
        result.count = result.peer_stories.size();
        if (BuildVars.LOGS_ENABLED) FileLog.d("cogram: diag allStories hidden=" + request.include_hidden + " owners=" + byOwner.keySet() + " listed=" + result.count);
        return result;
    }

    private TL_stories.PeerStories peerStories(long owner, List<XmppIdMap.StoryRow> rows) {
        TL_stories.TL_peerStories peerStories = new TL_stories.TL_peerStories();
        peerStories.peer = peer(owner);
        peerStories.max_read_id = owner == host.selfId() ? 0 : ids.storyReadMax(owner);
        if (peerStories.max_read_id != 0) {
            peerStories.flags |= TLObject.FLAG_0;
        }
        for (XmppIdMap.StoryRow row : rows) {
            TL_stories.StoryItem item = toTl(row);
            if (item != null) {
                peerStories.stories.add(item);
            }
        }
        return peerStories;
    }

    private TL_stories.TL_stories_stories stories(long owner, List<XmppIdMap.StoryRow> rows) {
        TL_stories.TL_stories_stories result = new TL_stories.TL_stories_stories();
        for (XmppIdMap.StoryRow row : rows) {
            TL_stories.StoryItem item = toTl(row);
            if (item != null) {
                result.stories.add(item);
            }
        }
        result.count = result.stories.size();
        if (owner != 0) {
            addUser(result.users, owner);
        }
        return result;
    }

    /** Telegram's story for a row, or null when its marker no longer reads or its file is gone. */
    private TL_stories.StoryItem toTl(XmppIdMap.StoryRow row) {
        Stories.Story story = Stories.parse(row.body);
        if (story == null || row.file == null) {
            return null;
        }
        TLRPC.MessageMedia media = host.storyMedia(row.owner, row.file, story, row.date);
        if (media == null) {
            return null;
        }
        long self = host.selfId();
        TL_stories.TL_storyItem item = Stories.toTl(story, row.id, row.date, row.owner, row.owner == self, row.people);
        item.media = media;
        if (row.owner == self) {
            item.views = views(row);
            item.flags |= TLObject.FLAG_3;
        } else {
            XmppIdMap.StoryView ours = ids.storyView(row.owner, row.story, self);
            if (ours != null && !ours.reaction.isEmpty()) {
                TLRPC.TL_reactionEmoji emoji = new TLRPC.TL_reactionEmoji();
                emoji.emoticon = ours.reaction;
                item.sent_reaction = emoji;
                item.flags |= TLObject.FLAG_15;
            }
        }
        return item;
    }

    /** The revision of a story's marker as kept here, so a later one of its owner can tell it apart. */
    private static int revisionOf(XmppIdMap.StoryRow row) {
        Stories.Story story = Stories.parse(row.body);
        return story == null ? 0 : story.revision;
    }

    private void addUser(ArrayList<TLRPC.User> users, long userId) {
        for (TLRPC.User user : users) {
            if (user.id == userId) {
                return;
            }
        }
        TLRPC.User user = host.user(userId);
        if (user != null) {
            users.add(user);
        }
    }

    private long ownerId(TLRPC.InputPeer peer) {
        if (peer instanceof TLRPC.TL_inputPeerSelf) {
            return host.selfId();
        }
        return peer instanceof TLRPC.TL_inputPeerUser ? peer.user_id : 0;
    }

    private static TLRPC.Peer peer(long userId) {
        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
        peer.user_id = userId;
        return peer;
    }
}
