package org.telegram.cogram;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.LaunchActivity;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;

import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.services.XmppConnectionService;

/**
 * While the content key is shut, messages are stored but not read, so their notification says only that something
 * arrived: no sender, no text. It goes once the passcode opens the key and Telegram's own notifications take over.
 */
final class LockedNotice {

    private static final String CHANNEL = "phogram_locked_messages";
    private static final int ID = 0x50480001;

    /** Each chat's unread count last seen, so that only new messages notify; null while the next count is only a start. */
    private static Map<String, Integer> told = new HashMap<>();

    private LockedNotice() {
    }

    /** Notifies of messages new since the last count, but not of those in chats the person muted, given by address. */
    static synchronized void update(Context context, XmppConnectionService engine, Predicate<String> muted) {
        Map<String, Integer> before = told;
        told = unread(engine);
        if (before == null || !hasNews(before, told, muted)) {
            return;
        }
        try {
            NotificationManagerCompat manager = NotificationManagerCompat.from(context);
            if (!manager.areNotificationsEnabled()) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel channel = new NotificationChannel(CHANNEL,
                        LocaleController.getString(R.string.PhogramLockedChannel), NotificationManager.IMPORTANCE_HIGH);
                channel.setShowBadge(true);
                context.getSystemService(NotificationManager.class).createNotificationChannel(channel);
            }
            Intent open = new Intent(context, LaunchActivity.class)
                    .setAction(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent tap = PendingIntent.getActivity(context, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            manager.notify(ID, new NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.notification)
                    .setContentTitle(LocaleController.getString(R.string.AppName))
                    .setContentText(LocaleController.getString(R.string.PhogramLockedText))
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .setContentIntent(tap)
                    .build());
        } catch (RuntimeException e) {
            // No permission to notify, or a channel the person turned off.
            FileLog.e(e);
        }
    }

    private static Map<String, Integer> unread(XmppConnectionService engine) {
        Map<String, Integer> unread = new HashMap<>();
        for (Conversation conversation : engine.getConversations()) {
            if (conversation.getStatus() == Conversation.STATUS_AVAILABLE) {
                unread.put(conversation.getAddress().asBareJid().toString(), conversation.unreadCount());
            }
        }
        return unread;
    }

    static boolean hasNews(Map<String, Integer> before, Map<String, Integer> now, Predicate<String> muted) {
        for (Map.Entry<String, Integer> chat : now.entrySet()) {
            Integer known = before.get(chat.getKey());
            if (chat.getValue() > (known == null ? 0 : known) && !muted.test(chat.getKey())) {
                return true;
            }
        }
        return false;
    }

    /** From now, only messages that come after this notify: the app just locked with the person there. */
    static synchronized void startCounting() {
        told = null;
    }

    /** The same, with the engine at hand to count at once, so that the very next message notifies. */
    static synchronized void startCounting(XmppConnectionService engine) {
        told = unread(engine);
    }

    static synchronized void clear(Context context) {
        told = new HashMap<>();
        NotificationManagerCompat.from(context).cancel(ID);
    }
}
