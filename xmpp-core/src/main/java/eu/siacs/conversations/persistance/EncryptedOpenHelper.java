package eu.siacs.conversations.persistance;

import android.content.Context;
import android.util.Log;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;
import net.zetetic.database.sqlcipher.SQLiteConnection;
import net.zetetic.database.sqlcipher.SQLiteDatabase;
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook;
import net.zetetic.database.sqlcipher.SQLiteOpenHelper;

/**
 * A database in the app's own directory, encrypted when the app gives a key for it. The encrypted one has a file of its
 * own name, because an older version of the app would take it for a damaged one and delete it.
 */
public abstract class EncryptedOpenHelper extends SQLiteOpenHelper {

    static {
        System.loadLibrary("sqlcipher");
    }

    private static final String TAG = "EncryptedOpenHelper";

    /** Keeps more decrypted pages in memory than SQLite's 2 MB; set on every connection. */
    private static final SQLiteDatabaseHook LARGE_CACHE =
            new SQLiteDatabaseHook() {
                @Override
                public void preKey(final SQLiteConnection connection) {}

                @Override
                public void postKey(final SQLiteConnection connection) {
                    connection.execute("PRAGMA cache_size=-8192", null, null);
                }
            };

    /**
     * Until the app says, no database opens: opened plain while its encrypted form is the one in use, it would start
     * empty, and what it holds would seem lost.
     */
    private static volatile Function<String, byte[]> keys =
            name -> {
                throw new IllegalStateException("opened before the keys were set: " + name);
            };

    /**
     * @param keys gives each database's key by its name, or null where it is not encrypted. Set it before the first
     *     database is made.
     */
    public static void setKeys(final Function<String, byte[]> keys) {
        EncryptedOpenHelper.keys = keys;
    }

    /** The name of the file that holds a database's encrypted form. */
    public static String encryptedName(final String name) {
        return name + "-encrypted";
    }

    /** SQLCipher's notation for 32 bytes used as the key itself, without deriving one from a password. */
    public static byte[] password(final byte[] key) {
        final StringBuilder text = new StringBuilder("x'");
        for (final byte b : key) {
            text.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
        }
        return text.append('\'').toString().getBytes(StandardCharsets.US_ASCII);
    }

    protected EncryptedOpenHelper(final Context context, final String name, final int version) {
        this(context, name, version, keys.apply(name));
    }

    private EncryptedOpenHelper(
            final Context context, final String name, final int version, final byte[] key) {
        super(
                context,
                key == null ? name : encryptedName(name),
                key == null ? new byte[0] : password(key),
                null,
                version,
                0,
                // The library's own handler deletes a database it takes for a damaged one.
                (database, exception) -> Log.e(TAG, name + " is damaged", exception),
                LARGE_CACHE,
                true);
    }

    /** Every change is on the disk when it returns, as with Android's SQLite; write-ahead logging alone lets it wait. */
    @Override
    public void onConfigure(final SQLiteDatabase db) {
        db.execSQL("PRAGMA synchronous=FULL");
    }
}
