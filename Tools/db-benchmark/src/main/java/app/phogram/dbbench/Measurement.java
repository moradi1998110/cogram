package app.phogram.dbbench;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/** What the app does with its databases all day, timed over one way of opening them. */
final class Measurement {

    static final String FILL = "fill";
    static final String OPEN = "open";
    static final String PAGE = "page";
    static final String START = "start";
    static final String SEARCH_ARABIC = "search_ar";
    static final String SEARCH_ENGLISH = "search_en";
    static final String RECEIVE = "receive";
    static final String TELEGRAM_PAGE = "telegram_page";

    final Map<String, Timing> timings = new LinkedHashMap<>();
    String journal;

    private Measurement() {
    }

    /**
     * Fills both files, which must not exist yet, and leaves them behind.
     *
     * @param tuned whether the messages get an index that fits how chats are read
     */
    static Measurement run(Db.Opener opener, File messages, File blobs, int count, boolean tuned) throws Exception {
        Measurement result = new Measurement();
        result.measureMessages(opener, messages, count, tuned);
        result.measureBlobs(opener, blobs, count / 2);
        return result;
    }

    private void measureMessages(Db.Opener opener, File file, int count, boolean tuned) throws Exception {
        try (Db db = openLikeEngine(opener, file)) {
            Schema.createMessages(db);
            if (tuned) Schema.indexChatsByTime(db);
            timings.put(FILL, Timing.of(1, i -> Schema.addMessages(db, count)));
            journal = db.scalar("PRAGMA journal_mode");
        }
        // Opening reads the schema and, when encrypted, checks the key; the query is the first thing a chat list needs.
        timings.put(OPEN, Timing.of(21, i -> {
            try (Db db = openLikeEngine(opener, file)) {
                if (Schema.readAll(db.query("SELECT * FROM messages ORDER BY timeSent DESC LIMIT 1")) != 1) {
                    throw new IllegalStateException("the newest message is missing");
                }
            }
        }));
        // What the engine does when it starts: every chat's newest page, over a fresh connection.
        timings.put(START, Timing.of(5, i -> {
            try (Db db = openLikeEngine(opener, file)) {
                for (int c = 0; c < Schema.CONVERSATIONS; c++) {
                    Schema.readAll(db.query("SELECT * FROM messages WHERE conversationUuid=? ORDER BY timeSent DESC LIMIT "
                            + Schema.PAGE, Schema.conversation(c)));
                }
            }
        }));
        try (Db db = openLikeEngine(opener, file)) {
            // The same seed for every way of opening, so all read the same pages.
            Random random = new Random(7);
            timings.put(PAGE, Timing.of(200, i -> Schema.readAll(db.query(
                    "SELECT * FROM messages WHERE conversationUuid=? AND timeSent<? ORDER BY timeSent DESC LIMIT " + Schema.PAGE,
                    Schema.conversation(random.nextInt(Schema.CONVERSATIONS)), Long.toString(Schema.time(somewhere(random, count)))))));
            timings.put(SEARCH_ARABIC, Timing.of(21, i -> search(db, Schema.ARABIC_TERM)));
            timings.put(SEARCH_ENGLISH, Timing.of(21, i -> search(db, Schema.ENGLISH_TERM)));
            timings.put(RECEIVE, Timing.of(100, i -> db.transaction(() -> Schema.addMessage(db, count + i))));
        }
    }

    private void measureBlobs(Db.Opener opener, File file, int count) throws Exception {
        // Telegram keeps its database in write-ahead logging.
        try (Db db = opener.open(file, true)) {
            Schema.createBlobs(db, count);
            Random random = new Random(9);
            timings.put(TELEGRAM_PAGE, Timing.of(200, i -> Schema.readAll(db.query(
                    "SELECT * FROM messages_v2 WHERE uid=CAST(? AS INTEGER) AND date<CAST(? AS INTEGER)"
                            + " ORDER BY date DESC, mid DESC LIMIT " + Schema.PAGE,
                    Integer.toString(random.nextInt(Schema.CONVERSATIONS)), Integer.toString(somewhere(random, count))))));
        }
    }

    /**
     * How long a received message takes to store, and what decides how often that waits for the disk. Where the file
     * system writes several pages as one (F2FS) and SQLite is built to use it, no journal file appears at all.
     *
     * @param synchronous SQLite's level, or null to keep the library's own
     */
    static String describeReceiving(Db.Opener opener, File file, boolean wal, String synchronous) throws Exception {
        int count = 2000;
        try (Db db = openLikeEngine(wal ? (path, ignored) -> opener.open(path, true) : opener, file)) {
            if (synchronous != null) db.exec("PRAGMA synchronous=" + synchronous);
            Schema.createMessages(db);
            Schema.addMessages(db, count);
            // The many messages at once may have left one, whatever a single message does.
            File journal = new File(file.getPath() + "-journal");
            journal.delete();
            Timing timing = Timing.of(200, i -> db.transaction(() -> Schema.addMessage(db, count + i)));
            return String.format(Locale.US, "%.2f (%.2f), journal %s, synchronous %s, journal file %s", timing.median(), timing.high(),
                    db.scalar("PRAGMA journal_mode"), db.scalar("PRAGMA synchronous"),
                    journal.exists() ? "used" : "none");
        }
    }

    /** With the settings DatabaseBackend gives its connection. */
    private static Db openLikeEngine(Db.Opener opener, File file) {
        Db db = opener.open(file, false);
        db.exec("PRAGMA foreign_keys=ON");
        db.scalar("PRAGMA secure_delete=ON");
        return db;
    }

    /** The engine's search, without its filters on the message's type; returns the number of messages found. */
    static int search(Db db, String term) {
        return Schema.readAll(db.query("SELECT messages.*, conversations.name FROM messages"
                + " JOIN conversations ON messages.conversationUuid=conversations.uuid"
                + " JOIN messages_index ON messages_index.rowid=messages.rowid"
                + " WHERE messages_index.body MATCH ? ORDER BY timeSent DESC", term));
    }

    /** A message's number, past the oldest fifth so that a full page is before it. */
    private static int somewhere(Random random, int count) {
        return count / 5 + random.nextInt(count - count / 5);
    }
}
