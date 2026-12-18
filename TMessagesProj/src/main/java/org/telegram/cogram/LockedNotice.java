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

import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.services.XmppConnectionService;

/**
 * While the content key is shut, messages are stored but not read, so their notification says only that something
 * arrived: no sender, no text. It goes once the passcode opens the key and Telegram's own notifications take over.
 */
final class LockedNotice {

    private static final String CHANNEL = "phogram_locked_messages";
    private static final int ID = 0x50480001;

    /** The unread count last told about, so that only new messages notify. */
    private static int told;

    private LockedNotice() {
    }

    static synchronized void update(Context context, XmppConnectionService engine) {
        int unread = 0;
        for (Conversation conversation : engine.getConversations()) {
            if (conversation.getStatus() == Conversation.STATUS_AVAILABLE) {
                unread += conversation.unreadCount();
            }
        }
        if (told == Integer.MAX_VALUE) {
            // The first count after locking is the baseline.
            told = unread;
            return;
        }
        if (unread <= told) {
            told = unread;
            return;
        }
        told = unread;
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

    /** From now, only messages that come after this notify: the app just locked with the person there. */
    static synchronized void startCounting() {
        told = Integer.MAX_VALUE;
    }

    static synchronized void clear(Context context) {
        told = 0;
        NotificationManagerCompat.from(context).cancel(ID);
    }
}
