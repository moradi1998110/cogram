package org.telegram.cogram;

import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.BaseFragment;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Tells the log whether screens that closed stay in memory, and how much the app holds once it is collected: looked at
 * after each lock, as the collection then slows nothing anyone sees. Screens are held weakly and told by their class
 * only, never by what they showed.
 */
public final class ClosedScreens {

    /** One closed just now may still be let go of: it is looked at after the next lock. */
    static final long SETTLED_MS = 60_000;

    private static final ClosedScreens SCREENS = new ClosedScreens();

    private static final class Closed extends WeakReference<Object> {
        final String name;
        final long at;

        Closed(Object screen, String name, long at) {
            super(screen);
            this.name = name;
            this.at = at;
        }
    }

    private final List<Closed> closed = new ArrayList<>();

    ClosedScreens() {
    }

    /** A screen closed for good. */
    public static void closed(BaseFragment screen) {
        SCREENS.add(screen, nameOf(screen), now());
    }

    /** A screen that goes on let go of its view, as the main pages do at each unlock. */
    public static void viewDropped(BaseFragment screen, Object view) {
        SCREENS.add(view, "view of " + nameOf(screen), now());
    }

    /** Collects the memory and tells the log what is left in it, off the main thread. */
    static void tell() {
        Utilities.globalQueue.postRunnable(() -> {
            Runtime runtime = Runtime.getRuntime();
            runtime.gc();
            LockLog.event("memory collected: " + ((runtime.totalMemory() - runtime.freeMemory()) >> 20)
                    + " MB in use; closed screens still in it: " + SCREENS.left(now()));
        });
    }

    synchronized void add(Object screen, String name, long now) {
        // One opened again and closed once more counts once.
        closed.removeIf(one -> one.get() == null || one.get() == screen);
        closed.add(new Closed(screen, name, now));
    }

    /** The screens closed a while ago that are still in memory, as "3 (ChatActivity 2, view of PostsActivity 1)". */
    synchronized String left(long now) {
        Map<String, Integer> names = new TreeMap<>();
        int count = 0;
        for (Iterator<Closed> all = closed.iterator(); all.hasNext(); ) {
            Closed one = all.next();
            Object screen = one.get();
            if (screen == null || screen instanceof BaseFragment && !((BaseFragment) screen).isFinished) {
                // Collected, or opened again.
                all.remove();
            } else if (now - one.at >= SETTLED_MS) {
                names.merge(one.name, 1, Integer::sum);
                count++;
            }
        }
        if (count == 0) {
            return "0";
        }
        StringBuilder text = new StringBuilder().append(count).append(" (");
        for (Map.Entry<String, Integer> name : names.entrySet()) {
            text.append(text.charAt(text.length() - 1) == '(' ? "" : ", ").append(name.getKey()).append(' ').append(name.getValue());
        }
        return text.append(')').toString();
    }

    private static String nameOf(BaseFragment screen) {
        String name = screen.getClass().getName();
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static long now() {
        return android.os.SystemClock.elapsedRealtime();
    }
}
