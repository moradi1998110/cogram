package app.phogram.dbbench;

import android.database.Cursor;

import java.util.Random;
import java.util.UUID;

/** Made-up chats in the shape of the engine's messages table, and rows in the shape of Telegram's messages_v2. */
final class Schema {

    static final int CONVERSATIONS = 200;
    static final int PAGE = 50;
    static final String ARABIC_TERM = "اجتماع";
    static final String ENGLISH_TERM = "meeting";
    /** In every messages database, so its file can be searched for readable text. */
    static final String MARKER = "phogramreadablemarker";

    private static final int VERSION = 55;
    private static final int BATCH = 500;
    private static final long FIRST_TIME = 1_700_000_000_000L;
    private static final String[] WORDS = {
            "السلام", "عليكم", "الموعد", "غدا", "اليوم", "المشروع", "الصور", "الملف", "الطريق", "البيت", "العمل", "شكرا",
            "وصلت", "سأتصل", "بعد", "قليل", "المدرسة", "السيارة", "الخريطة", "الرسالة", "كيف", "الحال", "بخير",
            "hello", "today", "tomorrow", "photo", "file", "please", "call", "project", "thanks", "okay", "later", "road"};

    private Schema() {
    }

    static String conversation(int index) {
        return "conversation-" + index;
    }

    static long time(int number) {
        return FIRST_TIME + number * 1000L;
    }

    /** The engine's messages, their indexes, and the full-text index with its triggers (DatabaseBackend). */
    static void createMessages(Db db) {
        db.exec("CREATE TABLE conversations(uuid TEXT PRIMARY KEY, name TEXT)");
        db.exec("CREATE TABLE messages(uuid TEXT PRIMARY KEY, conversationUuid TEXT, timeSent NUMBER, counterpart TEXT,"
                + " trueCounterpart TEXT, body TEXT, encryption NUMBER, status NUMBER, type NUMBER, relativeFilePath TEXT,"
                + " sharedStorage BOOLEAN NOT NULL DEFAULT 1, serverMsgId TEXT, axolotl_fingerprint TEXT, carbon INTEGER,"
                + " edited TEXT, read NUMBER DEFAULT 1, oob INTEGER, errorMsg TEXT, readByMarkers TEXT,"
                + " markable NUMBER DEFAULT 0, deleted NUMBER DEFAULT 0, bodyLanguage TEXT, occupantId TEXT, reactions TEXT,"
                + " remoteMsgId TEXT, FOREIGN KEY(conversationUuid) REFERENCES conversations(uuid) ON DELETE CASCADE)");
        db.exec("CREATE INDEX message_time_index ON messages(timeSent)");
        db.exec("CREATE INDEX message_conversation_index ON messages(conversationUuid)");
        db.exec("CREATE INDEX message_deleted_index ON messages(deleted)");
        db.exec("CREATE INDEX message_file_path_index ON messages(relativeFilePath)");
        db.exec("CREATE INDEX message_type_index ON messages(type)");
        db.exec("CREATE VIRTUAL TABLE messages_index USING fts4"
                + " (uuid,body,notindexed=\"uuid\",content=\"messages\",tokenize='unicode61')");
        db.exec("CREATE TRIGGER after_message_insert AFTER INSERT ON messages"
                + " BEGIN INSERT INTO messages_index(rowid,uuid,body) VALUES(NEW.rowid,NEW.uuid,NEW.body); END;");
        db.exec("CREATE TRIGGER after_message_update UPDATE OF uuid,body ON messages"
                + " BEGIN UPDATE messages_index SET body=NEW.body,uuid=NEW.uuid WHERE rowid=OLD.rowid; END;");
        db.exec("CREATE TRIGGER after_message_delete AFTER DELETE ON messages"
                + " BEGIN DELETE FROM messages_index WHERE rowid=OLD.rowid; END;");
        db.transaction(() -> {
            for (int i = 0; i < CONVERSATIONS; i++) {
                db.exec("INSERT INTO conversations VALUES(?,?)", conversation(i), "name " + i);
            }
        });
        db.exec("PRAGMA user_version = " + VERSION);
    }

    /** Finds a chat's newest messages without reading all its others, as the engine's own index makes it do. */
    static void indexChatsByTime(Db db) {
        db.exec("DROP INDEX message_conversation_index");
        db.exec("CREATE INDEX message_conversation_index ON messages(conversationUuid, timeSent)");
    }

