package org.telegram.cogram;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import eu.siacs.conversations.persistance.ColumnCodec;
import eu.siacs.conversations.persistance.EncryptedOpenHelper;
import eu.siacs.conversations.services.XmppConnectionService;

/**
 * Decides whether the app's own databases are opened plain or encrypted, and moves them from one to the other.
 *
 * <p>They move together, while the app does not run: {@link DataMoveActivity} works in the crash report's process, and a
 * lock on a file, which Android releases when its process ends however it ends, keeps the app and the move apart. The
 * copies count from the moment {@link DataKey#setInUse} is written, after all were checked. The plain ones are deleted
 * once a later start of the app opened the encrypted ones.
 */
public final class DataVault {

    private static final String TAG = "DataVault";
    private static final String[] DATABASES = {"history", "cogram_ids.db", "phogram_drawings.db", "unified-push-distributor",
            SettingsDatabase.DATABASE};

    private static final String PREFERENCES = "data_move";
    private static final int MAX_ATTEMPTS = 3;
    private static final long SPARE_BYTES = 64L << 20;
    private static final int LOCK_PAUSE_MILLIS = 50;
    private static final int KEY_MILLIS = 500;
    private static final int TAKE_MILLIS = 10_000;
    /** A move that takes longer hangs; stopping it leaves the app its plain data. */
    private static final int MAX_MOVE_MILLIS = 10 * 60_000;

    /** Held as long as this process runs, or moves the data. */
    private static FileLock lock;
    private static boolean locked;
    /** Answers whether the key that an earlier start of the app made opens; null when there is none to move the data with. */
    private static FutureTask<Boolean> movable;
    /** The key the databases are opened with, once they are encrypted. */
    private static volatile DataKey ready;
    private static ContentColumns columns;

    private DataVault() {
    }

    /**
     * Prepares the databases for the app's process, waiting for a move that runs. Call it before anything opens one.
     *
     * @return false when the data cannot be opened; then nothing may start but {@link #redirect}
     */
    public static boolean open(Context context) {
        waitForMove(context);
        // Messages' text is read whether plain or encoded with the content key, and written encoded once a passcode wraps it.
        ColumnCodec.set(columns(context));
        // The engine's files the same way: read whether plain or encrypted (stage 2: nothing is written encrypted yet).
        MediaVault.install(context);
        updateContentWriting(context);
        listenForContentKey();
        DataKey key = DataKey.of(context);
        if (!key.isInUse()) {
            EncryptedOpenHelper.setKeys(name -> null);
            boolean made = key.isMade();
            FutureTask<Boolean> load = new FutureTask<>(() -> key.load() == DataKey.State.READY);
            new Thread(load, TAG).start();
            movable = made ? load : null;
            return true;
        }
        if (key.load() == DataKey.State.LOCKED) {
            Log.e(TAG, "the data does not open: " + key.describe());
            locked = true;
            // Whatever Android starts in this process needs the data; it ends quietly instead of in a crash report.
            Thread.setDefaultUncaughtExceptionHandler((thread, error) -> Process.killProcess(Process.myPid()));
            EncryptedOpenHelper.setKeys(name -> {
                throw new IllegalStateException("the data is locked");
            });
            return false;
        }
        EncryptedOpenHelper.setKeys(key::derive);
        ready = key;
        deletePlain(context, key);
        return true;
    }

    /** Once the passcode opens or wraps the content key, Telegram's databases move onto it; first of all who listen. */
    private static synchronized void listenForContentKey() {
        if (!cacheListening) {
            cacheListening = true;
            ContentKey.addOpenListener(org.telegram.messenger.MessagesStorage::reopenForContentKey);
        }
    }

    static synchronized ContentColumns columns(Context context) {
        if (columns == null) {
            columns = new ContentColumns(ContentKey.of(context));
        }
        return columns;
    }

    /**
     * Messages' text is written encoded while a passcode wraps the content key, as it is set or removed. Without a
     * passcode it is written plain, as before; text already encoded stays readable either way.
     */
    public static void updateContentWriting(Context context) {
        columns(context).setWriting(ContentKey.of(context).needsPasscode());
    }

    // Telegram's database of an account, as it is kept: plain, with the app's key, with the content key, and the empty
    // one it uses while the content key is shut.
    public static final String CACHE_PLAIN = "cache4.db";
    public static final String CACHE_DATA = "cache4.db-encrypted";
    public static final String CACHE_CONTENT = "cache4.db-content";
    public static final String CACHE_LOCKED = "cache4.db-locked";
    private static boolean cacheListening;

    /** Which of Telegram's databases an account opens, with its key, and whether another was deleted for it. */
    public static final class CacheChoice {
        public final String name;
        public final byte[] key;
        /** Another was deleted, so Telegram fills this one again from the engine, as after a reset. */
        public final boolean refill;

        CacheChoice(String name, byte[] key, boolean refill) {
            this.name = name;
            this.key = key;
            this.refill = refill;
        }
    }

