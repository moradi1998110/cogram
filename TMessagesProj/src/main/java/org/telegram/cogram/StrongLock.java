package org.telegram.cogram;

import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Process;
import android.util.Base64;
import android.util.Log;

import androidx.core.content.ContextCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.security.SecureRandom;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * What a Phogram passcode protects beyond Telegram's own lock screen.
 *
 * <ul>
 * <li>When the app locks, the content key leaves memory and Telegram's database closes, so only the passcode reads
 * them again; the engine goes on receiving, and writes what comes sealed (see ContentColumns).</li>
 * <li>It locks when the phone is plugged into a computer for data, and, if chosen, when the screen turns off.</li>
 * <li>If chosen, everything is erased after a number of wrong passcodes, or at once by a second, duress, passcode.</li>
 * </ul>
 * Erasing deletes the keys first, so that what is left of the files cannot be read even before they are deleted.
 */
public final class StrongLock {

    private static final String TAG = "StrongLock";
    private static final String PREFERENCES = "phogram_protection";
    private static final String SCREEN_OFF = "lock_on_screen_off";
    private static final String ERASE_AFTER = "erase_after_tries";
    private static final String DURESS_SALT = "duress_salt";
    private static final String DURESS_HASH = "duress_hash";
    // The broadcast Android sends as USB connects and disconnects; not in the public API, though long stable.
    private static final String ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE";
    private static final String EXTRA_USB_CONNECTED = "connected";
    // The app's own alarm for the auto-lock, which comes also when the activity has finished.
    private static final String ACTION_AUTO_LOCK = "app.phogram.action.AUTO_LOCK";

    /** The numbers of wrong passcodes one can choose to erase after; 0 is never. */
    public static final int[] ERASE_CHOICES = {0, 5, 10, 15};

    private static final Executor WORKER = Executors.newSingleThreadExecutor();
    private static boolean usbConnected;
    private static boolean listening;

    private StrongLock() {
    }

    private static Context context() {
        return org.telegram.messenger.ApplicationLoader.applicationContext;
    }

    private static SharedPreferences preferences() {
        return EncryptedPreferences.of(context(), PREFERENCES);
    }

