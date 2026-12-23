package org.telegram.cogram;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import eu.siacs.conversations.persistance.ColumnCodec;
import eu.siacs.conversations.persistance.EncryptedOpenHelper;
import net.zetetic.database.sqlcipher.SQLiteDatabase;

/**
 * Keeps the numeric ids Telegram needs for XMPP addresses and message uuids. Message ids grow with
 * the time sent, because Telegram orders a chat by id and XMPP archives can deliver old messages late.
 */
final class XmppIdMap extends EncryptedOpenHelper {

    private static final String DATABASE = "cogram_ids.db";
    private static final long PEER_ID_OFFSET = 10000;
    private static final long EPOCH_SECONDS = 1704067200;
    private static final int IDS_PER_SECOND = 4;

    private final Map<String, Long> peerIds = new HashMap<>();
    private final Map<String, Integer> messageIds = new HashMap<>();

    XmppIdMap(Context context) {
        super(context, DATABASE, 12);
    }

    /** Forgets every id, so the next account starts with fresh message ids and pts. */
    void erase(Context context) {
        close();
        peerIds.clear();
        messageIds.clear();
        context.deleteDatabase(getDatabaseName());
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE peers (id INTEGER PRIMARY KEY AUTOINCREMENT, jid TEXT UNIQUE NOT NULL)");
        db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY, uuid TEXT UNIQUE NOT NULL, time INTEGER NOT NULL, pts INTEGER NOT NULL DEFAULT 0, channel INTEGER NOT NULL DEFAULT 0)");
        createReads(db);
        createSendTables(db);
        createRoomReads(db);
        createCaptions(db);
        createAlbums(db);
        createStories(db);
        addStoryColumns(db);
        createPosts(db);
        createComments(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE messages ADD COLUMN pts INTEGER NOT NULL DEFAULT 0");
        }
        if (oldVersion < 3) {
            createReads(db);
        }
        if (oldVersion < 4) {
            createSendTables(db);
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE messages ADD COLUMN channel INTEGER NOT NULL DEFAULT 0");
        }
        if (oldVersion < 6) {
            createRoomReads(db);
        }
        if (oldVersion < 7) {
            createCaptions(db);
        }
        if (oldVersion < 8) {
            createAlbums(db);
        }
        if (oldVersion < 9) {
            createStories(db);
        }
        // Test builds of posts numbered them 10 and 11, before the stories' columns took 10; each step below is safe
        // to run again, so a database from either line reaches the same tables.
        if (oldVersion < 12) {
            addStoryColumns(db);
            createPosts(db);
            createComments(db);
        }
    }

    /**
     * Stories (see {@link Stories}). {@code stories} has one row per story, by whose it is (peer id) and the name its
     * sender gave it: {@code id} is Telegram's id for it, {@code expire} when it stops showing, {@code pinned} whether
     * it stays on its owner's profile after that, {@code body} its marker and {@code file} the uuid of its file's
     * message once one is here. A story reaches each person as a marker and a file of its own, and our own other
     * devices see every copy we sent, so {@code story_parts} lists every such message, which the chat never shows,
     * and {@code story_files} the file each marker announced (by the id its sender gave it). {@code story_reads}
     * keeps the newest story of each person seen here. {@code story_views} has who saw a story, when first, and their
     * reaction ('' for none) with the time it was set: viewers of ours, and ourselves on other people's.
     */
    private static void createStories(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE stories (owner INTEGER NOT NULL, story TEXT NOT NULL, id INTEGER NOT NULL, date INTEGER NOT NULL,"
                + " expire INTEGER NOT NULL, pinned INTEGER NOT NULL, body TEXT NOT NULL, file TEXT, PRIMARY KEY (owner, story))");
        db.execSQL("CREATE INDEX stories_expire ON stories (expire)");
        db.execSQL("CREATE TABLE story_parts (uuid TEXT PRIMARY KEY, owner INTEGER NOT NULL, story TEXT NOT NULL)");
        db.execSQL("CREATE TABLE story_files (owner INTEGER NOT NULL, file_ref TEXT NOT NULL, story TEXT NOT NULL, PRIMARY KEY (owner, file_ref))");
        db.execSQL("CREATE TABLE story_reads (owner INTEGER PRIMARY KEY, max_id INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE story_views (owner INTEGER NOT NULL, story TEXT NOT NULL, viewer INTEGER NOT NULL,"
                + " date INTEGER NOT NULL, reaction TEXT NOT NULL, reacted INTEGER NOT NULL, PRIMARY KEY (owner, story, viewer))");
    }

    /**
     * {@code people} keeps, for our own stories only, who Telegram's privacy named (see {@link Stories#people}), which
     * never leaves this device. {@code gone} is the revision a contact's story had when it was deleted here, -1 while it
     * is not: only a later revision of its owner, adding us back, brings it back.
     */
    private static void addStoryColumns(SQLiteDatabase db) {
        Set<String> columns = new HashSet<>();
        try (Cursor cursor = db.rawQuery("PRAGMA table_info(stories)", null)) {
            while (cursor.moveToNext()) {
                columns.add(cursor.getString(1));
            }
        }
        if (!columns.contains("people")) {
            db.execSQL("ALTER TABLE stories ADD COLUMN people TEXT");
        }
        if (!columns.contains("gone")) {
            db.execSQL("ALTER TABLE stories ADD COLUMN gone INTEGER NOT NULL DEFAULT -1");
        }
    }

    /** Someone who saw a story, from a row of {@code story_views}. */
    static final class StoryView {
        final long viewer;
        final int date;
        final String reaction;

        StoryView(long viewer, int date, String reaction) {
            this.viewer = viewer;
            this.date = date;
            this.reaction = reaction;
        }
    }

    /**
     * Records that someone saw a story, at the earliest time they did. A reaction ('' takes one away, null leaves it)
     * replaces the one kept only when it was set at that time or later, so messages read out of order keep the last.
     */
    synchronized void putStoryView(long owner, String story, long viewer, int date, String reaction) {
        SQLiteDatabase db = getWritableDatabase();
        String[] key = {String.valueOf(owner), story, String.valueOf(viewer)};
        ContentValues row = new ContentValues();
        row.put("owner", owner);
        row.put("story", story);
        row.put("viewer", viewer);
        row.put("date", date);
        row.put("reaction", reaction == null ? "" : reaction);
        row.put("reacted", reaction == null ? 0 : date);
        if (db.insertWithOnConflict("story_views", null, row, SQLiteDatabase.CONFLICT_IGNORE) != -1) {
            return;
        }
        db.execSQL("UPDATE story_views SET date = MIN(date, ?) WHERE owner = ? AND story = ? AND viewer = ?",
                new Object[]{date, owner, story, viewer});
        if (reaction != null) {
            db.execSQL("UPDATE story_views SET reaction = ?, reacted = ? WHERE owner = ? AND story = ? AND viewer = ? AND reacted <= ?",
                    new Object[]{reaction, date, owner, story, viewer, date});
        }
    }

    /** Who saw a story, those who reacted first, then the latest first. */
    synchronized List<StoryView> storyViews(long owner, String story) {
        ArrayList<StoryView> views = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT viewer, date, reaction FROM story_views WHERE owner = ? AND story = ?"
                + " ORDER BY reaction = '', date DESC", new String[]{String.valueOf(owner), story})) {
            while (cursor.moveToNext()) {
                views.add(new StoryView(cursor.getLong(0), cursor.getInt(1), cursor.getString(2)));
            }
        }
        return views;
    }

    /** One person's view of a story, or null when they have not seen it. */
    synchronized StoryView storyView(long owner, String story, long viewer) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT viewer, date, reaction FROM story_views WHERE owner = ? AND story = ? AND viewer = ?",
                new String[]{String.valueOf(owner), story, String.valueOf(viewer)})) {
            return cursor.moveToFirst() ? new StoryView(cursor.getLong(0), cursor.getInt(1), cursor.getString(2)) : null;
        }
    }

    /**
     * Posts (see {@link Posts}): {@code posts} keeps the posts read here, by whose they are (peer id) and the id of
     * their item, with Telegram's id for each ({@code id}: a message id by the time it was posted, so the feed and its
     * author's channel list posts in that order, however late one is read), the times, and the post itself as
     * {@link Posts#json}. {@code follows} has the people we follow, and those whose
     * private account has our request ({@code requested}).
     */
    private static void createPosts(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS posts (id INTEGER PRIMARY KEY, owner INTEGER NOT NULL, item TEXT NOT NULL,"
                + " published INTEGER NOT NULL, updated INTEGER NOT NULL, body TEXT NOT NULL, UNIQUE (owner, item))");
        db.execSQL("CREATE INDEX IF NOT EXISTS posts_published ON posts (published)");
        db.execSQL("CREATE TABLE IF NOT EXISTS follows (peer INTEGER PRIMARY KEY, requested INTEGER NOT NULL)");
    }

    /**
     * The comments read here of each post ({@code owner} and {@code item} name the post), by the id of their item,
     * with who wrote them as the server said, and Telegram's id for each in the discussion group, by its time.
     */
    private static void createComments(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS comments (id INTEGER PRIMARY KEY, owner INTEGER NOT NULL, item TEXT NOT NULL, comment TEXT NOT NULL,"
                + " author INTEGER NOT NULL, published INTEGER NOT NULL, body TEXT NOT NULL, UNIQUE (owner, item, comment))");
    }

    /** A comment read from a row of {@code comments}. */
    static final class CommentRow {
        final int id;
        final long owner;
        final String item;
        final String comment;
        final long author;
        final int published;
        final String body;

        CommentRow(Cursor cursor) {
            id = cursor.getInt(0);
            owner = cursor.getLong(1);
            item = cursor.getString(2);
            comment = cursor.getString(3);
            author = cursor.getLong(4);
            published = cursor.getInt(5);
            body = ColumnCodec.decode(COMMENT_BODY, commentRow(owner, item, comment), cursor.getString(6));
        }
    }

    private static final String COMMENT_COLUMNS = "id, owner, item, comment, author, published, body";

    // Phogram: the text of comments, posts, stories and captions is kept with the content key, as messages' text is,
    // each bound to its table and row. Empty text stays empty, which the queries here rely on.
    private static final String COMMENT_BODY = "comments.body";
    private static final String POST_BODY = "posts.body";
    private static final String STORY_BODY = "stories.body";
    private static final String CAPTION_TEXT = "captions.text";

    static String commentRow(long owner, String item, String comment) {
        return owner + "/" + item + "/" + comment;
    }

    static String postRow(long owner, String item) {
        return owner + "/" + item;
    }

    static String storyRow(long owner, String story) {
        return owner + "/" + story;
    }

    /** Keeps a comment of a post, once; returns its row. */
    synchronized CommentRow putComment(long owner, String item, String comment, long author, int published, String body) {
        String key = "comment:" + owner + "/" + item + "/" + comment;
        ContentValues values = new ContentValues();
        values.put("id", messageId(key, published * 1000L));
        values.put("owner", owner);
        values.put("item", item);
        values.put("comment", comment);
        values.put("author", author);
        values.put("published", published);
        values.put("body", ColumnCodec.encode(COMMENT_BODY, commentRow(owner, item, comment), body));
        getWritableDatabase().insertWithOnConflict("comments", null, values, SQLiteDatabase.CONFLICT_IGNORE);
        List<CommentRow> rows = commentRows("SELECT " + COMMENT_COLUMNS + " FROM comments WHERE owner = ? AND item = ? AND comment = ?",
                new String[]{String.valueOf(owner), item, comment});
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** A post's comments, oldest first. */
    synchronized List<CommentRow> comments(long owner, String item) {
        return commentRows("SELECT " + COMMENT_COLUMNS + " FROM comments WHERE owner = ? AND item = ? ORDER BY id",
                new String[]{String.valueOf(owner), item});
    }

    synchronized CommentRow comment(long owner, String item, String comment) {
        List<CommentRow> rows = commentRows("SELECT " + COMMENT_COLUMNS + " FROM comments WHERE owner = ? AND item = ? AND comment = ?",
                new String[]{String.valueOf(owner), item, comment});
        return rows.isEmpty() ? null : rows.get(0);
    }

    synchronized CommentRow commentById(int id) {
        List<CommentRow> rows = commentRows("SELECT " + COMMENT_COLUMNS + " FROM comments WHERE id = ?", new String[]{String.valueOf(id)});
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Forgets the comments of a post that are no longer on the server, keeping those listed. */
    synchronized void keepComments(long owner, String item, java.util.Collection<String> kept) {
        for (CommentRow row : comments(owner, item)) {
            if (!kept.contains(row.comment)) {
                deleteComment(row.id);
            }
        }
    }

    synchronized void deleteComment(int id) {
        getWritableDatabase().delete("comments", "id = ?", new String[]{String.valueOf(id)});
    }

    private List<CommentRow> commentRows(String query, String[] args) {
        ArrayList<CommentRow> rows = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(query, args)) {
            while (cursor.moveToNext()) {
                rows.add(new CommentRow(cursor));
            }
        }
        return rows;
    }

    /** A post read from a row of {@code posts}. */
    static final class PostRow {
        final int id;
        final long owner;
        final String item;
        final int published;
        final String body;

        PostRow(Cursor cursor) {
            id = cursor.getInt(0);
            owner = cursor.getLong(1);
            item = cursor.getString(2);
            published = cursor.getInt(3);
            body = ColumnCodec.decode(POST_BODY, postRow(owner, item), cursor.getString(4));
        }
    }

    private static final String POST_COLUMNS = "id, owner, item, published, body";
    // The name a post's id is kept under among the message ids.
    private static final String POST_PREFIX = "post:";

    /**
     * Keeps a post read from its author's node: new, or replacing the one kept when it was updated since. Returns
     * its row, or null when the one kept is newer.
     */
    synchronized PostRow putPost(long owner, String item, int published, int updated, String body) {
        SQLiteDatabase db = getWritableDatabase();
        String[] key = {String.valueOf(owner), item};
        ContentValues values = new ContentValues();
        values.put("published", published);
        values.put("updated", updated);
        values.put("body", ColumnCodec.encode(POST_BODY, postRow(owner, item), body));
        if (db.update("posts", values, "owner = ? AND item = ? AND updated <= ?",
                new String[]{key[0], key[1], String.valueOf(updated)}) == 0) {
            if (post(owner, item) != null) {
                return null;
            }
            values.put("id", messageId(POST_PREFIX + owner + "/" + item, published * 1000L));
            values.put("owner", owner);
            values.put("item", item);
            db.insertOrThrow("posts", null, values);
        }
        return post(owner, item);
    }

    synchronized PostRow post(long owner, String item) {
        List<PostRow> rows = postRows("SELECT " + POST_COLUMNS + " FROM posts WHERE owner = ? AND item = ?",
                new String[]{String.valueOf(owner), item});
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** A post by its item id, whoever's it is; null when not kept here. */
    synchronized PostRow postByItem(String item) {
        List<PostRow> rows = postRows("SELECT " + POST_COLUMNS + " FROM posts WHERE item = ? LIMIT 1", new String[]{item});
        return rows.isEmpty() ? null : rows.get(0);
    }

    synchronized PostRow postById(int id) {
        List<PostRow> rows = postRows("SELECT " + POST_COLUMNS + " FROM posts WHERE id = ?", new String[]{String.valueOf(id)});
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Forgets a post its author deleted. Returns its Telegram id, or 0 when it was not kept. */
    synchronized int deletePost(long owner, String item) {
        PostRow row = post(owner, item);
        if (row != null) {
            getWritableDatabase().delete("posts", "id = ?", new String[]{String.valueOf(row.id)});
        }
        return row == null ? 0 : row.id;
    }

    /**
     * Posts newest first, below {@code beforeId} unless it is 0: one person's, or (owner 0) the feed's, which is ours
     * and those of the people we follow.
     */
    synchronized List<PostRow> posts(long owner, long self, int beforeId, int limit) {
        String who = owner != 0 ? "owner = ?" : "(owner = ? OR owner IN (SELECT peer FROM follows WHERE requested = 0))";
        String where = who + (beforeId != 0 ? " AND id < ?" : "");
        String first = String.valueOf(owner != 0 ? owner : self);
        String[] args = beforeId != 0 ? new String[]{first, String.valueOf(beforeId)} : new String[]{first};
        return postRows("SELECT " + POST_COLUMNS + " FROM posts WHERE " + where + " ORDER BY id DESC LIMIT "
                + Math.max(1, Math.min(limit, 100)), args);
    }

    private List<PostRow> postRows(String query, String[] args) {
        ArrayList<PostRow> rows = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(query, args)) {
            while (cursor.moveToNext()) {
                rows.add(new PostRow(cursor));
            }
        }
        return rows;
    }

    /**
     * Telegram's id for one picture or video of a post: the post's own id for the first, and for the others ids taken
     * by the same time, so an album's messages stay together and in order.
     */
    synchronized int postMessageId(PostRow row, int index) {
        return index == 0 ? row.id : messageId(POST_PREFIX + row.owner + "/" + row.item + "#" + index, row.published * 1000L);
    }

    /** The post and the index of its picture or video a Telegram id names, or null for any other id. */
    synchronized PostPart postPart(int messageId) {
        String uuid = messageUuid(messageId);
        if (uuid == null || !uuid.startsWith(POST_PREFIX)) {
            return null;
        }
        String rest = uuid.substring(POST_PREFIX.length());
        int slash = rest.indexOf('/');
        int hash = rest.indexOf('#');
        try {
            long owner = Long.parseLong(rest.substring(0, slash));
            String item = hash < 0 ? rest.substring(slash + 1) : rest.substring(slash + 1, hash);
            int index = hash < 0 ? 0 : Integer.parseInt(rest.substring(hash + 1));
            PostRow row = post(owner, item);
            return row == null ? null : new PostPart(row, index);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** One picture or video of a post kept here. */
    static final class PostPart {
        final PostRow row;
        final int index;

        PostPart(PostRow row, int index) {
            this.row = row;
            this.index = index;
        }
    }

    /** Records that we follow someone, or asked to ({@code requested}, for a private account). */
    synchronized void putFollow(long peer, boolean requested) {
        ContentValues values = new ContentValues();
        values.put("peer", peer);
        values.put("requested", requested ? 1 : 0);
        getWritableDatabase().insertWithOnConflict("follows", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    synchronized void deleteFollow(long peer) {
        getWritableDatabase().delete("follows", "peer = ?", new String[]{String.valueOf(peer)});
    }

    /** The people we follow (requested false) or asked to follow (true), by peer id. */
    synchronized Map<Long, Boolean> follows() {
        HashMap<Long, Boolean> follows = new HashMap<>();
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT peer, requested FROM follows", null)) {
            while (cursor.moveToNext()) {
                follows.put(cursor.getLong(0), cursor.getInt(1) != 0);
            }
        }
        return follows;
    }

    /** A story read from a row of {@code stories}. */
    static final class StoryRow {
        final long owner;
        final String story;
        final int id;
        final int date;
        final int expire;
        final boolean pinned;
        final String body;
        final String file;
        final String people;

        StoryRow(Cursor cursor) {
            owner = cursor.getLong(0);
            story = cursor.getString(1);
            id = cursor.getInt(2);
            date = cursor.getInt(3);
            expire = cursor.getInt(4);
            pinned = cursor.getInt(5) != 0;
            body = ColumnCodec.decode(STORY_BODY, storyRow(owner, story), cursor.getString(6));
            file = cursor.isNull(7) ? null : cursor.getString(7);
            people = cursor.isNull(8) ? null : cursor.getString(8);
        }
    }

    private static final String STORY_COLUMNS = "owner, story, id, date, expire, pinned, body, file, people";

    /**
     * Records a story's marker message: the story the first time one of its markers is seen, the marker as a part of
     * it, and the file it announces. A new story takes the next id of its owner's stories, as Telegram numbers them.
     */
    synchronized void putStoryMarker(long owner, String story, int date, int expire, boolean pinned, String body,
                                     int revision, String markerUuid, String fileRef) {
        SQLiteDatabase db = getWritableDatabase();
        String[] key = {String.valueOf(owner), story};
        boolean known;
        int gone = -1;
        try (Cursor cursor = db.rawQuery("SELECT gone FROM stories WHERE owner = ? AND story = ?", key)) {
            known = cursor.moveToFirst();
            if (known) {
                gone = cursor.getInt(0);
            }
        }
        if (!known) {
            insertStory(db, owner, story, date, expire, pinned, body);
        } else if (gone >= 0 && revision > gone) {
            // Its owner added us back after taking it from us: it comes again, with the same id, as this revision.
            ContentValues back = new ContentValues();
            back.put("date", date);
            back.put("expire", expire);
            back.put("pinned", pinned ? 1 : 0);
            back.put("body", ColumnCodec.encode(STORY_BODY, storyRow(owner, story), body));
            back.putNull("file");
            back.put("gone", -1);
            db.update("stories", back, "owner = ? AND story = ? AND body = ''", key);
        }
        putStoryPart(db, markerUuid, owner, story);
        ContentValues file = new ContentValues();
        file.put("owner", owner);
        file.put("file_ref", fileRef);
        file.put("story", story);
        db.insertWithOnConflict("story_files", null, file, SQLiteDatabase.CONFLICT_IGNORE);
    }

    private static void insertStory(SQLiteDatabase db, long owner, String story, int date, int expire, boolean pinned, String body) {
        int id;
        try (Cursor cursor = db.rawQuery("SELECT COALESCE(MAX(id), 0) + 1 FROM stories WHERE owner = ?", new String[]{String.valueOf(owner)})) {
            cursor.moveToFirst();
            id = cursor.getInt(0);
        }
        ContentValues row = new ContentValues();
        row.put("owner", owner);
        row.put("story", story);
        row.put("id", id);
        row.put("date", date);
        row.put("expire", expire);
        row.put("pinned", pinned ? 1 : 0);
        row.put("body", ColumnCodec.encode(STORY_BODY, storyRow(owner, story), body));
        db.insertOrThrow("stories", null, row);
    }

    private static void putStoryPart(SQLiteDatabase db, String uuid, long owner, String story) {
        ContentValues part = new ContentValues();
        part.put("uuid", uuid);
        part.put("owner", owner);
        part.put("story", story);
        db.insertWithOnConflict("story_parts", null, part, SQLiteDatabase.CONFLICT_IGNORE);
    }

    /**
     * Records a file message a marker announced, as a part of its story and, if the story had none yet, as its file.
     * Returns that story, whose {@code file} is this message when it is the one shown, or null when no marker of this
     * owner announced the file.
     */
    synchronized StoryRow putStoryFile(long owner, String fileRef, String fileUuid) {
        SQLiteDatabase db = getWritableDatabase();
        String story;
        try (Cursor cursor = db.rawQuery("SELECT story FROM story_files WHERE owner = ? AND file_ref = ?",
                new String[]{String.valueOf(owner), fileRef})) {
            if (!cursor.moveToFirst()) {
                return null;
            }
            story = cursor.getString(0);
        }
        putStoryPart(db, fileUuid, owner, story);
        ContentValues values = new ContentValues();
        values.put("file", fileUuid);
        String[] key = {String.valueOf(owner), story};
        db.update("stories", values, "owner = ? AND story = ? AND file IS NULL AND body != ''", key);
        List<StoryRow> rows = storyRows("SELECT " + STORY_COLUMNS + " FROM stories WHERE owner = ? AND story = ?", key);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The ids of the files markers announced, for telling a story's file from any other cheaply. */
    synchronized Set<String> storyFileRefs() {
        HashSet<String> refs = new HashSet<>();
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT file_ref FROM story_files", null)) {
            while (cursor.moveToNext()) {
                refs.add(cursor.getString(0));
            }
        }
        return refs;
    }

    /** Every marker and file message of a story, which the chat does not show. */
    synchronized Set<String> storyParts() {
        HashSet<String> uuids = new HashSet<>();
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT uuid FROM story_parts", null)) {
            while (cursor.moveToNext()) {
                uuids.add(cursor.getString(0));
            }
        }
        return uuids;
    }

    /** A story by its owner and the name its sender gave it, or null. */
    synchronized StoryRow story(long owner, String story) {
        List<StoryRow> rows = storyRows("SELECT " + STORY_COLUMNS + " FROM stories WHERE owner = ? AND story = ?",
                new String[]{String.valueOf(owner), story});
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Keeps who Telegram's privacy named for one of our stories. */
    synchronized void putStoryPeople(long owner, String story, String people) {
        ContentValues values = new ContentValues();
        values.put("people", people);
        getWritableDatabase().update("stories", values, "owner = ? AND story = ?", new String[]{String.valueOf(owner), story});
    }

    /** Replaces a story's marker with its owner's edit, unless the story was deleted. */
    synchronized void putStoryBody(long owner, String story, String body, boolean pinned) {
        ContentValues values = new ContentValues();
        values.put("body", ColumnCodec.encode(STORY_BODY, storyRow(owner, story), body));
        values.put("pinned", pinned ? 1 : 0);
        getWritableDatabase().update("stories", values, "owner = ? AND story = ? AND body != ''",
                new String[]{String.valueOf(owner), story});
    }

    /** Other people's stories that are over or deleted, not kept on their profile, and still have messages here. */
    synchronized List<StoryRow> expiredStories(long self, int now) {
        return storyRows("SELECT " + STORY_COLUMNS + " FROM stories s WHERE owner != ? AND expire <= ? AND pinned = 0"
                + " AND EXISTS (SELECT 1 FROM story_parts p WHERE p.owner = s.owner AND p.story = s.story)",
                new String[]{String.valueOf(self), String.valueOf(now)});
    }

    /**
     * Forgets the messages and file of a story whose messages are being deleted here. Its row stays, so a copy of a
     * message seen again is known, and a later edit (its owner keeping it on their profile) can bring the file back.
     */
    synchronized void forgetStoryParts(long owner, String story) {
        String[] key = {String.valueOf(owner), story};
        SQLiteDatabase db = getWritableDatabase();
        ContentValues values = new ContentValues();
        values.putNull("file");
        db.update("stories", values, "owner = ? AND story = ?", key);
        db.delete("story_parts", "owner = ? AND story = ?", key);
        db.delete("story_files", "owner = ? AND story = ?", key);
    }

    /** The story a marker or file message belongs to, while it is not deleted, or null. */
    synchronized StoryRow storyOfPart(String uuid) {
        List<StoryRow> rows = storyRows("SELECT s.owner, s.story, s.id, s.date, s.expire, s.pinned, s.body, s.file, s.people"
                + " FROM story_parts p JOIN stories s ON s.owner = p.owner AND s.story = p.story WHERE p.uuid = ? AND s.body != ''",
                new String[]{uuid});
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Every marker and file message of one story, for deleting them. */
    synchronized List<String> storyPartUuids(long owner, String story) {
        ArrayList<String> uuids = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT uuid FROM story_parts WHERE owner = ? AND story = ?",
                new String[]{String.valueOf(owner), story})) {
            while (cursor.moveToNext()) {
                uuids.add(cursor.getString(0));
            }
        }
        return uuids;
    }

    /**
     * Forgets a deleted story, keeping only its row emptied: a copy of its marker seen later, such as one from the
     * server's archive, then finds it known and does not bring it back. Its messages stay listed as parts, so whatever
     * of them is still on the device stays out of the chat.
     */
    synchronized void deleteStory(long owner, String story, int revision) {
        String[] key = {String.valueOf(owner), story};
        SQLiteDatabase db = getWritableDatabase();
        ContentValues emptied = new ContentValues();
        emptied.put("gone", Math.max(0, revision));
        emptied.put("expire", 0);
        emptied.put("pinned", 0);
        emptied.put("body", "");
        emptied.putNull("file");
        db.update("stories", emptied, "owner = ? AND story = ?", key);
        db.delete("story_files", "owner = ? AND story = ?", key);
        db.delete("story_views", "owner = ? AND story = ?", key);
    }

    /** The stories with their file here still showing at {@code now}, of one person or (owner 0) everyone, oldest first. */
    synchronized List<StoryRow> activeStories(long owner, int now) {
        String where = "file IS NOT NULL AND expire > ?" + (owner != 0 ? " AND owner = ?" : "");
        String[] args = owner != 0 ? new String[]{String.valueOf(now), String.valueOf(owner)} : new String[]{String.valueOf(now)};
        return storyRows("SELECT " + STORY_COLUMNS + " FROM stories WHERE " + where + " ORDER BY id", args);
    }

    /** A person's stories with these ids, with their file here. */
    synchronized List<StoryRow> storiesById(long owner, List<Integer> storyIds) {
        ArrayList<StoryRow> rows = new ArrayList<>();
        for (int storyId : storyIds) {
            rows.addAll(storyRows("SELECT " + STORY_COLUMNS + " FROM stories WHERE owner = ? AND id = ? AND file IS NOT NULL",
                    new String[]{String.valueOf(owner), String.valueOf(storyId)}));
        }
        return rows;
    }

    /** A person's stories with their file here, newest first, below {@code beforeId} unless it is 0; all or only those kept on the profile. */
    synchronized List<StoryRow> storiesBefore(long owner, boolean pinnedOnly, int beforeId, int limit) {
        String where = "owner = ? AND file IS NOT NULL" + (pinnedOnly ? " AND pinned = 1" : "") + (beforeId != 0 ? " AND id < ?" : "");
        String[] args = beforeId != 0 ? new String[]{String.valueOf(owner), String.valueOf(beforeId)} : new String[]{String.valueOf(owner)};
        return storyRows("SELECT " + STORY_COLUMNS + " FROM stories WHERE " + where + " ORDER BY id DESC LIMIT " + Math.max(1, Math.min(limit, 200)), args);
    }

    private List<StoryRow> storyRows(String query, String[] args) {
        ArrayList<StoryRow> rows = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(query, args)) {
            while (cursor.moveToNext()) {
                rows.add(new StoryRow(cursor));
            }
        }
        return rows;
    }

    synchronized int storyReadMax(long owner) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT max_id FROM story_reads WHERE owner = ?", new String[]{String.valueOf(owner)})) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        }
    }

    /** Records that a person's stories up to this id were seen here; an older one changes nothing. */
    synchronized void putStoryReadMax(long owner, int maxId) {
        if (maxId <= storyReadMax(owner)) {
            return;
        }
        ContentValues values = new ContentValues();
        values.put("owner", owner);
        values.put("max_id", maxId);
        getWritableDatabase().insertWithOnConflict("story_reads", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /**
     * The files sent together as one album: the file message (its uuid), the album (the id of the album's first
     * file as its sender named it, which every file of the album is attached to) and who sent it.
     */
    private static void createAlbums(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE albums (uuid TEXT PRIMARY KEY, album TEXT NOT NULL, sender TEXT NOT NULL)");
    }

    synchronized void putAlbumItem(String uuid, String album, String sender) {
        ContentValues values = new ContentValues();
        values.put("uuid", uuid);
        values.put("album", album);
        values.put("sender", sender);
        getWritableDatabase().insertWithOnConflict("albums", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** {album, sender} of a file sent in an album, or null for a file sent on its own. */
    synchronized String[] albumOf(String uuid) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT album, sender FROM albums WHERE uuid = ?", new String[]{uuid})) {
            return cursor.moveToFirst() ? new String[]{cursor.getString(0), cursor.getString(1)} : null;
        }
    }

    /**
     * The captions of photos and files: the caption's own message (its uuid), the id of the file message it is
     * attached to (our uuid for ours, the sender's stanza id for theirs), who wrote it, and its text, so the file
     * shows its caption even before the caption's own message is out.
     */
    private static void createCaptions(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE captions (uuid TEXT PRIMARY KEY, target TEXT NOT NULL, sender TEXT NOT NULL, text TEXT NOT NULL)");
        db.execSQL("CREATE INDEX captions_target ON captions (target)");
    }

    synchronized void putCaption(String uuid, String target, String sender, String text) {
        ContentValues values = new ContentValues();
        values.put("uuid", uuid);
        values.put("target", target);
        values.put("sender", sender);
        values.put("text", ColumnCodec.encode(CAPTION_TEXT, uuid, text));
        getWritableDatabase().insertWithOnConflict("captions", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** Forgets a caption that did not go out, so its file shows none. */
    synchronized void removeCaption(String uuid) {
        getWritableDatabase().delete("captions", "uuid = ?", new String[]{uuid});
    }

    /** The caption a sender attached to this message, by any of its ids; null when none. */
    synchronized String captionFor(String sender, String... targets) {
        for (String target : targets) {
            if (target == null) continue;
            try (Cursor cursor = getReadableDatabase().rawQuery("SELECT uuid, text FROM captions WHERE target = ? AND sender = ? ORDER BY rowid DESC LIMIT 1",
                    new String[]{target, sender})) {
                if (cursor.moveToFirst()) return ColumnCodec.decode(CAPTION_TEXT, cursor.getString(0), cursor.getString(1));
            }
        }
        return null;
    }

    synchronized java.util.Set<String> captionUuids() {
        java.util.HashSet<String> uuids = new java.util.HashSet<>();
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT uuid FROM captions", null)) {
            while (cursor.moveToNext()) uuids.add(cursor.getString(0));
        }
        return uuids;
    }

    /** {target, sender} of a caption message, or null when the message is no caption. */
    synchronized String[] captionOf(String uuid) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT target, sender FROM captions WHERE uuid = ?", new String[]{uuid})) {
            return cursor.moveToFirst() ? new String[]{cursor.getString(0), cursor.getString(1)} : null;
        }
    }

    /**
     * sent_media keeps a sent file as Telegram described it, with the waveform and name the engine
     * does not know. sends lets a message Telegram resends after a restart find the original.
     */
    private static void createSendTables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE sent_media (id INTEGER PRIMARY KEY, media BLOB NOT NULL)");
        db.execSQL("CREATE TABLE sends (random_id INTEGER PRIMARY KEY, uuid TEXT NOT NULL)");
    }

    // Phogram: with a passcode, a sent file's description (its name, title, waveform) is kept with the content key, as
    // Base64 text through the codec; without one, and in rows written before, it stays bytes.
    private static final String SENT_MEDIA = "sent_media.media";

    synchronized void putSentMedia(int id, byte[] media) {
        ContentValues values = new ContentValues();
        values.put("id", id);
        String encoded = ColumnCodec.encode(SENT_MEDIA, String.valueOf(id), android.util.Base64.encodeToString(media, android.util.Base64.NO_WRAP));
        if (ColumnCodec.isEncoded(encoded)) {
            values.put("media", encoded);
        } else {
            values.put("media", media);
        }
        getWritableDatabase().insertWithOnConflict("sent_media", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    synchronized byte[] sentMedia(int id) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT media FROM sent_media WHERE id = ?", new String[]{String.valueOf(id)})) {
            if (!cursor.moveToFirst()) {
                return null;
            }
            if (cursor.getType(0) == Cursor.FIELD_TYPE_BLOB) {
                return cursor.getBlob(0);
            }
            String media = ColumnCodec.decode(SENT_MEDIA, String.valueOf(id), cursor.getString(0));
            if (ColumnCodec.isEncoded(media)) {
                // The content key is shut: as if there were none, which the callers handle.
                return null;
            }
            try {
                return android.util.Base64.decode(media, android.util.Base64.NO_WRAP);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    synchronized void rememberSend(long randomId, String uuid) {
        ContentValues values = new ContentValues();
        values.put("random_id", randomId);
        values.put("uuid", uuid);
        getWritableDatabase().insertWithOnConflict("sends", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    synchronized String sendUuid(long randomId) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT uuid FROM sends WHERE random_id = ?", new String[]{String.valueOf(randomId)})) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    synchronized void forgetSend(long randomId) {
        getWritableDatabase().delete("sends", "random_id = ?", new String[]{String.valueOf(randomId)});
    }

    /** When a contact had read up to which message, which Telegram shows as a message's read time. */
    private static void createReads(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE reads (peer INTEGER NOT NULL, max_id INTEGER NOT NULL, date INTEGER NOT NULL)");
    }

    synchronized void addRead(long peer, int maxId, int date) {
        ContentValues values = new ContentValues();
        values.put("peer", peer);
        values.put("max_id", maxId);
        values.put("date", date);
        getWritableDatabase().insert("reads", null, values);
    }

    /** Returns when the contact first had read this message, or 0 when that is not known. */
    synchronized int readDate(long peer, int messageId) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT MIN(date) FROM reads WHERE peer = ? AND max_id >= ?",
                new String[]{String.valueOf(peer), String.valueOf(messageId)})) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        }
    }

    /**
     * When each room member had read up to which message: a member who read a message has read every one
     * before it, as Telegram counts a group read. Rows older than Telegram shows readers for are dropped.
     */
    private static void createRoomReads(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE room_reads (room INTEGER NOT NULL, reader INTEGER NOT NULL, max_id INTEGER NOT NULL, date INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX room_reads_room ON room_reads (room, max_id)");
    }

    private static final int ROOM_READS_KEPT_SECONDS = 8 * 86400;

    synchronized void addRoomRead(long room, long reader, int maxId, int date) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues values = new ContentValues();
        values.put("room", room);
        values.put("reader", reader);
        values.put("max_id", maxId);
        values.put("date", date);
        db.insert("room_reads", null, values);
        db.delete("room_reads", "date < ?", new String[]{String.valueOf(date - ROOM_READS_KEPT_SECONDS)});
    }

    /** The newest message anyone else has read in the room, or 0. */
    synchronized int roomReadMax(long room) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT MAX(max_id) FROM room_reads WHERE room = ?",
                new String[]{String.valueOf(room)})) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        }
    }

    /** Who has read this room message, each with when they first had read it. */
    synchronized Map<Long, Integer> roomReaders(long room, int messageId) {
        Map<Long, Integer> readers = new HashMap<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT reader, MIN(date) FROM room_reads WHERE room = ? AND max_id >= ? GROUP BY reader",
                new String[]{String.valueOf(room), String.valueOf(messageId)})) {
            while (cursor.moveToNext()) {
                readers.put(cursor.getLong(0), cursor.getInt(1));
            }
        }
        return readers;
    }

    /** An edit gives the engine's message a new uuid, and Telegram must keep seeing the same message. */
    synchronized void replaceUuid(String previous, String current) {
        Integer id = messageIds.remove(previous);
        ContentValues values = new ContentValues();
        values.put("uuid", current);
        getWritableDatabase().update("messages", values, "uuid = ?", new String[]{previous});
        if (id != null) {
            messageIds.put(current, id);
        }
    }

    /**
     * Runs work that may number many messages at once in one transaction. Each new id is a write,
     * and a chat opened for the first time would otherwise wait for hundreds of separate commits.
     */
    synchronized <T> T inTransaction(java.util.function.Supplier<T> work) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            T result = work.get();
            db.setTransactionSuccessful();
            return result;
        } finally {
            db.endTransaction();
        }
    }

    synchronized long peerId(String jid) {
        Long known = peerIds.get(jid);
        if (known != null) {
            return known;
        }
        SQLiteDatabase db = getWritableDatabase();
        long row = -1;
        try (Cursor cursor = db.rawQuery("SELECT id FROM peers WHERE jid = ?", new String[]{jid})) {
            if (cursor.moveToFirst()) {
                row = cursor.getLong(0);
            }
        }
        if (row == -1) {
            ContentValues values = new ContentValues();
            values.put("jid", jid);
            row = db.insertOrThrow("peers", null, values);
        }
        long id = row + PEER_ID_OFFSET;
        peerIds.put(jid, id);
        return id;
    }

    synchronized String peerJid(long id) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT jid FROM peers WHERE id = ?", new String[]{String.valueOf(id - PEER_ID_OFFSET)})) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    /** Returns the id of a message, or 0 when Telegram has not seen it yet. */
    synchronized int findMessage(String uuid) {
        Integer known = messageIds.get(uuid);
        if (known != null) {
            return known;
        }
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT id FROM messages WHERE uuid = ?", new String[]{uuid})) {
            if (cursor.moveToFirst()) {
                int id = cursor.getInt(0);
                messageIds.put(uuid, id);
                return id;
            }
        }
        return 0;
    }

    synchronized int messageId(String uuid, long timeMillis) {
        int id = findMessage(uuid);
        if (id != 0) {
            return id;
        }
        SQLiteDatabase db = getWritableDatabase();
        id = (int) Math.max(1, (timeMillis / 1000 - EPOCH_SECONDS) * IDS_PER_SECOND);
        if (isMessageIdTaken(db, id)) {
            // The first free one after it, found in one query however many are taken in a row.
            try (Cursor cursor = db.rawQuery("SELECT m.id + 1 FROM messages m WHERE m.id >= ?"
                    + " AND NOT EXISTS (SELECT 1 FROM messages n WHERE n.id = m.id + 1) ORDER BY m.id LIMIT 1", new String[]{String.valueOf(id)})) {
                cursor.moveToFirst();
                id = cursor.getInt(0);
            }
        }
        ContentValues values = new ContentValues();
        values.put("id", id);
        values.put("uuid", uuid);
        values.put("time", timeMillis);
        db.insertOrThrow("messages", null, values);
        messageIds.put(uuid, id);
        return id;
    }

    private static boolean isMessageIdTaken(SQLiteDatabase db, int id) {
        try (Cursor cursor = db.rawQuery("SELECT 1 FROM messages WHERE id = ?", new String[]{String.valueOf(id)})) {
            return cursor.moveToFirst();
        }
    }

    synchronized void setMessagePts(int id, int pts, long channel) {
        ContentValues values = new ContentValues();
        values.put("pts", pts);
        values.put("channel", channel);
        getWritableDatabase().update("messages", values, "id = ?", new String[]{String.valueOf(id)});
    }

    /** Returns the room a message was sent to Telegram in, or 0 for a one-to-one chat. */
    synchronized long channelOf(int id) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT channel FROM messages WHERE id = ?", new String[]{String.valueOf(id)})) {
            return cursor.moveToFirst() ? cursor.getLong(0) : 0;
        }
    }

    /** Returns a room's messages sent to Telegram after the room's own pts. */
    synchronized Set<String> channelMessagesAfterPts(long channel, int pts) {
        HashSet<String> uuids = new HashSet<>();
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT uuid FROM messages WHERE channel = ? AND pts > ?", new String[]{String.valueOf(channel), String.valueOf(pts)})) {
            while (cursor.moveToNext()) {
                uuids.add(cursor.getString(0));
            }
        }
        return uuids;
    }

    synchronized void setMessagePts(int id, int pts) {
        ContentValues values = new ContentValues();
        values.put("pts", pts);
        getWritableDatabase().update("messages", values, "id = ?", new String[]{String.valueOf(id)});
    }

    /** Returns the messages sent to Telegram as updates after the given pts. */
    synchronized Set<String> messagesAfterPts(int pts) {
        HashSet<String> uuids = new HashSet<>();
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT uuid FROM messages WHERE channel = 0 AND pts > ?", new String[]{String.valueOf(pts)})) {
            while (cursor.moveToNext()) {
                uuids.add(cursor.getString(0));
            }
        }
        return uuids;
    }

    /** Returns the engine's id of a message, or null for an id Telegram was never given. */
    synchronized String messageUuid(int id) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT uuid FROM messages WHERE id = ?", new String[]{String.valueOf(id)})) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    /** Returns the time a message was sent, or -1 for an unknown id. */
    synchronized long messageTime(int id) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT time FROM messages WHERE id = ?", new String[]{String.valueOf(id)})) {
            return cursor.moveToFirst() ? cursor.getLong(0) : -1;
        }
    }
}
