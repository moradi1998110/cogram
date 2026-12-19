package app.phogram.dbbench;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;

import org.telegram.cogram.DataKeyCheck;
import org.telegram.cogram.ContentColumnsCheck;
import org.telegram.cogram.ContentKeyCheck;
import org.telegram.cogram.ContentMigrationCheck;
import org.telegram.cogram.LockMachineCheck;
import org.telegram.cogram.MediaStoreCheck;
import org.telegram.cogram.MediaViewCheck;
import org.telegram.cogram.MemfdCheck;
import org.telegram.cogram.PasscodeCheck;
import org.telegram.cogram.DataMoveCheck;
import org.telegram.cogram.SettingsCheck;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** Runs every measurement and writes the report, a line at a time. */
final class Benchmark {

    /** The plan's limits: what encryption may add before the next stages must be thought over again. */
    private static final double MAX_OPEN_MILLIS = 150;
    private static final double MAX_RATIO = 1.20;
    private static final String[] LIMITED = {
            Measurement.START, Measurement.PAGE, Measurement.RECEIVE, Measurement.SEARCH_ARABIC, Measurement.SEARCH_ENGLISH, Measurement.TELEGRAM_PAGE};

    private static final int WARMUP_MESSAGES = 2000;
    private static final String MESSAGES_FILE = "messages.db";

    private final Context context;
    private final int count;
    private final Consumer<String> report;
    private final String key = CipherDb.rawKey(randomBytes());

    Benchmark(Context context, int count, Consumer<String> report) {
        this.context = context;
        this.count = count;
        this.report = report;
    }

    /** @return whether the copied data passed every check; being slow is reported but is not a failure */
    boolean run() throws Exception {
        File directory = new File(context.getCacheDir(), "bench");
        delete(directory);
        if (!directory.mkdirs()) throw new IOException("cannot make " + directory);
        try {
            describeDevice();
            checkKeyStore();
            boolean keyPassed = checkDataKey();
            compareSpeed(directory);
            return migrate(directory) && keyPassed;
        } finally {
            delete(directory);
        }
    }

    private void describeDevice() {
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        context.getSystemService(ActivityManager.class).getMemoryInfo(memory);
        line("device %s %s, Android %s (SDK %d), %s", Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE,
                Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS[0]);
        line("memory %d MB, cores %d, messages %d", memory.totalMem >> 20, Runtime.getRuntime().availableProcessors(), count);
    }

    private void checkKeyStore() {
        try {
            KeyStoreCheck check = KeyStoreCheck.run(randomBytes());
            line("keystore %s, unwrap %.1f ms (p95 %.1f)", check.level, check.unwrap.median(), check.unwrap.high());
        } catch (Exception e) {
            line("keystore FAILED: %s", e);
        }
    }

    /** The type of the mount that holds the directory. */
    private static String fileSystem(File directory) throws Exception {
        String path = directory.getCanonicalPath() + '/';
        String type = "unknown";
        int longest = 0;
        try (BufferedReader mounts = new BufferedReader(new FileReader("/proc/self/mounts"))) {
            for (String mount = mounts.readLine(); mount != null; mount = mounts.readLine()) {
                String[] fields = mount.split(" ");
                if (fields.length < 3) continue;
                String point = fields[1].endsWith("/") ? fields[1] : fields[1] + '/';
                if (point.length() >= longest && path.startsWith(point)) {
                    longest = point.length();
                    type = fields[2];
                }
            }
        }
        return type;
    }

    private boolean checkDataKey() throws Exception {
        String lasting = DataKeyCheck.lasting(context);
        line("lasting key: %s", lasting);
        boolean keyPassed = listChecks(DataKeyCheck.run(context)) && !lasting.startsWith("FAILED");
        boolean movePassed = listChecks(DataMoveCheck.run(context));
        boolean settingsPassed = listChecks(SettingsCheck.run(context));
        long passcodeMillis = PasscodeCheck.millis();
        line("passcode hash: %d ms", passcodeMillis);
        // Entering the passcode waits for it; longer than this would feel like the app hung.
        boolean passcodePassed = listChecks(PasscodeCheck.run()) && passcodeMillis < 3_000;
        boolean contentKeyPassed = listChecks(ContentKeyCheck.run(context)) & listChecks(ContentColumnsCheck.run(context))
                & listChecks(ContentMigrationCheck.run(context));
        boolean lockPassed = listChecks(LockMachineCheck.run());
        boolean mediaPassed = listChecks(MediaStoreCheck.run(context));
        boolean viewPassed = listChecks(MediaViewCheck.run(context));
        boolean memfdPassed = listChecks(MemfdCheck.run(context));
        return memfdPassed && viewPassed && mediaPassed && lockPassed && settingsPassed && passcodePassed && contentKeyPassed && movePassed && keyPassed;
    }

