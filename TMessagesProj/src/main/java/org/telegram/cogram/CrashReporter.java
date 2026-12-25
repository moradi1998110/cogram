package org.telegram.cogram;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Process;

import org.telegram.messenger.BuildVars;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Keeps the reason for the last crash where {@link CrashReportActivity} can read it, because the
 * app is tested on phones without adb. The activity runs in its own process so it still opens when
 * the main process crashes on every start.
 */
public final class CrashReporter {

    static final String REPORT_PROCESS_SUFFIX = ":report";
    private static final String CRASH_FILE = "cogram_crash.txt";
    private static final int MAX_CRASH_CHARS = 8000;
    private static final int MAX_EXIT_INFOS = 5;
    private static final int MAX_TRACE_BYTES = 512 * 1024;
    private static final int MAX_TRACE_CHARS = 20000;
    private static final int MIN_TRACE_RUN = 6;
    private static final String LOGCAT_LINES = "800";
    /** A crash's text may quote what the person had open; it is kept no longer than a report is likely needed. */
    private static final long MAX_CRASH_AGE_MILLIS = TimeUnit.DAYS.toMillis(7);
    /** Whose address it was is not needed to find a fault; the server's part is. */
    private static final Pattern ADDRESS = Pattern.compile("[A-Za-z0-9._%+-]+@([A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,})");

    private static Boolean reportProcess;

    private CrashReporter() {
    }

    public static synchronized boolean isReportProcess() {
        if (reportProcess == null) {
            reportProcess = readProcessName().endsWith(REPORT_PROCESS_SUFFIX);
        }
        return reportProcess;
    }