    /**
     * The database Telegram opens for the account, or null while the data is kept plain. With a content key, also when the
     * data itself did not move to the app's key, it is the one that key opens; while a passcode keeps that key shut, an empty one under a key that lives only until the app
     * stops, so that nothing Telegram shows is readable before the passcode, and the one it opens after is kept as it
     * was. Without a content key it is the one the app's key opens. The ones no longer used are deleted.
     */
    public static CacheChoice cacheChoice(int account, File folder) {
        DataKey data = ready;
        String name = cacheName();
        if (CACHE_PLAIN.equals(name)) {
            return null;
        }
        byte[] key = null;
        if (CACHE_CONTENT.equals(name)) {
            key = ContentKey.of(org.telegram.messenger.ApplicationLoader.applicationContext).derive("telegram-cache4-" + account);
            if (key == null) {
                // Shut since it was asked.
                name = CACHE_LOCKED;
            }
        } else if (CACHE_DATA.equals(name) && data != null) {
            key = data.derive("telegram-cache4-" + account);
        }
        if (CACHE_LOCKED.equals(name)) {
            key = new byte[32];
            new java.security.SecureRandom().nextBytes(key);
            // What an earlier start left of it cannot be opened again.
            deleteCache(folder, CACHE_LOCKED);
            // Nor does a plain one stay beside it, readable without the passcode; the engine fills the next one again.
            deleteCache(folder, CACHE_PLAIN);
            return new CacheChoice(name, key, false);
        }
        if (key == null) {
            return null;
        }
        boolean refill = false;
        for (String other : new String[]{CACHE_PLAIN, CACHE_DATA, CACHE_CONTENT, CACHE_LOCKED}) {
            if (!other.equals(name) && deleteCache(folder, other) && !CACHE_LOCKED.equals(other)) {
                refill = true;
            }
        }
        return new CacheChoice(name, key, refill);
    }

    /** The name of the database Telegram should have open now, as {@link #cacheChoice} would choose it. */
    public static String cacheName() {
        ContentKey content = ContentKey.of(org.telegram.messenger.ApplicationLoader.applicationContext);
        if (!content.exists()) {
            return ready == null ? CACHE_PLAIN : CACHE_DATA;
        }
        if (content.isOpen() || !content.needsPasscode() && content.openWithoutPasscode()) {
            return CACHE_CONTENT;
        }
        // Shut, or a keystore that did not open it: the one it opens is kept for when it does.
        return CACHE_LOCKED;
    }

    /** Deletes one of Telegram's databases in the folder, and answers whether it was there. */
    private static boolean deleteCache(File folder, String name) {
        File main = new File(folder, name);
        boolean existed = main.exists();
        for (String suffix : new String[]{"", "-wal", "-shm", "-journal"}) {
            File file = new File(main.getPath() + suffix);
            if (file.exists() && !file.delete()) {
                Log.e(TAG, "not deleted: " + file.getName());
            }
        }
        return existed;
    }

    /** For the crash report: how each database is kept now. */
    static String describeFiles(Context context) {
        StringBuilder text = new StringBuilder();
        for (String name : DATABASES) {
            boolean plain = context.getDatabasePath(name).exists();
            boolean encrypted = context.getDatabasePath(EncryptedOpenHelper.encryptedName(name)).exists();
            if (text.length() > 0) {
                text.append(", ");
            }
            text.append(name).append(' ').append(encrypted ? (plain ? "encrypted, plain copy left" : "encrypted") : plain ? "plain" : "none");
        }
        boolean plain = new File(context.getFilesDir(), CACHE_PLAIN).exists();
        boolean encrypted = new File(context.getFilesDir(), CACHE_DATA).exists();
        text.append(", cache4.db ").append(encrypted ? (plain ? "encrypted, plain copy left" : "encrypted") : plain ? "plain" : "none");
        if (new File(context.getFilesDir(), CACHE_CONTENT).exists()) {
            text.append(", on the content key");
        }
        if (new File(context.getFilesDir(), CACHE_LOCKED).exists()) {
            text.append(", empty one while locked");
        }
        text.append(", content key ").append(ContentKey.of(context).describe());
        return text.toString();
    }

    /** Opens the screen that must come before the app's, if there is one; the caller then finishes. */
    /** Whether the data did not open at this start, so nothing that reads it may run. */
    public static boolean isLocked() {
        return locked;
    }

    public static boolean redirect(Activity activity) {
        if (locked) {
            activity.startActivity(new Intent(activity, DataLockedActivity.class));
            return true;
        }
        if (isMoveDue(activity)) {
            // Before the screen opens: should even that fail each time, the app still opens after a few.
            countAttempt(activity);
            activity.startActivity(new Intent(activity, DataMoveActivity.class));
            return true;
        }
        return false;
    }

    /** Whether to move the data now: the person just opened the app, and nothing runs that stopping it would cut. */
    private static boolean isMoveDue(Activity activity) {
        Intent intent = activity.getIntent();
        return movable != null
                && intent != null && Intent.ACTION_MAIN.equals(intent.getAction())
                && attempts(activity) < MAX_ATTEMPTS
                && hasSpace(activity)
                && !isBusy(activity)
                && isKeyReady();
    }

