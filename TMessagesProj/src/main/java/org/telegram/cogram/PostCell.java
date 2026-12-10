package org.telegram.cogram;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.LinkSpanDrawable;

import java.util.ArrayList;
import java.util.List;

/**
 * One post of the feed as a card, as social apps show one: who posted it and when, its text, its pictures and videos,
 * and its comments. Built from Telegram's own views; a post is the messages of one album (see Posts).
 */
final class PostCell extends LinearLayout {

    interface Delegate {
        void openProfile(long userId);

        void openMedia(List<MessageObject> media, int index);

        void openComments(MessageObject post);

        void openMenu(View anchor, List<MessageObject> post);
    }

    private static final int MAX_LINES = 6;

    private final Delegate delegate;
    private final BackupImageView avatar;
    private final AvatarDrawable avatarDrawable = new AvatarDrawable();
    private final TextView name;
    private final TextView date;
    private final LinkSpanDrawable.LinksTextView text;
    private final MediaGrid grid;
    private final TextView commentsCount;
    private final TextView commentButton;
    private final View divider;
    private List<MessageObject> post;

    PostCell(Context context, Delegate delegate) {
        super(context);
        this.delegate = delegate;
        setOrientation(VERTICAL);
        setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        int start = LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT;

        FrameLayout header = new FrameLayout(context);
        avatar = new BackupImageView(context);
        avatar.setRoundRadius(AndroidUtilities.dp(20));
        header.addView(avatar, LayoutHelper.createFrame(40, 40, start | Gravity.CENTER_VERTICAL, 12, 0, 12, 0));
        name = text(context, 15, Theme.key_windowBackgroundWhiteBlackText);
        name.setTypeface(AndroidUtilities.bold());
        header.addView(name, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, start | Gravity.TOP, 62, 10, 48, 0));
        date = text(context, 13, Theme.key_windowBackgroundWhiteGrayText);
        header.addView(date, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, start | Gravity.TOP, 62, 32, 48, 0));
        ImageView menu = new ImageView(context);
        menu.setImageResource(R.drawable.ic_ab_other);
        menu.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon));
        menu.setScaleType(ImageView.ScaleType.CENTER);
        menu.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), Theme.RIPPLE_MASK_CIRCLE_20DP));
        menu.setOnClickListener(v -> delegate.openMenu(v, post));
        header.addView(menu, LayoutHelper.createFrame(40, 40, (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 6, 0, 6, 0));
        View.OnClickListener profile = v -> delegate.openProfile(post.get(0).getFromChatId());
        avatar.setOnClickListener(profile);
        name.setOnClickListener(profile);
        addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 60));

        text = new LinkSpanDrawable.LinksTextView(context);
        text.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        text.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        text.setLinkTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteLinkText));
        text.setGravity(start);
        text.setMaxLines(MAX_LINES);
        text.setEllipsize(TextUtils.TruncateAt.END);
        // A long text opens in full when tapped.
        text.setOnClickListener(v -> text.setMaxLines(Integer.MAX_VALUE));
        addView(text, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 14, 0, 14, 10));

        grid = new MediaGrid(context);
        addView(grid, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        commentsCount = text(context, 13, Theme.key_windowBackgroundWhiteGrayText);
        commentsCount.setGravity(LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT);
        commentsCount.setOnClickListener(v -> delegate.openComments(post.get(0)));
        addView(commentsCount, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 14, 8, 14, 8));

        divider = new View(context);
        divider.setBackgroundColor(Theme.getColor(Theme.key_divider));
        addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 14, 0, 14, 0));

        commentButton = text(context, 14, Theme.key_windowBackgroundWhiteGrayText);
        commentButton.setTypeface(AndroidUtilities.bold());
        commentButton.setGravity(Gravity.CENTER);
        commentButton.setText(LocaleController.getString(R.string.PhogramComment));
        Drawable icon = ContextCompat.getDrawable(context, R.drawable.msg_msgbubble3);
        if (icon != null) {
            icon = icon.mutate();
            icon.setColorFilter(new android.graphics.PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon), android.graphics.PorterDuff.Mode.SRC_IN));
            commentButton.setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null);
            commentButton.setCompoundDrawablePadding(AndroidUtilities.dp(6));
        }
        commentButton.setBackground(Theme.getSelectorDrawable(false));
        commentButton.setOnClickListener(v -> delegate.openComments(post.get(0)));
        addView(commentButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 44));
    }

    private static TextView text(Context context, int size, int color) {
        TextView view = new TextView(context);
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size);
        view.setTextColor(Theme.getColor(color));
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    /** Shows a post: its messages, the caption on the first. */
    void set(List<MessageObject> post) {
        this.post = post;
        MessageObject first = post.get(0);
        TLRPC.User user = MessagesController.getInstance(first.currentAccount).getUser(first.getFromChatId());
        avatarDrawable.setInfo(first.currentAccount, user);
        avatar.setForUserOrChat(user, avatarDrawable);
        name.setText(user == null ? "" : UserObject.getUserName(user));
        date.setText(LocaleController.formatDateAudio(first.messageOwner.date, true));

        CharSequence caption = first.isMediaEmpty() ? first.messageText : first.caption;
        text.setMaxLines(MAX_LINES);
        text.setText(caption);
        text.setVisibility(TextUtils.isEmpty(caption) ? GONE : VISIBLE);

        ArrayList<MessageObject> media = new ArrayList<>();
        for (MessageObject message : post) {
            if (!message.isMediaEmpty()) {
                media.add(message);
            }
        }
        grid.set(media);

        TLRPC.MessageReplies replies = first.messageOwner.replies;
        boolean comments = replies != null;
        int count = comments ? replies.replies : 0;
        commentsCount.setText(count > 0 ? LocaleController.formatString(R.string.PhogramCommentsCount, count) : "");
        commentsCount.setVisibility(count > 0 ? VISIBLE : GONE);
        divider.setVisibility(comments ? VISIBLE : GONE);
        commentButton.setVisibility(comments ? VISIBLE : GONE);
    }

    /**
     * A post's pictures and videos: one fills the width in its own shape (within limits), two sit side by side, three
     * put the first over the other two, and four or more show four with how many more on the last.
     */
    private final class MediaGrid extends ViewGroup {

        private static final int SHOWN = 4;
        private final BackupImageView[] images = new BackupImageView[SHOWN];
        private final ImageView[] plays = new ImageView[SHOWN];
        private final TextView more;
        private final int gap = AndroidUtilities.dp(2);
        private List<MessageObject> media = new ArrayList<>();

        MediaGrid(Context context) {
            super(context);
            for (int i = 0; i < SHOWN; i++) {
                int index = i;
                images[i] = new BackupImageView(context);
                images[i].setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
                images[i].setOnClickListener(v -> delegate.openMedia(media, index));
                addView(images[i]);
                plays[i] = new ImageView(context);
                plays[i].setImageResource(R.drawable.play_mini_video);
                plays[i].setScaleType(ImageView.ScaleType.CENTER);
                addView(plays[i]);
            }
            more = new TextView(context);
            more.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 24);
            more.setTypeface(AndroidUtilities.bold());
            more.setTextColor(0xffffffff);
            more.setGravity(Gravity.CENTER);
            more.setBackgroundColor(0x66000000);
            addView(more);
        }

        void set(List<MessageObject> media) {
            this.media = media;
            setVisibility(media.isEmpty() ? GONE : VISIBLE);
            for (int i = 0; i < SHOWN; i++) {
                boolean shown = i < media.size();
                images[i].setVisibility(shown ? VISIBLE : GONE);
                plays[i].setVisibility(shown && media.get(i).isVideo() ? VISIBLE : GONE);
                images[i].clearImage();
                if (shown && !media.get(i).isVideo()) {
                    MessageObject message = media.get(i);
                    TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(message.photoThumbs, AndroidUtilities.getPhotoSize());
                    if (size != null) {
                        images[i].setImage(ImageLocation.getForObject(size, message.photoThumbsObject), null, (Drawable) null, message);
                    }
                }
            }
            more.setVisibility(media.size() > SHOWN ? VISIBLE : GONE);
            more.setText("+" + (media.size() - SHOWN + 1));
            requestLayout();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int height = media.size() == 1 ? singleHeight(width, media.get(0)) : media.size() == 2 ? (width - gap) / 2 : width;
            for (int i = 0; i < getChildCount(); i++) {
                getChildAt(i).measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST));
            }
            setMeasuredDimension(width, media.isEmpty() ? 0 : height);
        }

        /** The height of a single picture or video: its own shape, from a wide 2:1 to a tall 4:5. */
        private int singleHeight(int width, MessageObject message) {
            int w = 0;
            int h = 0;
            TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(message.photoThumbs, AndroidUtilities.getPhotoSize());
            if (size != null) {
                w = size.w;
                h = size.h;
            } else if (message.getDocument() != null) {
                for (TLRPC.DocumentAttribute attribute : message.getDocument().attributes) {
                    if (attribute instanceof TLRPC.TL_documentAttributeVideo) {
                        w = attribute.w;
                        h = attribute.h;
                    }
                }
            }
            float ratio = w > 0 && h > 0 ? (float) h / w : 1f;
            return (int) (width * Math.max(0.5f, Math.min(1.25f, ratio)));
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int width = r - l;
            int height = b - t;
            int half = (width - gap) / 2;
            int count = Math.min(media.size(), SHOWN);
            for (int i = 0; i < count; i++) {
                int left;
                int top;
                int right;
                int bottom;
                if (count == 1) {
                    left = 0;
                    top = 0;
                    right = width;
                    bottom = height;
                } else if (count == 2) {
                    left = i == 0 ? 0 : half + gap;
                    top = 0;
                    right = left + half;
                    bottom = height;
                } else if (count == 3 && i == 0) {
                    left = 0;
                    top = 0;
                    right = width;
                    bottom = half;
                } else {
                    int cell = count == 3 ? i + 1 : i;
                    left = cell % 2 == 0 ? 0 : half + gap;
                    top = cell < 2 ? 0 : half + gap;
                    right = left + half;
                    bottom = top + half;
                }
                // Drawn from the reading side: the first on the right in Arabic.
                if (LocaleController.isRTL) {
                    int mirrored = width - right;
                    right = width - left;
                    left = mirrored;
                }
                place(images[i], left, top, right, bottom);
                place(plays[i], left, top, right, bottom);
                if (i == SHOWN - 1) {
                    place(more, left, top, right, bottom);
                }
            }
        }

        private void place(View view, int left, int top, int right, int bottom) {
            view.measure(MeasureSpec.makeMeasureSpec(right - left, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(bottom - top, MeasureSpec.EXACTLY));
            view.layout(left, top, right, bottom);
        }
    }
}