    private static String readProcessName() {
        byte[] buffer = new byte[256];
        try (FileInputStream stream = new FileInputStream("/proc/self/cmdline")) {
            int length = Math.max(stream.read(buffer), 0);
            int end = 0;
            while (end < length && buffer[end] != 0) {
                end++;
            }
            return new String(buffer, 0, end, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    public static void install(Context context) {
        File crash = new File(context.getFilesDir(), CRASH_FILE);
        if (crash.exists() && System.currentTimeMillis() - crash.lastModified() > MAX_CRASH_AGE_MILLIS && !crash.delete()) {
            android.util.Log.w("CrashReporter", "an old crash was not deleted");
        }
        // BuildVars sets its own handler when it loads, and that one must not replace this one.
        final boolean logsEnabled = BuildVars.LOGS_ENABLED;
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            error.printStackTrace();
            try {
                saveCrash(context, thread, error, logsEnabled);
                Intent intent = new Intent(context, CrashReportActivity.class);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                context.startActivity(intent);
            } catch (Throwable ignore) {

            }
            Process.killProcess(Process.myPid());
            System.exit(10);
        });
    }

    private static void saveCrash(Context context, Thread thread, Throwable error, boolean logsEnabled) throws Exception {
        try (PrintWriter writer = new PrintWriter(new FileOutputStream(new File(context.getFilesDir(), CRASH_FILE)))) {
            writer.println("Time: " + formatTime(System.currentTimeMillis()));
            writer.println("Thread: " + thread.getName() + ", logs enabled: " + logsEnabled);
            // What a crash for want of memory or threads ran out of. Before the trace, so that a long one cannot push
            // it out of the report; with no memory left even this may fail, and the trace still matters most.
            try {
                writer.println(processNumbers());
            } catch (OutOfMemoryError ignored) {
            }
            error.printStackTrace(writer);
        }
    }

    /** The process's threads, memory and mappings, as numbers only; empty for what cannot be read. */
    private static String processNumbers() {
        StringBuilder numbers = new StringBuilder("Process:");
        try (BufferedReader status = new BufferedReader(new FileReader("/proc/self/status"))) {
            for (String line = status.readLine(); line != null; line = status.readLine()) {
                if (line.startsWith("Threads:") || line.startsWith("VmSize:") || line.startsWith("VmRSS:")) {
                    numbers.append(' ').append(line.replaceAll("\\s+", " ")).append(';');
                }
            }
        } catch (IOException ignored) {
        }
        try (BufferedReader maps = new BufferedReader(new FileReader("/proc/self/maps"))) {
            int count = 0;
            while (maps.readLine() != null) {
                count++;
            }
            numbers.append(" mappings: ").append(count);
        } catch (IOException ignored) {
        }
        return numbers.toString();
    }

    private static String formatTime(long time) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(time));
    }

    static String buildReport(Context context) {
        StringBuilder report = new StringBuilder();
        appendDevice(context, report);
        report.append("Data key: ").append(DataKey.of(context).describe()).append('\n');
        report.append("Data files: ").append(DataVault.describeFiles(context)).append('\n');
        report.append("\n== Strict lock ==\n");
        try {
            StrongLock.describe(context, report);
        } catch (RuntimeException e) {
            report.append("not described: ").append(e).append('\n');
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            report.append("\n== Process exits ==\n");
            appendExitInfos(context, report);
        }
        report.append("\n== Last Java crash ==\n");
        appendCrashFile(context, report);
        report.append("\n== Logcat ==\n");
        appendLogcat(report);
        return ADDRESS.matcher(report).replaceAll("...@$1");
    }

    private static void appendDevice(Context context, StringBuilder report) {
        report.append("Now: ").append(formatTime(System.currentTimeMillis())).append('\n');
        report.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(", Android ").append(Build.VERSION.RELEASE)
                .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            report.append("App: ").append(context.getPackageName()).append(' ').append(info.versionName).append('\n');
        } catch (Exception e) {
            report.append("App: ").append(e).append('\n');
        }
    }

    private static void appendCrashFile(Context context, StringBuilder report) {
        File file = new File(context.getFilesDir(), CRASH_FILE);
        if (!file.exists()) {
            report.append("none\n");
            return;
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            // A stack overflow writes thousands of lines, which would push everything after it out of the report.
            int limit = report.length() + MAX_CRASH_CHARS;
            String line;
            while (report.length() < limit && (line = reader.readLine()) != null) {
                report.append(line).append('\n');
            }
        } catch (Exception e) {
            report.append(e).append('\n');
        }
    }

    private static void appendExitInfos(Context context, StringBuilder report) {
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        try {
            List<ApplicationExitInfo> infos = manager.getHistoricalProcessExitReasons(context.getPackageName(), 0, MAX_EXIT_INFOS);
            for (ApplicationExitInfo info : infos) {
                report.append(formatTime(info.getTimestamp()))
                        .append(' ').append(info.getProcessName())
                        .append(" reason=").append(exitReasonName(info.getReason()))
                        .append(" status=").append(info.getStatus())
                        .append(" description=").append(info.getDescription()).append('\n');
            }
            // Only the newest native crash or freeze is worth the space.
            for (ApplicationExitInfo info : infos) {
                int reason = info.getReason();
                if (reason == ApplicationExitInfo.REASON_CRASH_NATIVE || reason == ApplicationExitInfo.REASON_ANR) {
                    report.append("\n== Trace of ").append(formatTime(info.getTimestamp())).append(" ==\n");
                    appendTrace(info, report);
                    break;
                }
            }
        } catch (Exception e) {
            report.append(e).append('\n');
        }
    }

    private static String exitReasonName(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_EXIT_SELF:
                return "EXIT_SELF";
            case ApplicationExitInfo.REASON_SIGNALED:
                return "SIGNALED";
            case ApplicationExitInfo.REASON_LOW_MEMORY:
                return "LOW_MEMORY";
            case ApplicationExitInfo.REASON_CRASH:
                return "CRASH";
            case ApplicationExitInfo.REASON_CRASH_NATIVE:
                return "CRASH_NATIVE";
            case ApplicationExitInfo.REASON_ANR:
                return "ANR";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE:
                return "INITIALIZATION_FAILURE";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE:
                return "PERMISSION_CHANGE";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE:
                return "EXCESSIVE_RESOURCE_USAGE";
            case ApplicationExitInfo.REASON_USER_REQUESTED:
                return "USER_REQUESTED";
            case ApplicationExitInfo.REASON_USER_STOPPED:
                return "USER_STOPPED";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED:
                return "DEPENDENCY_DIED";
            case ApplicationExitInfo.REASON_OTHER:
                return "OTHER";
            default:
                return String.valueOf(reason);
        }
    }

    /**
     * Native traces are binary tombstones on recent Android. The crashing thread's backtrace comes
     * first, read from the tombstone's protobuf, since it is the one that explains the crash and the
     * readable text below lists every thread and gets cut off.
     */
    private static void appendTrace(ApplicationExitInfo info, StringBuilder report) throws Exception {
        byte[] data;
        try (InputStream stream = info.getTraceInputStream()) {
            if (stream == null) {
                report.append("none\n");
                return;
            }
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while (bytes.size() < MAX_TRACE_BYTES && (read = stream.read(buffer)) > 0) {
                bytes.write(buffer, 0, read);
            }
            data = bytes.toByteArray();
        }
        if (info.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE) {
            try {
                report.append(Tombstone.describeCrash(data));
            } catch (RuntimeException e) {
                report.append("unreadable tombstone: ").append(e).append('\n');
            }
        }
        StringBuilder trace = new StringBuilder();
        StringBuilder run = new StringBuilder();
        for (byte b : data) {
            int value = b;
            if (value >= 0x20 && value < 0x7f || value == '\t') {
                run.append((char) value);
            } else {
                if (run.length() >= MIN_TRACE_RUN) {
                    trace.append(run).append('\n');
                }
                run.setLength(0);
            }
        }
        if (run.length() >= MIN_TRACE_RUN) {
            trace.append(run).append('\n');
        }
        report.append("\n== All threads ==\n");
        report.append(trace, 0, Math.min(trace.length(), MAX_TRACE_CHARS));
    }

    private static void appendLogcat(StringBuilder report) {
        try {
            java.lang.Process logcat = Runtime.getRuntime().exec(new String[]{"logcat", "-d", "-t", LOGCAT_LINES, "-v", "time"});
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(logcat.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    report.append(line).append('\n');
                }
            }
        } catch (Exception e) {
            report.append(e).append('\n');
        }
    }
}