    /** Listens for the phone being plugged into a computer. Called once as the app starts. */
    public static synchronized void listen(Context context) {
        if (listening) {
            return;
        }
        listening = true;
        BroadcastReceiver usb = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                boolean connected = intent.getBooleanExtra(EXTRA_USB_CONNECTED, false);
                boolean wasConnected = usbConnected;
                usbConnected = connected;
                // Only as it connects: the first, sticky, answer says only how it is now.
                if (connected && !wasConnected && !isInitialStickyBroadcast()) {
                    lockNow();
                }
            }
        };
        try {
            ContextCompat.registerReceiver(context, usb, new IntentFilter(ACTION_USB_STATE), ContextCompat.RECEIVER_NOT_EXPORTED);
        } catch (RuntimeException e) {
            Log.w(TAG, "no USB state: " + e.getClass().getSimpleName());
        }
        BroadcastReceiver autoLock = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                // Only while the app is still away and its time ran out; coming back cancels the alarm, but one may be on
                // its way. As needShowPasscode reckons it, without changing what it keeps.
                int now = (int) (android.os.SystemClock.elapsedRealtime() / 1000);
                if (SharedConfig.lastPauseTime != 0 && SharedConfig.autoLockIn != 0
                        && SharedConfig.lastPauseTime + SharedConfig.autoLockIn <= now) {
                    lockNow();
                }
            }
        };
        try {
            ContextCompat.registerReceiver(context, autoLock, new IntentFilter(ACTION_AUTO_LOCK), ContextCompat.RECEIVER_NOT_EXPORTED);
        } catch (RuntimeException e) {
            Log.w(TAG, "no auto-lock alarm: " + e.getClass().getSimpleName());
        }
    }

    private static android.app.PendingIntent autoLockIntent(Context context) {
        Intent intent = new Intent(ACTION_AUTO_LOCK).setPackage(context.getPackageName());
        return android.app.PendingIntent.getBroadcast(context, 0, intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * The app went away and locks after the delay, with a Phogram passcode: by an alarm on the time since boot, which
     * goes on while the phone sleeps and comes also after the activity has finished, unlike the activity's own timer.
     * Not exact (that would need a permission), so it may come somewhat later while the phone sleeps.
     */
    public static void scheduleLock(long delayMs) {
        Context context = context();
        if (context == null || !ContentKey.of(context).needsPasscode()) {
            return;
        }
        try {
            android.app.AlarmManager alarms = (android.app.AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            alarms.set(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, android.os.SystemClock.elapsedRealtime() + delayMs,
                    autoLockIntent(context));
        } catch (RuntimeException e) {
            Log.w(TAG, "the auto-lock alarm was not set: " + e.getClass().getSimpleName());
        }
    }

    /** The app came back before it locked. */
    public static void cancelScheduledLock() {
        Context context = context();
        if (context == null) {
            return;
        }
        try {
            android.app.AlarmManager alarms = (android.app.AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            alarms.cancel(autoLockIntent(context));
        } catch (RuntimeException e) {
            Log.w(TAG, "the auto-lock alarm was not cancelled: " + e.getClass().getSimpleName());
        }
    }

    /** The screen turned off. */
    public static void onScreenOff() {
        if (!DataVault.isLocked() && isLockOnScreenOff()) {
            lockNow();
        }
    }

    /** Locks the app now, as its auto-lock would, when a passcode is set. */
    public static void lockNow() {
        if (DataVault.isLocked()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (SharedConfig.passcodeHash.length() == 0) {
                return;
            }
            if (SharedConfig.appLocked) {
                // Locked already; the key leaves memory if it is still there (it returns at once otherwise).
                onAppLocked();
                return;
            }
            SharedConfig.appLocked = true;
            SharedConfig.saveConfig();
            LaunchActivity activity = LaunchActivity.instance;
            if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                // It calls onAppLocked.
                activity.showPasscodeActivity(false, false, -1, -1, null, null);
            } else {
                onAppLocked();
            }
        });
    }

    /**
     * The app locked: the content key leaves memory and Telegram's databases close, until the passcode. Nothing changes
     * without a Phogram passcode, or once it is locked already.
     */
    public static void onAppLocked() {
        // Notifications already shown are drawn again without names and text, as Telegram's own auto-lock does. Posted,
        // so that it runs once the lock screen is up and Telegram counts as waiting for the passcode.
        AndroidUtilities.runOnUIThread(StrongLock::hideNotificationText);
        ContentKey key = ContentKey.of(context());
        if (!key.needsPasscode() || !key.isOpen()) {
            return;
        }
        WORKER.execute(() -> {
            key.lock();
            LockedNotice.startCounting();
            // Its databases are opened again as the key now asks: the empty one, until the passcode.
            MessagesStorage.reopenForContentKey();
            Log.i(TAG, "locked: the content key left memory");
        });
    }

    /**
     * Keeps the fingerprint copy of the content key as the passcode's settings say: made while the key is open and
     * the fingerprint is to unlock, deleted when it is not. Called after the passcode and as the setting changes.
     */
    public static void updateBiometric() {
        ContentKey key = ContentKey.of(context());
        boolean wanted = SharedConfig.useFingerprintLock && key.needsPasscode() && strongBiometrics();
        WORKER.execute(() -> {
            if (!wanted) {
                key.disableBiometric();
            } else if (!key.hasBiometric() && !key.enableBiometric()) {
                Log.w(TAG, "the fingerprint does not open the content key; the passcode does");
            }
        });
    }

    private static boolean strongBiometrics() {
        try {
            return androidx.biometric.BiometricManager.from(context()).canAuthenticate(
                    androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG) == androidx.biometric.BiometricManager.BIOMETRIC_SUCCESS;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void hideNotificationText() {
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            if (UserConfig.getInstance(account).isClientActivated()) {
                NotificationsController.getInstance(account).showNotifications();
            }
        }
    }

    public static boolean isLockOnScreenOff() {
        return preferences().getBoolean(SCREEN_OFF, false);
    }

    public static void setLockOnScreenOff(boolean value) {
        preferences().edit().putBoolean(SCREEN_OFF, value).apply();
    }

    /** The number of wrong passcodes everything is erased after; 0 for never. */
    public static int eraseAfter() {
        return preferences().getInt(ERASE_AFTER, 0);
    }

    public static void setEraseAfter(int tries) {
        preferences().edit().putInt(ERASE_AFTER, tries).apply();
    }

    /** Called with each wrong passcode; erases everything once there were as many as chosen. */
    public static void onWrongPasscode(int tries) {
        int limit = eraseAfter();
        if (limit > 0 && tries >= limit) {
            Log.w(TAG, "erasing after " + tries + " wrong passcodes");
            erase();
        }
    }

    public static boolean hasDuressCode() {
        return preferences().getString(DURESS_HASH, null) != null;
    }

    /**
     * Keeps a duress code. Refused when it is the passcode itself, which the content key tells; for a PIN it must be
     * a PIN too, as it is entered on the same keys. Takes a moment.
     */
    public static boolean setDuressCode(String code) {
        if (code == null || code.length() < 4) {
            return false;
        }
        if (SharedConfig.passcodeType == SharedConfig.PASSCODE_TYPE_PIN && !code.matches("\\d{4}")) {
            return false;
        }
        ContentKey key = ContentKey.of(context());
        if (!key.needsPasscode() || key.verify(code)) {
            return false;
        }
        byte[] salt = new byte[PasscodeHash.SALT_LENGTH];
        new SecureRandom().nextBytes(salt);
        preferences().edit()
                .putString(DURESS_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(DURESS_HASH, PasscodeHash.make(code, salt))
                .apply();
        return true;
    }

    public static void removeDuressCode() {
        preferences().edit().remove(DURESS_SALT).remove(DURESS_HASH).apply();
    }

    /**
     * Whether the passcode entered is the duress code; it then erases everything, and the app ends. The hash is made
     * whether or not it matches, so that the time taken tells nothing.
     */
    public static boolean checkDuress(String passcode) {
        if (matchesDuress(passcode)) {
            erase();
            return true;
        }
        return false;
    }

    /** Whether the code is the duress code, without erasing anything. Takes a moment when there is one. */
    private static boolean matchesDuress(String passcode) {
        SharedPreferences preferences = preferences();
        String hash = preferences.getString(DURESS_HASH, null);
        String salt = preferences.getString(DURESS_SALT, null);
        if (hash == null || salt == null) {
            return false;
        }
        byte[] saltBytes;
        try {
            saltBytes = Base64.decode(salt, Base64.NO_WRAP);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return PasscodeHash.matches(passcode, saltBytes, hash);
    }

    /** A new passcode that is the duress code takes its place: the duress code goes, so the passcode erases nothing. */
    public static void onNewPasscode(String passcode) {
        if (matchesDuress(passcode)) {
            removeDuressCode();
        }
    }

    /** The passcode was removed: what it protected with goes with it. */
    public static void clearSettings() {
        preferences().edit().remove(SCREEN_OFF).remove(ERASE_AFTER).remove(DURESS_SALT).remove(DURESS_HASH).apply();
    }

    /**
     * Erases everything of the app: first the keys, which leaves the rest unreadable at once, then all its data as
     * Android's "clear storage" does, which ends the app. It opens again as new.
     */
    public static void erase() {
        Context context = context();
        try {
            ContentKey.of(context).reset();
        } catch (RuntimeException e) {
            Log.e(TAG, "the content key was not deleted: " + e.getClass().getSimpleName());
        }
        try {
            DataKey.of(context).destroy();
        } catch (RuntimeException e) {
            Log.e(TAG, "the data key was not deleted: " + e.getClass().getSimpleName());
        }
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager != null && manager.clearApplicationUserData()) {
            return;
        }
        // Android refused: the files are deleted here, and the app ends.
        for (File folder : new File[]{context.getFilesDir(), context.getCacheDir(), context.getNoBackupFilesDir(),
                new File(context.getApplicationInfo().dataDir, "databases"),
                new File(context.getApplicationInfo().dataDir, "shared_prefs")}) {
            deleteAll(folder);
        }
        Process.killProcess(Process.myPid());
    }

    private static void deleteAll(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteAll(child);
            }
        }
        if (!file.delete() && file.exists()) {
            Log.w(TAG, "not deleted: " + file.getName());
        }
    }
}