    private boolean listChecks(Map<String, String> checks) {
        boolean passed = true;
        for (Map.Entry<String, String> check : checks.entrySet()) {
            line("check %s: %s", check.getKey(), check.getValue() == null ? "ok" : "FAILED, " + check.getValue());
            passed &= check.getValue() == null;
        }
        return passed;
    }

    private void compareSpeed(File directory) throws Exception {
        Db.Opener system = SystemDb::open;
        Db.Opener plain = (file, wal) -> CipherDb.open(file, wal, null);
        Db.Opener encrypted = (file, wal) -> CipherDb.open(file, wal, key);
        Db.Opener cached = (file, wal) -> CipherDb.openTuned(file, wal, key);
        // A small first round lets the phone compile the code and raise its clock; its numbers are dropped.
        for (Db.Opener opener : new Db.Opener[]{system, plain, encrypted}) {
            measure(directory, "warmup", opener, WARMUP_MESSAGES, false);
            delete(new File(directory, "warmup"));
        }
        Measurement today = measure(directory, "system", system, count, false);
        Measurement library = measure(directory, "plain", plain, count, false);
        Measurement simple = measure(directory, "encrypted", encrypted, count, false);
        Measurement tuned = measure(directory, "tuned", cached, count, true);
        describeLibrary(directory);
        line("journal today %s, encrypted %s, tuned %s", today.journal, simple.journal, tuned.journal);
        delete(new File(directory, "plain"));
        delete(new File(directory, "encrypted"));
        delete(new File(directory, "tuned"));

        line("");
        line("median ms (p95): today | library without a key | encrypted | encrypted and tuned | tuned/today");
        for (Map.Entry<String, Timing> entry : today.timings.entrySet()) {
            String name = entry.getKey();
            Timing before = entry.getValue();
            Timing after = tuned.timings.get(name);
            line("%s: %.2f (%.2f) | %.2f | %.2f | %.2f (%.2f) | x%.2f", name, before.median(), before.high(),
                    library.timings.get(name).median(), simple.timings.get(name).median(), after.median(), after.high(),
                    after.median() / before.median());
        }
        line("");
        line("file system: %s", fileSystem(directory));
        line("receive today: %s", Measurement.describeReceiving(system, new File(directory, "receive1.db")));
        line("receive encrypted: %s", Measurement.describeReceiving(encrypted, new File(directory, "receive2.db")));
        line("receive tuned: %s", Measurement.describeReceiving(cached, new File(directory, "receive3.db")));
        line("");
        double added = tuned.timings.get(Measurement.OPEN).median() - today.timings.get(Measurement.OPEN).median();
        line("limit %s: +%.1f ms of %.0f, %s", Measurement.OPEN, added, MAX_OPEN_MILLIS, added < MAX_OPEN_MILLIS ? "within" : "OVER");
        for (String name : LIMITED) {
            double ratio = tuned.timings.get(name).median() / today.timings.get(name).median();
            line("limit %s: x%.2f of %.2f, %s", name, ratio, MAX_RATIO, ratio < MAX_RATIO ? "within" : "OVER");
        }
    }

    private static Measurement measure(File directory, String name, Db.Opener opener, int count, boolean tuned)
            throws Exception {
        File own = new File(directory, name);
        if (!own.mkdir()) throw new IOException("cannot make " + own);
        return Measurement.run(opener, new File(own, MESSAGES_FILE), new File(own, "blobs.db"), count, tuned);
    }

    private void describeLibrary(File directory) {
        try (Db system = SystemDb.open(new File(directory, "system/" + MESSAGES_FILE), false);
             Db encrypted = CipherDb.open(new File(directory, "encrypted/" + MESSAGES_FILE), false, key)) {
            String version = "SELECT sqlite_version()";
            line("SQLite today %s, SQLCipher %s on SQLite %s, %s %s", system.scalar(version),
                    encrypted.scalar("PRAGMA cipher_version"), encrypted.scalar(version),
                    encrypted.scalar("PRAGMA cipher_provider"), encrypted.scalar("PRAGMA cipher_provider_version"));
        }
    }

    private boolean migrate(File directory) throws Exception {
        File source = new File(directory, "system/" + MESSAGES_FILE);
        File target = new File(directory, "moved.db");
        Migration migration = Migration.run(source, target, key, CipherDb.rawKey(randomBytes()));
        line("");
        line("move with its checks %.0f ms, %d KB became %d KB", migration.exportMillis,
                source.length() >> 10, target.length() >> 10);
        line("row numbers kept: %b", migration.rowNumbersKept);
        return listChecks(migration.checks);
    }

    private void line(String format, Object... args) {
        report.accept(String.format(Locale.US, format, args));
    }

    private static byte[] randomBytes() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    private static void delete(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                delete(child);
            }
        }
        file.delete();
    }
}