    /**
     * Full-text triggers that take the old words out while the row still holds them. The engine's run after the change,
     * when the index can no longer read them from the row, so the words of deleted and edited messages stay in it.
     */
    static void repairTriggers(Db db) {
        db.exec("DROP TRIGGER after_message_update");
        db.exec("DROP TRIGGER after_message_delete");
        db.exec("CREATE TRIGGER before_message_update BEFORE UPDATE OF uuid,body ON messages"
                + " BEGIN DELETE FROM messages_index WHERE rowid=OLD.rowid; END;");
        db.exec("CREATE TRIGGER after_message_update AFTER UPDATE OF uuid,body ON messages"
                + " BEGIN INSERT INTO messages_index(rowid,uuid,body) VALUES(NEW.rowid,NEW.uuid,NEW.body); END;");
        db.exec("CREATE TRIGGER before_message_delete BEFORE DELETE ON messages"
                + " BEGIN DELETE FROM messages_index WHERE rowid=OLD.rowid; END;");
    }

    /** Adds the messages numbered from 0 up to count; the same numbers always give the same messages. */
    static void addMessages(Db db, int count) {
        inBatches(db, count, number -> addMessage(db, number));
    }

    static void addMessage(Db db, int number) {
        Random random = new Random(number);
        db.exec("INSERT INTO messages(uuid,conversationUuid,timeSent,counterpart,body,encryption,status,type,serverMsgId,"
                        + "axolotl_fingerprint,carbon,remoteMsgId) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                uuid(random), conversation(random.nextInt(CONVERSATIONS)), time(number),
                "user" + random.nextInt(CONVERSATIONS) + "@example.org/phone", body(random, number), 5, 2, 0,
                Long.toString(random.nextLong() >>> 1), hex(random, 66), 0, uuid(random));
    }

    /** Telegram's own copy of the messages: serialized blobs. */
    static void createBlobs(Db db, int count) {
        db.exec("CREATE TABLE messages_v2(mid INTEGER, uid INTEGER, read_state INTEGER, date INTEGER, data BLOB, out INTEGER,"
                + " PRIMARY KEY(mid, uid))");
        db.exec("CREATE INDEX uid_date_mid_idx_messages_v2 ON messages_v2(uid, date DESC, mid DESC)");
        inBatches(db, count, number -> {
            Random random = new Random(number);
            byte[] data = new byte[300 + random.nextInt(1200)];
            random.nextBytes(data);
            db.exec("INSERT INTO messages_v2 VALUES(?,?,?,?,?,?)",
                    number, random.nextInt(CONVERSATIONS), 3, number, data, number & 1);
        });
    }

    /** Reads every column of every row, as the app does to build its messages, and returns the number of rows. */
    static int readAll(Cursor cursor) {
        try (cursor) {
            int rows = 0;
            int columns = cursor.getColumnCount();
            while (cursor.moveToNext()) {
                for (int i = 0; i < columns; i++) {
                    if (cursor.getType(i) == Cursor.FIELD_TYPE_BLOB) {
                        cursor.getBlob(i);
                    } else {
                        cursor.getString(i);
                    }
                }
                rows++;
            }
            return rows;
        }
    }

    private interface Row {
        void add(int number);
    }

    private static void inBatches(Db db, int count, Row row) {
        for (int start = 0; start < count; start += BATCH) {
            int from = start;
            int to = Math.min(start + BATCH, count);
            db.transaction(() -> {
                for (int i = from; i < to; i++) {
                    row.add(i);
                }
            });
        }
    }

    private static String body(Random random, int number) {
        int words = 3 + random.nextInt(random.nextInt(10) == 0 ? 80 : 15);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < words; i++) {
            text.append(WORDS[random.nextInt(WORDS.length)]).append(' ');
        }
        if (number % 400 == 0) text.append(ARABIC_TERM).append(' ');
        if (number % 400 == 1) text.append(ENGLISH_TERM).append(' ');
        if (number % 1000 == 2) text.append(MARKER).append(' ');
        return text.append(number).toString();
    }

    private static String uuid(Random random) {
        return new UUID(random.nextLong(), random.nextLong()).toString();
    }

    private static String hex(Random random, int digits) {
        StringBuilder text = new StringBuilder(digits);
        for (int i = 0; i < digits; i++) {
            text.append(Character.forDigit(random.nextInt(16), 16));
        }
        return text.toString();
    }
}
