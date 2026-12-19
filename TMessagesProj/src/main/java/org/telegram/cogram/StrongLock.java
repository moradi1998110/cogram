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
    // The duress code is kept as an HMAC, by a keystore key that works only while the phone is unlocked, of its
    // Argon2id hash: a copy of the settings alone, or a phone taken while locked, gives no way to test codes.
    private static final String DURESS_ALIAS = "phogram-duress";
    private static final String DURESS_FORMAT = "k1:";
    // The broadcast Android sends as USB connects and disconnects; not in the public API, though long stable.
    private static final String ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE";
    private static final String EXTRA_USB_CONNECTED = "connected";
    // The app's own alarm for the auto-lock, which comes also when the activity has finished.
    private static final String ACTION_AUTO_LOCK = "app.phogram.action.AUTO_LOCK";

    /** The numbers of wrong passcodes one can choose to erase after; 0 is never. */
    public static final int[] ERASE_CHOICES = {0, 5, 10, 15};

    private static final Executor WORKER = Executors.newSingleThreadExecutor();
    /** The one owner of the lock's state; see LockMachine. */
    private static LockMachine machine;
    /** The settings' line last written to the log in this run. */
    private static String loggedSettings;
    // Whether the phone was plugged into a computer as the app was last unlocked: unlocking while plugged in is
    // allowed, and only a new connection locks again.
    private static volatile boolean usbAtUnlock;
    // The USB state last seen, so that the log tells only changes.
    private static volatile Boolean lastUsb;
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
        // Broadcasts to an app in the background may come late, merged or not at all (Android 14+, and some phones'
        // own freezers), so none is taken for a change: each says only how it is now, as does checkUsb.
        BroadcastReceiver usb = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (Intent.ACTION_POWER_DISCONNECTED.equals(intent.getAction())) {
                    onUsbState(false, "power");
                } else {
                    onUsbState(intent.getBooleanExtra(EXTRA_USB_CONNECTED, false), "usb");
                }
            }
        };
        try {
            ContextCompat.registerReceiver(context, usb, new IntentFilter(ACTION_USB_STATE), ContextCompat.RECEIVER_NOT_EXPORTED);
            ContextCompat.registerReceiver(context, usb, new IntentFilter(Intent.ACTION_POWER_DISCONNECTED),
                    ContextCompat.RECEIVER_NOT_EXPORTED);
        } catch (RuntimeException e) {
            Log.w(TAG, "no USB state: " + e.getClass().getSimpleName());
        }
        // The content key opens with the passcode, the fingerprint or a new passcode: the machine reads everything again.
        ContentKey.addOpenListener(() -> machine().opened());
        BroadcastReceiver autoLock = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                // Only while the app is still away and its time ran out; coming back cancels the alarm, but one may be on
                // its way. As needShowPasscode reckons it, without changing what it keeps.
                int now = (int) (android.os.SystemClock.elapsedRealtime() / 1000);
                if (SharedConfig.lastPauseTime != 0 && SharedConfig.autoLockIn != 0
                        && SharedConfig.lastPauseTime + SharedConfig.autoLockIn <= now) {
                    lockNow("auto-lock time ran out (alarm)");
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
            lockNow("screen off");
        }
    }

    /** Whether the phone is plugged into a computer now, as the system last said. */
    private static boolean usbConnectedNow() {
        try {
            Intent state = ContextCompat.registerReceiver(context(), null, new IntentFilter(ACTION_USB_STATE),
                    ContextCompat.RECEIVER_NOT_EXPORTED);
            return state != null && state.getBooleanExtra(EXTRA_USB_CONNECTED, false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * The one owner of the lock's state, made at the first use in the app's process. Telegram's databases take part:
     * once the key left memory they close, kept as they are, and the empty one opens until the passcode (the passcode
     * opens them again through DataVault's listener).
     */
    public static synchronized LockMachine machine() {
        if (machine == null) {
            machine = new LockMachine(ContentKey.of(context()), new LockMachine.Log() {
                @Override
                public void event(String line) {
                    LockLog.event(line);
                }

                @Override
                public void problem(String line) {
                    LockLog.problem(line);
                }
            }, new LockMachine.Screen() {
                @Override
                public boolean isUnlocked() {
                    return !SharedConfig.appLocked;
                }

                @Override
                public void showLock(String reason) {
                    AndroidUtilities.runOnUIThread(() -> {
                        // Shown unlocked, so lockNow locks it now.
                        SharedConfig.appLocked = false;
                        lockNow(reason);
                    });
                }
            }, android.os.SystemClock::elapsedRealtime);
            machine.addPart(new LockMachine.Part() {
                @Override
                public void afterLock() {
                    LockedNotice.startCounting();
                    MessagesStorage.reopenForContentKey();
                    // Checked once the databases closed and Telegram let go of the dialogs, which their queues do soon.
                    AndroidUtilities.runOnUIThread(StrongLock::checkForgotten, 3000);
                }
            });
        }
        return machine;
    }

    /** A part of what the lock closes and opens, such as the engine. */
    public static void addPart(LockMachine.Part part) {
        machine().addPart(part);
    }

    /** The lock screen let the app in: plugged into a computer then, it stays open until a new connection. */
    public static void onUnlocked() {
        usbAtUnlock = usbConnectedNow();
        ContentKey key = ContentKey.of(context());
        LockLog.event("lock screen let the app in; content key " + (key.isOpen() ? "open" : "shut")
                + ", plugged into a computer: " + usbAtUnlock);
        logSettings();
        // The machine checks it against the key, and locks again should the key be shut.
        machine().screenUnlocked();
    }

    /**
     * Called as the app comes to the screen: a connection whose broadcast was missed locks it all the same, and the
     * app, the key and the gates are checked to agree.
     */
    public static void checkUsb() {
        onUsbState(usbConnectedNow(), "resume");
        if (!DataVault.isLocked()) {
            machine().check("resume");
        }
    }

    /**
     * Plugged into a computer, and not as the app was last unlocked: it locks. Unplugged: the next connection locks.
     * Already locked, nothing changes (lockNow).
     */
    private static void onUsbState(boolean connected, String from) {
        Boolean before = lastUsb;
        lastUsb = connected;
        if (before == null || before != connected) {
            LockLog.event("USB " + (connected ? "plugged into a computer" : "not plugged into a computer") + " (seen by "
                    + from + ")");
        }
        if (!connected) {
            usbAtUnlock = false;
        } else if (!usbAtUnlock && !SharedConfig.appLocked) {
            lockNow("plugged into a computer (seen by " + from + ")");
        }
    }

    /** Locks the app now, as its auto-lock would, when a passcode is set; the reason goes to the lock's log. */
    public static void lockNow(String reason) {
        if (DataVault.isLocked()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (SharedConfig.passcodeHash.length() == 0) {
                return;
            }
            LockLog.event("locking: " + reason + (SharedConfig.appLocked ? ", already locked" : ""));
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
     * The check after a lock, once Telegram let go of what it read: no account holds dialogs or last messages in
     * memory while the app stays locked. On the main thread.
     */
    public static void checkForgotten() {
        checkForgotten(true);
    }

    /**
     * A load that began before the lock may still bring dialogs back, and a busy database may let them go late: the
     * first time, what is found is let go again and looked at once more, and only then is it a problem.
     */
    private static void checkForgotten(boolean first) {
        ContentKey key = ContentKey.of(context());
        if (!SharedConfig.appLocked || !key.needsPasscode() || key.isOpen()) {
            return;
        }
        int held = 0;
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            if (UserConfig.getInstance(account).isClientActivated()) {
                org.telegram.messenger.MessagesController controller = org.telegram.messenger.MessagesController.getInstance(account);
                int found = controller.dialogsInMemory();
                if (found > 0 && first) {
                    controller.forgetDialogsOnLock();
                }
                held += found;
            }
        }
        if (held > 0 && first) {
            AndroidUtilities.runOnUIThread(() -> checkForgotten(false), 3000);
        } else if (held > 0) {
            LockLog.problem(held + " dialogs or last messages of the chat list stayed in memory after locking");
        } else {
            LockLog.event("check: the chat list holds no dialogs or last messages");
        }
    }

    /**
     * The app locked: the content key leaves memory and Telegram's databases close, until the passcode (LockMachine).
     * Nothing changes without a Phogram passcode, or once it is locked already.
     */
    public static void onAppLocked() {
        // Notifications already shown are drawn again without names and text, as Telegram's own auto-lock does. Posted,
        // so that it runs once the lock screen is up and Telegram counts as waiting for the passcode.
        AndroidUtilities.runOnUIThread(StrongLock::hideNotificationText);
        if (DataVault.isLocked()) {
            return;
        }
        machine().lock("lock screen shown");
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
        logSettings();
    }

    /** The number of wrong passcodes everything is erased after; 0 for never. */
    public static int eraseAfter() {
        return preferences().getInt(ERASE_AFTER, 0);
    }

    public static void setEraseAfter(int tries) {
        preferences().edit().putInt(ERASE_AFTER, tries).apply();
        logSettings();
    }

    /**
     * The settings as they are now, written to the lock's log: the report's process cannot open the encrypted settings,
     * and reads them there. Whether each is on, never a code.
     */
    private static synchronized void logSettings() {
        try {
            String line = settingsLine(ContentKey.of(context()), preferences());
            // Once per change: each unlock is told twice (the key's listener and the lock screen).
            if (!line.equals(loggedSettings)) {
                loggedSettings = line;
                LockLog.event("settings: " + line);
            }
        } catch (RuntimeException e) {
            LockLog.problem("the settings were not read for the log: " + e.getClass().getSimpleName());
        }
    }

    private static String settingsLine(ContentKey key, SharedPreferences preferences) {
        int erase = preferences.getInt(ERASE_AFTER, 0);
        return "lock on screen off " + (preferences.getBoolean(SCREEN_OFF, false) ? "on" : "off")
                + ", erase after " + (erase == 0 ? "never" : erase + " wrong passcodes")
                + ", duress code " + (preferences.getString(DURESS_HASH, null) == null ? "none" : "set")
                + ", fingerprint copy of the key " + (key.hasBiometric() ? "kept" : "none");
    }

    /**
     * For the app's report: whether the strict lock is on, its settings, what a check of the stored keys finds now,
     * and the lock's log. Names no code and no key.
     */
    static void describe(Context context, StringBuilder report) {
        ContentKey key = ContentKey.of(context);
        boolean on = key.needsPasscode();
        report.append("Strict lock: ").append(on ? "on (the passcode wraps the content key)" : "off (no Phogram passcode)")
                .append('\n');
        // The report is made in a process of its own, which opens no database (CrashReporter): the encrypted settings
        // are read in the app only, and the log below has them as of the last unlock or change.
        boolean inApp = !CrashReporter.isReportProcess();
        SharedPreferences preferences = inApp ? preferences() : null;
        String duress = inApp ? preferences.getString(DURESS_HASH, null) : null;
        int erase = inApp ? preferences.getInt(ERASE_AFTER, 0) : 0;
        if (inApp) {
            report.append("Settings: ").append(settingsLine(key, preferences)).append('\n');
        } else {
            report.append("Settings: see the last \"settings:\" line of the log; fingerprint copy of the key ")
                    .append(key.hasBiometric() ? "kept" : "none").append('\n');
            report.append("Content key: shut in this report's process, which never opens it; the log tells the app's\n");
        }
        java.util.List<String> problems = new java.util.ArrayList<>();
        if (on && key.describe().contains("keystore only")) {
            problems.add("a copy of the content key is kept without the passcode");
        }
        if (on && !key.describe().contains(", pair")) {
            problems.add("no key pair: what comes while locked cannot be sealed");
        }
        if (!inApp && hasDuressKey() && !on) {
            problems.add("a duress code's keystore key is kept without a passcode");
        }
        if (duress != null && !duress.startsWith(DURESS_FORMAT)) {
            problems.add("the duress code is kept in an earlier form");
        } else if (duress != null && !hasDuressKey()) {
            problems.add("the duress code's keystore key is missing, so the code would not be recognised");
        }
        if (!on && (duress != null || erase > 0)) {
            problems.add("erase settings are kept without a passcode");
        }
        report.append("Checks now: ").append(problems.isEmpty() ? "ok" : LockLog.PROBLEM + android.text.TextUtils.join("; ", problems))
                .append('\n');
        java.util.List<String> lines = LockLog.read(context);
        if (lines == null) {
            report.append("Log: not readable without the data key\n");
            return;
        }
        int logged = 0;
        for (String line : lines) {
            if (line.contains(LockLog.PROBLEM)) {
                logged++;
            }
        }
        report.append("Problems in the log: ").append(logged).append(" of ").append(lines.size()).append(" lines\n");
        report.append("\n== Strict lock log (oldest first) ==\n");
        if (lines.isEmpty()) {
            report.append("empty\n");
        }
        for (String line : lines) {
            report.append(line).append('\n');
        }
    }

    private static boolean hasDuressKey() {
        try {
            java.security.KeyStore store = java.security.KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            return store.containsAlias(DURESS_ALIAS);
        } catch (java.security.GeneralSecurityException | java.io.IOException | RuntimeException e) {
            return false;
        }
    }

    /** Called with each wrong passcode; erases everything once there were as many as chosen. */
    public static void onWrongPasscode(int tries) {
        int limit = eraseAfter();
        LockLog.event("wrong passcode, try " + tries + (limit > 0 ? " of " + limit : ""));
        if (limit > 0 && tries >= limit) {
            Log.w(TAG, "erasing after " + tries + " wrong passcodes");
            LockLog.event("erasing after " + tries + " wrong passcodes");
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
        String hash;
        try {
            makeDuressKey();
            hash = duressHash(code, salt);
        } catch (java.security.GeneralSecurityException | java.io.IOException | RuntimeException e) {
            LockLog.problem("the duress code was not kept: " + e.getClass().getSimpleName());
            return false;
        }
        preferences().edit()
                .putString(DURESS_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(DURESS_HASH, hash)
                .apply();
        logSettings();
        return true;
    }

    public static void removeDuressCode() {
        preferences().edit().remove(DURESS_SALT).remove(DURESS_HASH).apply();
        deleteDuressKey();
        logSettings();
    }

    /** A new keystore key for the duress code, in place of any earlier one. */
    private static void makeDuressKey() throws java.security.GeneralSecurityException {
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            try {
                generateDuressKey(true);
                return;
            } catch (java.security.GeneralSecurityException | RuntimeException e) {
                // Some phones refuse it, as without a screen lock.
                Log.w(TAG, "duress key not bound to an unlocked phone: " + e.getClass().getSimpleName());
            }
        }
        generateDuressKey(false);
    }

    private static void generateDuressKey(boolean unlockedDevice) throws java.security.GeneralSecurityException {
        android.security.keystore.KeyGenParameterSpec.Builder spec = new android.security.keystore.KeyGenParameterSpec.Builder(
                DURESS_ALIAS, android.security.keystore.KeyProperties.PURPOSE_SIGN);
        if (unlockedDevice && android.os.Build.VERSION.SDK_INT >= 28) {
            spec.setUnlockedDeviceRequired(true);
        }
        javax.crypto.KeyGenerator generator = javax.crypto.KeyGenerator.getInstance(
                android.security.keystore.KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore");
        generator.init(spec.build());
        generator.generateKey();
    }

    private static void deleteDuressKey() {
        try {
            java.security.KeyStore store = java.security.KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            store.deleteEntry(DURESS_ALIAS);
        } catch (java.security.GeneralSecurityException | java.io.IOException | RuntimeException e) {
            Log.w(TAG, "the duress key was not deleted: " + e.getClass().getSimpleName());
        }
    }

    /** The stored form of a code: the keystore's HMAC of its Argon2id hash. */
    private static String duressHash(String code, byte[] salt) throws java.security.GeneralSecurityException, java.io.IOException {
        java.security.KeyStore store = java.security.KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        java.security.Key key = store.getKey(DURESS_ALIAS, null);
        if (key == null) {
            throw new java.security.UnrecoverableKeyException("no duress key");
        }
        byte[] derived = PasscodeHash.derive(code, salt);
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(key);
            return DURESS_FORMAT + Base64.encodeToString(mac.doFinal(derived), Base64.NO_WRAP);
        } finally {
            java.util.Arrays.fill(derived, (byte) 0);
        }
    }

    /**
     * Whether the passcode entered is the duress code; it then erases everything, and the app ends. The hash is made
     * whether or not it matches, so that the time taken tells nothing.
     */
    public static boolean checkDuress(String passcode) {
        if (matchesDuress(passcode)) {
            LockLog.event("duress code entered: erasing");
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
        if (!hash.startsWith(DURESS_FORMAT)) {
            // Kept in an earlier form, which a copy of the settings could test: it goes, and is to be set again.
            LockLog.event("a duress code of an earlier form was removed; it is to be set again");
            removeDuressCode();
            return false;
        }
        try {
            byte[] saltBytes = Base64.decode(salt, Base64.NO_WRAP);
            if (saltBytes.length != PasscodeHash.SALT_LENGTH) {
                return false;
            }
            return java.security.MessageDigest.isEqual(hash.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                    duressHash(passcode, saltBytes).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        } catch (java.security.GeneralSecurityException | java.io.IOException | RuntimeException e) {
            // The keystore lost its key, or the phone is locked: no code is taken for the duress code.
            LockLog.problem("the duress code was not checked: " + e.getClass().getSimpleName());
            return false;
        }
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
        deleteDuressKey();
    }

    /**
     * Erases everything of the app: first the keys, which leaves the rest unreadable at once, then all its data as
     * Android's "clear storage" does, which ends the app. It opens again as new.
     */
    public static void erase() {
        Context context = context();
        // From here nothing opens, whatever comes meanwhile.
        machine().erasing();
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
