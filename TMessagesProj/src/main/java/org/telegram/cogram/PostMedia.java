package org.telegram.cogram;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.os.SystemClock;

import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.io.CipherOutputStream;
import org.bouncycastle.crypto.modes.AEADBlockCipher;
import org.bouncycastle.crypto.modes.GCMBlockCipher;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.FileStreamLoadOperation;
import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Locale;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.http.AesGcmURL;
import eu.siacs.conversations.http.HttpConnectionManager;
import eu.siacs.conversations.xmpp.manager.HttpUploadManager;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * The pictures and videos of posts: fetched once from their link with the engine's HTTP client, decrypted when the
 * link carries a key (aesgcm, as chats' files are), and kept in the app's cache, where Telegram reads them. A file is
 * kept only once its whole content checked out. A video plays from what is decrypted so far, so a server that altered
 * it could have some frames shown before the check stops it; a picture is shown only once whole and checked. The
 * last bytes of a video are given only after the check, so Telegram never keeps one that failed it.
 */
final class PostMedia {

    private static final String DIRECTORY = "posts";
    private static final String AESGCM = "aesgcm://";
    private static final int TAG_BYTES = 16;
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final long UPLOAD_MINUTES = 10;
    private static final int UPLOAD_TIMEOUT_SECONDS = 60;
    // A server may answer a while after the whole file reached it, while it stores it.
    private static final int ANSWER_TIMEOUT_SECONDS = 180;
    private static final int UPLOAD_TRIES = 3;
    private static final long RETRY_MS = 5_000;
    private static final String OCTET_STREAM = "application/octet-stream";
    static final int THUMB_SIDE = 64;
    // One download for each file, however many parts of it Telegram asks for at once.
    private static final ConcurrentHashMap<String, Download> DOWNLOADS = new ConcurrentHashMap<>();
    private static final long MAX_BYTES = 300L * 1024 * 1024;
    private static final long TRIM_TO_BYTES = 200L * 1024 * 1024;
    private static final long MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;
    private static final long TRIM_EVERY_MS = 60L * 60 * 1000;
    private static final java.util.concurrent.atomic.AtomicLong TRIMMED = new java.util.concurrent.atomic.AtomicLong();
    // A download nobody asked for a part of in this long stops; it starts over when asked again.
    private static final long IDLE_MS = 60_000;
    // One nobody asked for in this long before its turn came is let go: the user scrolled past it.
    private static final long QUEUED_MS = 120_000;
    // Videos and pictures download apart, so a long video never holds up a picture.
    private static final int VIDEO_SLOTS = 2;
    // One with no more than this left to come finishes rather than give way, which would cost more than it saves.
    private static final long NEARLY_BYTES = 2L * 1024 * 1024;
    private static final ThreadPoolExecutor VIDEOS = downloads(VIDEO_SLOTS);
    private static final ThreadPoolExecutor PICTURES = downloads(3);
    // Files that could not be fetched, so that whoever asks again at once does not make a request each time.
    private static final RetryLater FAILED = new RetryLater();
    private static final int LOGGED_FAILURES = 30;
    private static final AtomicInteger LOGGED = new AtomicInteger();
    private static final int LOGGED_VIDEOS = 60;
    private static final long LEFT_MS = 2_000;
    private static final long QUICK_MS = 1_000;
    private static final AtomicInteger VIDEOS_LOGGED = new AtomicInteger();
    // The name of each file asked for, by the id Telegram knows it by.
    private static final ConcurrentHashMap<Long, String> NAMES = new ConcurrentHashMap<>();
    // The video playing on the screen (0: none), and the page that plays it. Written on the UI thread.
    private static volatile long watched;
    private static Object watcher;
    // The end of a video fetched apart (see VideoStart) begins at a multiple of this, as Telegram's parts do.
    private static final int END_STEP = 128 * 1024;
    private static final int MAX_END_BYTES = 8 * 1024 * 1024;
    private static final int HEAD_BYTES = 64 * 1024;
    // Set once the server answered a request for part of a file with something else.
    private static volatile boolean wholeFilesOnly;
    private static final AtomicBoolean RANGES_TOLD = new AtomicBoolean();
    private static final long TELL_MS = 250;
    private static final AtomicBoolean TELLING = new AtomicBoolean();
    /** What the pages showing posts run, on the UI thread, as downloads move on. */
    static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();

    private PostMedia() {
    }

    /** Threads that take the file asked for last first, which is the one on the screen. */
    private static ThreadPoolExecutor downloads(int count) {
        return new ThreadPoolExecutor(count, count, 0, TimeUnit.SECONDS, new LinkedBlockingDeque<Runnable>() {
            @Override
            public boolean offer(Runnable download) {
                return offerFirst(download);
            }
        });
    }

    /** Takes a part of a file asked for: from the file given, or its bytes themselves; both null when there is none. */
    interface Answer {
        void take(File file, byte[] bytes);
    }

    /**
     * Gives {@code answer} a post's picture or video, which Telegram knows by {@code id}, once the bytes from
     * {@code offset} to {@code end} are here, so a video plays while it loads: the whole file once it checked out, or
     * the part decrypted so far. One already here is given at once; for another the download starts once, and answers
     * from its own thread, so no thread waits. Gives nulls when the file cannot be had, or it failed its check (a part
     * already read then goes no further).
     */
    static void file(Context context, long id, Posts.Media media, long offset, long end, Answer answer) {
        if (!Posts.isMediaUrl(media.url)) {
            answer.take(null, null);
            return;
        }
        File directory = new File(context.getCacheDir(), DIRECTORY);
        trim(directory);
        String name = sha256(media.url);
        NAMES.put(id, name);
        File file = new File(directory, name);
        if (file.isFile()) {
            used(file);
            answer.take(file, null);
            return;
        }
        if (FAILED.tooSoon(name, SystemClock.elapsedRealtime()) || !directory.isDirectory() && !directory.mkdirs()) {
            answer.take(null, null);
            return;
        }
        Download download = DOWNLOADS.computeIfAbsent(name, key -> {
            Download started = new Download(context, media, new File(directory, name + ".part"), file, name);
            started.queue().execute(started);
            return started;
        });
        download.answer(offset, end, answer);
        goFirst(download);
    }

    /** Puts a download still queued first, the user being back at it, though never before the video being watched. */
    private static void goFirst(Download download) {
        synchronized (VIDEOS) {
            download.requeue();
            Download playing = download(watched);
            if (playing == null || !playing.video || playing.running) {
                return;
            }
            playing.requeue();
            // It waits for no other: one of those the user went past stops, and goes on from there later.
            Download longest = null;
            int others = 0;
            for (Download other : DOWNLOADS.values()) {
                if (other == playing || !other.video || !other.running) {
                    continue;
                }
                if (other.givingWay) {
                    return;
                }
                others++;
                if (!other.isNearlyHere() && (longest == null || other.asked < longest.asked)) {
                    longest = other;
                }
            }
            if (others >= VIDEO_SLOTS && longest != null) {
                longest.giveWay();
            }
        }
    }

    private static Download download(long id) {
        String name = NAMES.get(id);
        return name == null ? null : DOWNLOADS.get(name);
    }

    /** A page plays this video now: it is fetched before any other. On the UI thread, as {@link #leave}. */
    static void watch(Object page, int account, TLRPC.Document document) {
        watcher = page;
        watched = document.id;
        prioritize(account, document, FileLoader.PRIORITY_HIGH);
        Download download = download(document.id);
        if (download != null) {
            goFirst(download);
        }
    }

    /** The page stopped playing this video, which now gives way to others, unless another page took it over. */
    static void leave(Object page, int account, TLRPC.Document document) {
        if (watcher != page && watched == document.id) {
            return;
        }
        if (watcher == page) {
            watcher = null;
            watched = 0;
        }
        prioritize(account, document, FileLoader.PRIORITY_LOW);
    }

    /** Telegram's own order of loads, which asks for the parts, as its story viewer sets it. */
    private static void prioritize(int account, TLRPC.Document document, int priority) {
        FileStreamLoadOperation.setPriorityForDocument(document, priority);
        FileLoader.getInstance(account).changePriority(priority, document, null, null, null, null, null);
    }

    /**
     * Ends every download: the app locks, and what they wrote so far is about to be deleted. Each starts over when
     * asked for again.
     */
    static void stopAll() {
        for (Download download : DOWNLOADS.values()) {
            download.stop();
        }
    }

    /** The id Telegram knows a post's picture or video by, or 0 for a message without one. */
    static long idOf(MessageObject message) {
        TLRPC.MessageMedia media = message.messageOwner.media;
        return media == null ? 0 : media.document != null ? media.document.id : media.photo != null ? media.photo.id : 0;
    }

    /** How far a file's download is, for the pages to show. */
    static final class Progress {
        final long here;
        final long size;
        final boolean failed;

        Progress(long here, long size, boolean failed) {
            this.here = here;
            this.size = size;
            this.failed = failed;
        }

        /** How much of the file is here, 0 to 1. */
        float share() {
            return size > 0 ? Math.min(1f, here / (float) size) : 0f;
        }
    }

    /** How far the download of a file is, by the id Telegram knows it by; null when none is on or it is over. */
    static Progress progress(long id) {
        String name = NAMES.get(id);
        if (name == null) {
            return null;
        }
        Download download = DOWNLOADS.get(name);
        if (download != null) {
            return new Progress(Math.min(download.taken, download.size), download.size, false);
        }
        return FAILED.isFailed(name) ? new Progress(0, 0, true) : null;
    }

    /** Lets a file that failed be asked for again at once, as the user wants it. */
    static void retry(long id) {
        String name = NAMES.get(id);
        if (name != null) {
            FAILED.worked(name);
        }
    }

    /** Whether a video can go on from {@code share} (0 to 1) of it without waiting: that much of it is here. */
    static boolean isHere(Context context, long id, float share) {
        String name = NAMES.get(id);
        if (name == null) {
            return false;
        }
        Download download = DOWNLOADS.get(name);
        return download != null ? download.taken >= share * download.size
                : new File(new File(context.getCacheDir(), DIRECTORY), name).isFile();
    }

    /** Tells the log how long a video took to show, or was left without showing, and how much of it was here then. */
    static void played(long id, long startedAt, boolean shown) {
        long took = SystemClock.elapsedRealtime() - startedAt;
        Download download = download(id);
        // One swiped past at once says nothing, nor does one already here that showed at once.
        if ((shown ? download == null && took < QUICK_MS : took < LEFT_MS)
                || VIDEOS_LOGGED.getAndIncrement() >= LOGGED_VIDEOS) {
            return;
        }
        LockLog.event("a post's video " + (shown ? "showed after " : "was left, not shown after ")
                + took + " ms: " + (download == null ? "no download on"
                : (download.running ? "downloading, " : "queued, ") + download.taken / 1024 + " of "
                + download.size / 1024 + " KB here, its index " + download.index));
    }

    /** Notes whether the server gives part of a file when asked for one. */
    private static void noteParts(boolean gives) {
        wholeFilesOnly = !gives;
        if (RANGES_TOLD.compareAndSet(false, true)) {
            LockLog.event("the server of posts' files " + (gives ? "gives" : "does not give") + " parts of them");
        }
    }

    /** Tells the log that a post's file here could not be read. */
    static void unreadable(boolean whole) {
        if (LOGGED.getAndIncrement() < LOGGED_FAILURES) {
            LockLog.event("a post's file here could not be read, " + (whole ? "whole" : "still downloading"));
        }
    }

    /** Runs the pages' listeners soon, however many downloads move on meanwhile. */
    private static void moved() {
        if (!LISTENERS.isEmpty() && TELLING.compareAndSet(false, true)) {
            AndroidUtilities.runOnUIThread(() -> {
                TELLING.set(false);
                for (Runnable listener : LISTENERS) {
                    listener.run();
                }
            }, TELL_MS);
        }
    }

    /** How the downloads stand, in numbers only, for the log. */
    static String state() {
        int running = 0;
        int waiting = 0;
        for (Download download : DOWNLOADS.values()) {
            running += download.running ? 1 : 0;
            waiting += download.waiting();
        }
        return "posts' files downloading " + running + ", queued " + (DOWNLOADS.size() - running) + ", parts waiting " + waiting;
    }

    /** Marks a file as just used, so the cache keeps it over files not used for longer (once an hour at most). */
    private static void used(File file) {
        long now = System.currentTimeMillis();
        if (now - file.lastModified() > TRIM_EVERY_MS) {
            file.setLastModified(now);
        }
    }

    /**
     * Keeps the cache of posts' files small, once an hour at most: files not used for a week go, and while they take
     * more than {@link #MAX_BYTES} the least recently used go too, down to {@link #TRIM_TO_BYTES}. What is left over
     * from a download or upload cut short goes as well; a download under way is never touched. A file gone is
     * fetched again when asked for.
     */
    private static void trim(File directory) {
        long now = System.currentTimeMillis();
        long last = TRIMMED.get();
        if (now - last < TRIM_EVERY_MS || !TRIMMED.compareAndSet(last, now)) {
            return;
        }
        File[] files = directory.listFiles();
        if (files == null) {
            return;
        }
        ArrayList<File> kept = new ArrayList<>();
        long total = 0;
        for (File file : files) {
            String name = file.getName();
            boolean part = name.endsWith(".part");
            if (part && DOWNLOADS.containsKey(name.substring(0, name.length() - ".part".length()))) {
                continue;
            }
            long age = now - file.lastModified();
            if (part || name.endsWith(".enc") && age > TRIM_EVERY_MS || age > MAX_AGE_MS) {
                file.delete();
            } else if (!name.endsWith(".enc")) {
                kept.add(file);
                total += file.length();
            }
        }
        if (total <= MAX_BYTES) {
            return;
        }
        java.util.Collections.sort(kept, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (int i = 0; i < kept.size() && total > TRIM_TO_BYTES; i++) {
            total -= kept.get(i).length();
            kept.get(i).delete();
        }
    }

    /** Why a file was not fetched, in words that name neither the file nor its server. */
    private static final class NotFetched extends IOException {
        /** The server refused it, or it may not be asked for: trying again soon changes nothing. */
        final boolean refused;

        NotFetched(String reason, boolean refused) {
            super(reason);
            this.refused = refused;
        }
    }

    /** Nobody asks for the file any more, which is no failure of it. */
    private static final class NotWanted extends IOException {
    }

    /** The download stops for the video being watched, and goes on from there later. */
    private static final class GivesWay extends IOException {
    }

    /** A part of a file asked for before it is here. */
    private static final class Wait {
        final long offset;
        final long end;
        final Answer answer;

        Wait(long offset, long end, Answer answer) {
            this.offset = offset;
            this.end = end;
            this.answer = answer;
        }
    }

    /** One download of a file, decrypted into its part file as it comes, which becomes the file once it checked out. */
    private static final class Download implements Runnable {
        final Context context;
        final String url;
        final boolean encrypted;
        final boolean video;
        final File part;
        final File file;
        final String name;
        volatile boolean running;
        volatile boolean givingWay;
        private volatile boolean stopped;
        private volatile Call call;
        // How much came of what the server sends, and the file's size: what its post says, then what the server does.
        volatile long taken;
        volatile long size;
        private boolean sizeTold;
        // Where a video's index is, for the log.
        volatile String index = "not known yet";
        volatile long asked = SystemClock.elapsedRealtime();
        // What it is written through, kept while it gives way. Used by the thread it runs on.
        private FileOutputStream written;
        private OutputStream sink;
        private boolean checking;
        // Guarded by this.
        private final List<Wait> waits = new ArrayList<>();
        private boolean done;
        private boolean ok;
        private byte[] end;
        private long endFrom;

        Download(Context context, Posts.Media media, File part, File file, String name) {
            this.context = context;
            this.url = media.url;
            this.encrypted = url.regionMatches(true, 0, AESGCM, 0, AESGCM.length());
            this.video = media.isVideo();
            this.size = media.size;
            this.part = part;
            this.file = file;
            this.name = name;
        }

        ThreadPoolExecutor queue() {
            return video ? VIDEOS : PICTURES;
        }

        /** Puts it first in its queue, if it is still there. */
        void requeue() {
            if (queue().getQueue().remove(this)) {
                queue().execute(this);
            }
        }

        boolean isNearlyHere() {
            return size > 0 && size - taken <= NEARLY_BYTES;
        }

        void giveWay() {
            givingWay = true;
            cancelCall();
        }

        void stop() {
            stopped = true;
            cancelCall();
        }

        private void cancelCall() {
            Call now = call;
            if (now != null) {
                now.cancel();
            }
        }

        /** Answers now when the bytes asked for are here or the download is over, or else once they are. */
        void answer(long offset, long end, Answer answer) {
            File here = null;
            byte[] bytes = null;
            synchronized (this) {
                asked = SystemClock.elapsedRealtime();
                if (done) {
                    here = ok ? file : null;
                } else if (isWritten(end, part.length())) {
                    here = part;
                } else {
                    bytes = ofEnd(offset, end);
                    if (bytes == null) {
                        waits.add(new Wait(offset, end, answer));
                        return;
                    }
                }
            }
            answer.take(here, bytes);
        }

        /**
         * Whether a part ending there can be read from the part file. While the video's end came apart, the part just
         * before it waits for the whole file's check, as the last part does otherwise: Telegram would have a whole
         * file before it checked out.
         */
        private boolean isWritten(long end, long have) {
            return end <= have && (this.end == null || end < endFrom);
        }

        /** A part from the video's end that came apart, or null when it is not in it. */
        private byte[] ofEnd(long offset, long end) {
            if (this.end == null || offset < endFrom || offset >= endFrom + this.end.length) {
                return null;
            }
            return Arrays.copyOfRange(this.end, (int) (offset - endFrom), (int) Math.min(end - endFrom, this.end.length));
        }

        /** Answers those whose bytes came. */
        private void came() {
            List<Runnable> ready = new ArrayList<>();
            synchronized (this) {
                if (waits.isEmpty()) {
                    return;
                }
                long have = part.length();
                for (Iterator<Wait> iterator = waits.iterator(); iterator.hasNext(); ) {
                    Wait wait = iterator.next();
                    boolean here = isWritten(wait.end, have);
                    byte[] bytes = here ? null : ofEnd(wait.offset, wait.end);
                    if (here || bytes != null) {
                        iterator.remove();
                        ready.add(() -> wait.answer.take(here ? part : null, bytes));
                    }
                }
                if (!ready.isEmpty()) {
                    asked = SystemClock.elapsedRealtime();
                }
            }
            for (Runnable answer : ready) {
                answer.run();
            }
        }

        private void finish(boolean fetched) {
            List<Wait> left;
            synchronized (this) {
                ok = fetched;
                done = true;
                end = null;
                left = new ArrayList<>(waits);
                waits.clear();
            }
            for (Wait wait : left) {
                wait.answer.take(fetched ? file : null, null);
            }
        }

        synchronized int waiting() {
            return waits.size();
        }

        /** Whether nobody waited for any of it in this long. */
        private synchronized boolean isLeft(long millis) {
            return waits.isEmpty() && SystemClock.elapsedRealtime() - asked > millis;
        }

        /** Throws when the download is to stop now. */
        private void checkWanted() throws IOException {
            if (stopped || isLeft(IDLE_MS)) {
                throw new NotWanted();
            }
            if (givingWay) {
                throw new GivesWay();
            }
        }

        @Override
        public void run() {
            boolean fetched = false;
            boolean later = false;
            running = true;
            moved();
            try {
                if (stopped || isLeft(QUEUED_MS)) {
                    throw new NotWanted();
                }
                // An earlier download may have ended just as this one was asked for.
                fetched = file.isFile();
                if (!fetched) {
                    fetch();
                    checkEnd();
                    // Kept encrypted once whole (MediaVault); the gateway hands its parts decrypted.
                    fetched = MediaVault.putInPlace(part, file);
                }
                if (!fetched) {
                    throw new NotFetched("not kept", false);
                }
                FAILED.worked(name);
            } catch (Exception e) {
                if (stopped || e instanceof NotWanted) {
                    FileLog.d("cogram: post media no longer asked for");
                } else if (givingWay && !checking && !(e instanceof NotFetched)) {
                    later = true;
                } else {
                    failed(e);
                }
            } finally {
                call = null;
                if (later) {
                    goLater();
                } else {
                    running = false;
                    closeQuietly(written);
                    if (!fetched) {
                        part.delete();
                    }
                    DOWNLOADS.remove(name, this);
                    finish(fetched);
                }
                moved();
            }
        }

        /** Queues it again behind all others, or first when the user came back to it meanwhile. */
        private void goLater() {
            synchronized (VIDEOS) {
                givingWay = false;
                running = false;
                if (this == download(watched)) {
                    queue().execute(this);
                } else {
                    ((LinkedBlockingDeque<Runnable>) queue().getQueue()).offerLast(this);
                }
            }
        }

        private void failed(Exception e) {
            FileLog.e("cogram: post media not fetched", e);
            long wait = FAILED.failed(name, e instanceof NotFetched && ((NotFetched) e).refused, SystemClock.elapsedRealtime());
            if (LOGGED.getAndIncrement() < LOGGED_FAILURES) {
                // Another exception's own words may name the server.
                LockLog.event("a post's " + (video ? "video" : "picture") + " was not fetched: "
                        + (e instanceof NotFetched ? e.getMessage() : e.getClass().getSimpleName())
                        + ", tried again in " + wait / 1000 + " s at the earliest");
            }
        }

        /** Asks the server for the file, from its byte {@code from} on, to its byte {@code to} (-1: to its end). */
        private Call ask(long from, long to) throws IOException {
            int hash = url.indexOf('#');
            String address = encrypted ? "https://" + url.substring(AESGCM.length(), hash) : hash < 0 ? url : url.substring(0, hash);
            if (!MediaHosts.allows(address)) {
                throw new NotFetched("on a server that is not ours", true);
            }
            // As it is, so that its bytes count the same in every request.
            Request.Builder request = new Request.Builder().url(address).header("Accept-Encoding", "identity");
            if (from > 0) {
                request.header("Range", "bytes=" + from + "-" + (to < 0 ? "" : to));
            }
            return HttpConnectionManager.okHttpClient(context).newCall(request.build());
        }

        /** Writes the file, decrypted with the key its link carries, going on from where it gave way. */
        private void fetch() throws IOException {
            if (sink == null) {
                written = new FileOutputStream(part);
                sink = encrypted ? new CipherOutputStream(written, cipher()) : written;
            }
            int tag = encrypted ? TAG_BYTES : 0;
            // It may have given way with all of it here.
            if (!sizeTold || taken < size + tag) {
                Call asking = ask(taken, -1);
                call = asking;
                checkWanted();
                try (Response response = asking.execute()) {
                    ResponseBody body = response.body();
                    int code = response.code();
                    if (!response.isSuccessful() || body == null) {
                        // Too slow a request, or too many, may be taken later; any other 4xx, such as a file gone, may not.
                        throw new NotFetched("HTTP " + code, code >= 400 && code < 500 && code != 408 && code != 429);
                    }
                    boolean goesOn = code == 206;
                    if (goesOn && VideoStart.rangeStart(response.header("Content-Range")) != taken) {
                        throw new NotFetched("another part than asked for", false);
                    }
                    if (body.contentLength() > 0) {
                        size = body.contentLength() + (goesOn ? taken : 0) - tag;
                        sizeTold = true;
                    }
                    if (taken > 0) {
                        noteParts(goesOn);
                    }
                    if (!goesOn) {
                        // A server that sends only whole files sends again what is here.
                        body.source().skip(taken);
                    }
                    write(body.byteStream());
                }
            }
            checking = true;
            // Closing checks the tag, and throws when the content was altered.
            sink.close();
        }

        private void write(InputStream in) throws IOException {
            byte[] buffer = new byte[64 * 1024];
            while (true) {
                checkWanted();
                int read = in.read(buffer);
                if (read == -1) {
                    return;
                }
                if (taken + read > Posts.MAX_FILE_BYTES + TAG_BYTES) {
                    throw new NotFetched("too large", true);
                }
                sink.write(buffer, 0, read);
                taken += read;
                findIndex();
                came();
                moved();
            }
        }

        // Its link carries the nonce, then the key.
        private byte[] iv() {
            byte[] secret = hex(url.substring(url.indexOf('#') + 1));
            return Arrays.copyOfRange(secret, 0, secret.length - KEY_BYTES);
        }

        private byte[] key() {
            byte[] secret = hex(url.substring(url.indexOf('#') + 1));
            return Arrays.copyOfRange(secret, secret.length - KEY_BYTES, secret.length);
        }

        private AEADBlockCipher cipher() {
            AEADBlockCipher cipher = GCMBlockCipher.newInstance(AESEngine.newInstance());
            cipher.init(false, new AEADParameters(new KeyParameter(key()), TAG_BYTES * 8, iv()));
            return cipher;
        }

        // The end of a video whose index comes last, so that it plays before all of it is here too.

        private boolean indexFound;

        /** Finds out from a video's first bytes where its index is, and has its end fetched when the index is there. */
        private void findIndex() throws IOException {
            if (!video || indexFound) {
                return;
            }
            byte[] head = new byte[(int) Math.min(part.length(), HEAD_BYTES)];
            try (DataInputStream in = new DataInputStream(new FileInputStream(part))) {
                in.readFully(head);
            }
            long after = VideoStart.afterFrames(head, size);
            if (after == VideoStart.MORE && head.length < HEAD_BYTES) {
                return;
            }
            indexFound = true;
            index = after == VideoStart.FIRST ? "first" : after > 0 ? "last" : "not found";
            long from = after / END_STEP * END_STEP;
            long length = size - from;
            boolean decrypts = !encrypted || iv().length == VideoStart.IV_BYTES;
            if (after > 0 && from > 0 && length <= MAX_END_BYTES && decrypts && !wholeFilesOnly) {
                PICTURES.execute(() -> fetchEnd(from, (int) length));
            }
        }

        private void fetchEnd(long from, int length) {
            if (stopped) {
                return;
            }
            try (Response response = ask(from, from + length - 1).execute()) {
                ResponseBody body = response.body();
                boolean parts = response.code() == 206 && VideoStart.rangeStart(response.header("Content-Range")) == from;
                if (response.isSuccessful()) {
                    noteParts(parts);
                }
                if (!parts || body == null) {
                    return;
                }
                byte[] bytes = new byte[length];
                new DataInputStream(body.byteStream()).readFully(bytes);
                if (encrypted) {
                    bytes = VideoStart.decryptPart(key(), iv(), from, bytes);
                }
                synchronized (this) {
                    // Of no use once the download itself is there.
                    if (done || stopped || part.length() >= from) {
                        return;
                    }
                    end = bytes;
                    endFrom = from;
                }
                index = "last, its end here";
                came();
            } catch (IOException | GeneralSecurityException e) {
                // It plays once whole, as without this.
                FileLog.e("cogram: a video's end not fetched", e);
            }
        }

        /** The end that came apart was not checked, so it has to be the same as in the file, which was. */
        private void checkEnd() throws IOException {
            byte[] apart;
            synchronized (this) {
                apart = end;
            }
            if (apart == null) {
                return;
            }
            byte[] whole = new byte[apart.length];
            try (RandomAccessFile in = new RandomAccessFile(part, "r")) {
                in.seek(endFrom);
                in.readFully(whole);
            }
            if (!Arrays.equals(apart, whole)) {
                throw new NotFetched("its end came altered", true);
            }
        }
    }

    private static void closeQuietly(OutputStream out) {
        try {
            if (out != null) {
                out.close();
            }
        } catch (IOException e) {
            FileLog.e("cogram: post media part not closed", e);
        }
    }

    /**
     * A small JPEG of a picture, or of a video's first frame, for a post to carry so it shows at once (blurred) while
     * its file comes; null when one cannot be made small enough.
     */
    static byte[] thumb(File file, boolean video) {
        Bitmap bitmap = null;
        try {
            if (video) {
                MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                try {
                    retriever.setDataSource(file.getAbsolutePath());
                    bitmap = retriever.getFrameAtTime(0);
                } finally {
                    retriever.release();
                }
            } else {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(file.getAbsolutePath(), options);
                options.inSampleSize = Math.max(1, Math.max(options.outWidth, options.outHeight) / (THUMB_SIDE * 4));
                options.inJustDecodeBounds = false;
                bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
            }
            if (bitmap == null) {
                return null;
            }
            float scale = THUMB_SIDE / (float) Math.max(bitmap.getWidth(), bitmap.getHeight());
            Bitmap small = Bitmap.createScaledBitmap(bitmap, Math.max(1, Math.round(bitmap.getWidth() * scale)),
                    Math.max(1, Math.round(bitmap.getHeight() * scale)), true);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            small.compress(Bitmap.CompressFormat.JPEG, 60, out);
            if (small != bitmap) {
                small.recycle();
            }
            return out.size() <= Posts.MAX_THUMB_BYTES ? out.toByteArray() : null;
        } catch (Exception | OutOfMemoryError e) {
            FileLog.e("cogram: post preview not made", e);
            return null;
        } finally {
            if (bitmap != null) {
                bitmap.recycle();
            }
        }
    }

    /**
     * Uploads a picture or video of a post of ours through the server's HTTP upload (XEP-0363), encrypted with a new
     * key, and sets its link (with the key) on the media. The file then becomes the cached copy of that link, so our
     * post shows at once. Returns whether it is uploaded.
     */
    static boolean upload(Context context, Account account, File file, Posts.Media media, Batch batch) {
        File directory = new File(context.getCacheDir(), DIRECTORY);
        byte[] secret = new byte[IV_BYTES + KEY_BYTES];
        new SecureRandom().nextBytes(secret);
        File encrypted = new File(directory, sha256(file.getAbsolutePath() + System.nanoTime()) + ".enc");
        try {
            if (account == null || !directory.isDirectory() && !directory.mkdirs()) {
                return false;
            }
            if (media.isVideo()) {
                faststart(file);
            }
            AEADBlockCipher cipher = GCMBlockCipher.newInstance(AESEngine.newInstance());
            cipher.init(true, new AEADParameters(new KeyParameter(Arrays.copyOfRange(secret, IV_BYTES, secret.length)),
                    TAG_BYTES * 8, Arrays.copyOfRange(secret, 0, IV_BYTES)));
            try (InputStream in = new FileInputStream(file);
                 OutputStream out = new CipherOutputStream(new FileOutputStream(encrypted), cipher)) {
                copy(in, out, Posts.MAX_FILE_BYTES);
            }
            HttpUrl uploaded = send(context, account, encrypted, batch);
            media.url = AesGcmURL.toAesGcmUrl(uploaded.newBuilder().fragment(hex(secret)).build());
            if (!Posts.isMediaUrl(media.url)) {
                return false;
            }
            File cached = new File(directory, sha256(media.url));
            if (!MediaVault.putInPlace(file, cached)) {
                file.delete();
            }
            return true;
        } catch (Exception e) {
            FileLog.e("cogram: post media not uploaded", e);
            return false;
        } finally {
            encrypted.delete();
        }
    }

    /**
     * Sends an encrypted file to an upload slot of the server, counting what is sent (see Batch). When the network
     * fails on the way, it is sent again to a new slot, a few times, waiting longer each time; a server's refusal is
     * not tried again.
     */
    private static HttpUrl send(Context context, Account account, File encrypted, Batch batch) throws Exception {
        // A phone's network stalls for a while at times, which the default of 10 seconds takes for a failure.
        OkHttpClient client = HttpConnectionManager.okHttpClient(context).newBuilder()
                .connectTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(ANSWER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build();
        for (int attempt = 1; ; attempt++) {
            AtomicLong written = new AtomicLong();
            HttpUploadManager.Slot slot = null;
            try {
                // From the connection of now, which may have been made again since the last try.
                HttpUploadManager uploads = account.getXmppConnection().getManager(HttpUploadManager.class);
                slot = uploads.request(encrypted, OCTET_STREAM, encrypted.length()).get(UPLOAD_MINUTES, TimeUnit.MINUTES);
                Request request = new Request.Builder().url(slot.put).put(counted(encrypted, batch, written)).headers(slot.headers).build();
                try (Response response = client.newCall(request).execute()) {
                    if (response.code() >= 500) {
                        throw new IOException("HTTP " + response.code());
                    } else if (!response.isSuccessful()) {
                        throw new IllegalStateException("upload refused: HTTP " + response.code());
                    }
                }
                return slot.get;
            } catch (IOException | java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException e) {
                boolean whole = slot != null && written.get() == encrypted.length();
                if (attempt < UPLOAD_TRIES) {
                    FileLog.e("cogram: post media upload interrupted (" + (whole ? "unanswered" : "unsent") + "): " + e);
                    Thread.sleep(RETRY_MS * attempt);
                }
                // Sent whole but not answered: the server may have kept it all the same, which is asked before sending it again.
                if (whole && isStored(client, slot.get, encrypted.length())) {
                    return slot.get;
                }
                batch.undo(written.get());
                if (attempt >= UPLOAD_TRIES) {
                    throw e;
                }
            }
        }
    }

    /** Whether the server keeps a file of this size at this link. */
    private static boolean isStored(OkHttpClient client, HttpUrl url, long size) {
        try (Response response = client.newCall(new Request.Builder().url(url).head().build()).execute()) {
            return response.isSuccessful() && String.valueOf(size).equals(response.header("Content-Length"));
        } catch (IOException e) {
            return false;
        }
    }

    /** A file to send as a request's body, adding what is sent to the batch it is part of. */
    private static RequestBody counted(File file, Batch batch, AtomicLong written) {
        return new RequestBody() {
            @Override
            public MediaType contentType() {
                return MediaType.parse(OCTET_STREAM);
            }

            @Override
            public long contentLength() {
                return file.length();
            }

            @Override
            public void writeTo(okio.BufferedSink sink) throws IOException {
                // Written again when the connection is retried: what was counted before is taken back first.
                batch.undo(written.getAndSet(0));
                byte[] buffer = new byte[64 * 1024];
                try (InputStream in = new FileInputStream(file)) {
                    for (int read = in.read(buffer); read != -1; read = in.read(buffer)) {
                        sink.write(buffer, 0, read);
                        written.addAndGet(read);
                        batch.sent(read);
                    }
                }
            }
        };
    }

    /**
     * One post of ours being uploaded: its files' size and how much of it is sent. The Posts tab shows all of them as
     * one bar (see progress).
     */
    static final class Batch {
        private final long total;
        private final AtomicLong sent = new AtomicLong();
        private volatile long told;

        private Batch(long total) {
            this.total = Math.max(1, total);
        }

        private void sent(long bytes) {
            long now = sent.addAndGet(bytes);
            // The bar moves in steps of a hundredth, so the screen is not redrawn for every piece sent.
            if (now - told >= total / 100) {
                told = now;
                tell();
            }
        }

        /** Takes back what was counted of a file whose sending failed, to be sent again. */
        private void undo(long bytes) {
            if (bytes > 0) {
                told = sent.addAndGet(-bytes);
                tell();
            }
        }
    }

    private static final List<Batch> BATCHES = new CopyOnWriteArrayList<>();
    // What the Posts tab runs, on the UI thread, when the upload moves on; null while the tab is not open.
    static volatile Runnable onProgress;

    static Batch begin(long total) {
        Batch batch = new Batch(total);
        BATCHES.add(batch);
        tell();
        return batch;
    }

    static void end(Batch batch) {
        BATCHES.remove(batch);
        tell();
    }

    /** How much of our posts being uploaded is sent, from 0 to 1; -1 when none is. */
    static float progress() {
        long total = 0;
        long sent = 0;
        for (Batch batch : BATCHES) {
            total += batch.total;
            sent += Math.min(batch.sent.get(), batch.total);
        }
        return total == 0 ? -1f : sent / (float) total;
    }

    private static void tell() {
        Runnable listener = onProgress;
        if (listener != null) {
            AndroidUtilities.runOnUIThread(listener);
        }
    }

    // A video's index (the MP4 "moov" box) tells where its frames are; players read it first. Cameras and Telegram's
    // compression write it last, which a download from the start reaches only at the end, so the video would wait
    // for its whole file. It goes first instead, as qt-faststart does, with the frames' offsets moved by its size.
    private static final int MOOV = 0x6d6f6f76;
    private static final int MDAT = 0x6d646174;
    private static final int STCO = 0x7374636f;
    private static final int CO64 = 0x636f3634;
    private static final int[] CONTAINERS = {0x7472616b /* trak */, 0x6d646961 /* mdia */, 0x6d696e66 /* minf */, 0x7374626c /* stbl */};
    private static final long MAX_MOOV_BYTES = 16L * 1024 * 1024;

    /** Puts a video's index before its frames, in place; a file already so, or not understood, stays as it is. */
    private static void faststart(File file) {
        File moved = new File(file.getPath() + ".fast");
        boolean done = false;
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            long length = in.length();
            long moovAt = -1;
            long moovSize = 0;
            long mdatAt = -1;
            for (long at = 0; at + 8 <= length; ) {
                in.seek(at);
                long size = in.readInt() & 0xffffffffL;
                int type = in.readInt();
                long header = 8;
                if (size == 1) {
                    size = in.readLong();
                    header = 16;
                } else if (size == 0) {
                    size = length - at;
                }
                if (size < header || size > length - at) {
                    return;
                }
                if (type == MOOV) {
                    moovAt = at;
                    moovSize = size;
                } else if (type == MDAT && mdatAt < 0) {
                    mdatAt = at;
                }
                at += size;
            }
            if (moovAt < mdatAt || mdatAt < 0 || moovSize > MAX_MOOV_BYTES) {
                return;
            }
            byte[] moov = new byte[(int) moovSize];
            in.seek(moovAt);
            in.readFully(moov);
            // An index this big has a 64-bit size, which no phone's video needs.
            if (ByteBuffer.wrap(moov).getInt(0) == 1 || !shift(ByteBuffer.wrap(moov), 8, moov.length, moovSize, mdatAt, moovAt)) {
                return;
            }
            try (FileOutputStream out = new FileOutputStream(moved)) {
                FileChannel source = in.getChannel();
                FileChannel target = out.getChannel();
                transfer(source, 0, mdatAt, target);
                target.write(ByteBuffer.wrap(moov));
                transfer(source, mdatAt, moovAt - mdatAt, target);
                transfer(source, moovAt + moovSize, length - moovAt - moovSize, target);
            }
            done = moved.length() == length;
        } catch (IOException e) {
            FileLog.e("cogram: post video index not moved", e);
        } finally {
            if (done && moved.renameTo(file)) {
                FileLog.d("cogram: post video index moved to the front");
            } else {
                moved.delete();
            }
        }
    }

    /**
     * Moves by {@code by} the frames' offsets in the boxes between {@code from} and {@code to} of an index, going
     * into the boxes that hold them. Returns false for one it does not understand, or an offset outside the frames.
     */
    private static boolean shift(ByteBuffer index, int from, int to, long by, long low, long high) {
        for (int at = from; at + 8 <= to; ) {
            long size = index.getInt(at) & 0xffffffffL;
            int type = index.getInt(at + 4);
            if (size < 8 || size > to - at) {
                return false;
            }
            int end = at + (int) size;
            if (isContainer(type)) {
                if (!shift(index, at + 8, end, by, low, high)) {
                    return false;
                }
            } else if (type == STCO || type == CO64) {
                int width = type == STCO ? 4 : 8;
                long count = index.getInt(at + 12) & 0xffffffffL;
                if (at + 16 + count * width > end) {
                    return false;
                }
                for (int i = 0; i < count; i++) {
                    int position = at + 16 + i * width;
                    long offset = width == 4 ? index.getInt(position) & 0xffffffffL : index.getLong(position);
                    if (offset < low || offset >= high) {
                        return false;
                    }
                    offset += by;
                    if (width == 4) {
                        if (offset > 0xffffffffL) {
                            return false;
                        }
                        index.putInt(position, (int) offset);
                    } else {
                        index.putLong(position, offset);
                    }
                }
            }
            at = end;
        }
        return true;
    }

    private static boolean isContainer(int type) {
        for (int container : CONTAINERS) {
            if (container == type) {
                return true;
            }
        }
        return false;
    }

    private static void transfer(FileChannel source, long from, long count, FileChannel target) throws IOException {
        for (long sent = 0; sent < count; ) {
            long moved = source.transferTo(from + sent, count - sent, target);
            if (moved <= 0) {
                throw new IOException("video not copied");
            }
            sent += moved;
        }
    }

    /** Copies a stream, refusing one longer than a post's file may be. */
    private static void copy(InputStream in, OutputStream out, long max) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        for (int read = in.read(buffer); read != -1; read = in.read(buffer)) {
            total += read;
            if (total > max) {
                throw new IOException("post media too large");
            }
            out.write(buffer, 0, read);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) {
            text.append(String.format(Locale.ROOT, "%02x", b));
        }
        return text.toString();
    }

    private static byte[] hex(String text) {
        byte[] bytes = new byte[text.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(text.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }

    /** A file's name from its link, so a link (and its key) is never written to the disk as a name. */
    private static String sha256(String text) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
