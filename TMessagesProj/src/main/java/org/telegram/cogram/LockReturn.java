package org.telegram.cogram;

import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;

import java.util.List;

/**
 * Where the user was as the strict lock closed the screens (LaunchActivity#forgetScreensOnLock), to go back there after
 * the passcode: the chat, or the post whose video was on the whole screen. Only its id is kept, in memory alone, never
 * a text, a name or a picture; the chat itself keeps where it was read to, as Telegram does, and the feed keeps its
 * own place. Used on the UI thread.
 */
public final class LockReturn {

    /** How long the database may take to open; later than this, opening a screen by itself would only surprise. */
    private static final long SOON_MS = 10_000;
    private static LockReturn kept;

    private final int account = UserConfig.selectedAccount;
    private final long user = UserConfig.getInstance(account).getClientUserId();
    // The chat, or 0 for a video.
    private final long dialogId;
    private final int clip;

    private LockReturn(long dialogId, int clip) {
        this.dialogId = dialogId;
        this.clip = clip;
    }

    /**
     * The app locks: keeps the topmost place there is a way back to. With none, what was kept stays, since the lock
     * screen may show again, the screens closed already, before the passcode.
     */
    public static void remember(INavigationLayout... layouts) {
        for (INavigationLayout layout : layouts) {
            List<BaseFragment> stack = layout == null ? null : layout.getFragmentStack();
            for (int i = stack == null ? -1 : stack.size() - 1; i >= 0; i--) {
                LockReturn place = of(stack.get(i));
                if (place != null) {
                    kept = place;
                    return;
                }
            }
        }
    }

    /** A chat as it opens from the list, or the feed's videos; not a preview, a thread, or a chat's other pages. */
    private static LockReturn of(BaseFragment screen) {
        if (screen instanceof ChatActivity) {
            ChatActivity chat = (ChatActivity) screen;
            long dialogId = chat.getDialogId();
            return dialogId == 0 || DialogObject.isEncryptedDialog(dialogId) || chat.isInPreviewMode() || chat.isThreadChat()
                    || chat.getChatMode() != ChatActivity.MODE_DEFAULT ? null : new LockReturn(dialogId, 0);
        }
        int clip = screen instanceof ClipsActivity ? ((ClipsActivity) screen).shownId() : 0;
        return clip == 0 ? null : new LockReturn(0, clip);
    }

    /**
     * The passcode let the user in. What the app was opened for, such as a notification, goes first; with nothing of the
     * kind the place kept opens, once Telegram's database, which the passcode opens again, is ready.
     */
    public static void onUnlocked(Intent openedFor) {
        LockReturn place = kept;
        if (place == null) {
            return;
        }
        if (openedFor != null && openedFor.getAction() != null && !Intent.ACTION_MAIN.equals(openedFor.getAction())) {
            kept = null;
            return;
        }
        long since = SystemClock.elapsedRealtime();
        MessagesStorage storage = MessagesStorage.getInstance(place.account);
        // Twice: opening the database puts its second half at the end of the same queue.
        storage.getStorageQueue().postRunnable(() -> storage.getStorageQueue().postRunnable(() ->
                AndroidUtilities.runOnUIThread(() -> place.open(since))));
    }

    private void open(long since) {
        if (kept != this || SharedConfig.appLocked) {
            // Locked again meanwhile: for the next passcode.
            return;
        }
        kept = null;
        LaunchActivity activity = LaunchActivity.instance;
        INavigationLayout layout = activity == null || activity.isFinishing() ? null : activity.getActionBarLayout();
        if (layout == null || layout.getFragmentStack().size() != 1 || SystemClock.elapsedRealtime() - since > SOON_MS
                || UserConfig.selectedAccount != account || UserConfig.getInstance(account).getClientUserId() != user) {
            LockLog.event("not opened again where it was left: the app is elsewhere by now");
            return;
        }
        if (dialogId != 0) {
            Bundle args = new Bundle();
            if (DialogObject.isUserDialog(dialogId)) {
                args.putLong("user_id", dialogId);
            } else {
                args.putLong("chat_id", -dialogId);
            }
            boolean opened = layout.presentFragment(new ChatActivity(args), false, true, true, false);
            LockLog.event("opened again where it was left, a chat: " + opened);
            return;
        }
        BaseFragment page = LaunchActivity.getLastFragmentIncludeMainTabs();
        if (page instanceof PostsActivity) {
            ((PostsActivity) page).reopenClip(clip);
            LockLog.event("opened again where it was left, a post's video");
        }
    }
}