    /** Waits a moment for the keystore, which is slow at its first use; otherwise the data moves at a later start. */
    private static boolean isKeyReady() {
        try {
            return movable.get(KEY_MILLIS, TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException e) {
            Log.w(TAG, "the key is not ready: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    /** Calls, trips, live locations, music and the like all run in a service that shows a notification. */
    private static boolean isBusy(Context context) {
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        for (ActivityManager.RunningServiceInfo service : manager.getRunningServices(Integer.MAX_VALUE)) {
            if (service.foreground && !service.service.getClassName().equals(XmppConnectionService.class.getName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSpace(Context context) {
        long size = 0;
        for (String name : DATABASES) {
            File plain = context.getDatabasePath(name);
            size += plain.length() + new File(plain.getPath() + "-wal").length();
        }
        return context.getNoBackupFilesDir().getUsableSpace() > 2 * size + SPARE_BYTES;
    }

    /** Moves the data and answers whether it did; the app's process is stopped first. Not for the main thread. */
    static boolean move(Context context) {
        DataKey key = DataKey.of(context);
        try {
            if (!takeFromApp(context) || key.isInUse() || key.load() != DataKey.State.READY) {
                return false;
            }
            DataMove.copyAll(context.getDatabasePath(DATABASES[0]).getParentFile(), DATABASES, key);
            key.setInUse();
            return true;
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "the data was not moved", e);
            return false;
        } finally {
            release();
        }
    }

    /** Stops the app's process, for a new one to start with what is true now. */
    static void stopApp(Context context) {
        stop(context, context.getPackageName());
    }

    /** At most a few attempts for a version of the app, so that data that does not move is not in the way forever. */
    private static int attempts(Context context) {
        SharedPreferences preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        return preferences.getLong("installed", 0) == installed(context) ? preferences.getInt("attempts", 0) : 0;
    }

    private static void countAttempt(Context context) {
        // On the disk before the work, as the work may be what ends the process.
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                .putInt("attempts", attempts(context) + 1).putLong("installed", installed(context)).commit();
    }

    /** When this version of the app came, which is another time after every update. */
    private static long installed(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).lastUpdateTime;
        } catch (PackageManager.NameNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Before anything else opens the databases. Does nothing but look for files once the plain ones are gone. */
    private static void deletePlain(Context context, DataKey key) {
        boolean left = false;
        boolean open = true;
        for (String name : DATABASES) {
            File plain = context.getDatabasePath(name);
            if (plain.exists()) {
                left = true;
                open &= DataMove.opens(new File(plain.getParentFile(), EncryptedOpenHelper.encryptedName(name)),
                        EncryptedOpenHelper.password(key.derive(name)));
            }
        }
        if (!left || !open) {
            return;
        }
        SharedPreferences preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        if (!preferences.getBoolean("opened", false)) {
            preferences.edit().putBoolean("opened", true).commit();
            return;
        }
        for (String name : DATABASES) {
            DataMove.delete(context.getDatabasePath(name));
        }
    }

    private static void waitForMove(Context context) {
        long end = SystemClock.elapsedRealtime() + MAX_MOVE_MILLIS;
        try {
            while (!take(context)) {
                if (SystemClock.elapsedRealtime() > end) {
                    stop(context, context.getPackageName() + CrashReporter.REPORT_PROCESS_SUFFIX);
                }
                SystemClock.sleep(LOCK_PAUSE_MILLIS);
            }
        } catch (IOException e) {
            // Without the lock nothing moves either.
            Log.e(TAG, "no lock", e);
        }
    }

    private static boolean takeFromApp(Context context) throws IOException {
        long end = SystemClock.elapsedRealtime() + TAKE_MILLIS;
        // Android may start the app's process again at once, for its service; the next one then waits for the lock.
        while (!take(context)) {
            if (SystemClock.elapsedRealtime() > end) {
                return false;
            }
            stopApp(context);
            SystemClock.sleep(LOCK_PAUSE_MILLIS);
        }
        return true;
    }

    private static synchronized boolean take(Context context) throws IOException {
        if (lock == null) {
            RandomAccessFile file = new RandomAccessFile(new File(context.getNoBackupFilesDir(), "data-lock"), "rw");
            lock = file.getChannel().tryLock();
            if (lock == null) {
                file.close();
            }
        }
        return lock != null;
    }

    private static synchronized void release() {
        if (lock != null) {
            try {
                lock.channel().close();
            } catch (IOException e) {
                Log.e(TAG, "the lock was not released", e);
            }
            lock = null;
        }
    }

    private static void stop(Context context, String process) {
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> running = manager.getRunningAppProcesses();
        if (running == null) {
            return;
        }
        for (ActivityManager.RunningAppProcessInfo info : running) {
            if (info.uid == Process.myUid() && info.processName.equals(process)) {
                Process.killProcess(info.pid);
            }
        }
    }
}
