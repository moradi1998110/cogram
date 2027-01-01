package org.telegram.cogram;

import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLoader;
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

        /** The post's only video was tapped. */
        void tapVideo(PostCell cell);

        void openComments(MessageObject post);

        void openMenu(View anchor, List<MessageObject> post);

        /** Turns the feed's sound on or off. */
        void toggleMute();

        boolean isMuted();

        /** A picture or video that failed is wanted again. */
        void retryMedia(PostCell cell);
    }

    private static final int MAX_LINES = 6;

    private final Delegate delegate;
    private final BackupImageView avatar;
    private final AvatarDrawable avatarDrawable = new AvatarDrawable();
    private final TextView name;
    private final TextView date;
    private final LinkSpanDrawable.LinksTextView text;
    private final MediaGrid grid;
    private final FrameLayout comments;
    private final TextView commentsCount;
    private List<MessageObject> post;

    PostCell(Context context, Delegate delegate) {
        super(context);
        this.delegate = delegate;
        setOrientation(VERTICAL);
        setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        int start = LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT;
        int end = LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT;

        FrameLayout header = new FrameLayout(context);
        avatar = new BackupImageView(context);
        avatar.setRoundRadius(AndroidUtilities.dp(20));
        header.addView(avatar, frame(40, 40, start | Gravity.CENTER_VERTICAL, 12, 0, 0, 0));
        name = text(context, 15, Theme.key_windowBackgroundWhiteBlackText);
        name.setTypeface(AndroidUtilities.bold());
        header.addView(name, frame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, start | Gravity.TOP, 62, 12, 52, 0));
        date = text(context, 13, Theme.key_windowBackgroundWhiteGrayText);
        header.addView(date, frame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, start | Gravity.TOP, 62, 34, 52, 0));
        ImageView menu = new ImageView(context);
        menu.setImageResource(R.drawable.ic_ab_other);
        menu.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon));
        menu.setScaleType(ImageView.ScaleType.CENTER);
        menu.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), Theme.RIPPLE_MASK_CIRCLE_20DP));
        menu.setOnClickListener(v -> delegate.openMenu(v, post));
        header.addView(menu, frame(40, 40, end | Gravity.CENTER_VERTICAL, 0, 0, 6, 0));
        View.OnClickListener profile = v -> delegate.openProfile(post.get(0).getFromChatId());
        avatar.setOnClickListener(profile);
        name.setOnClickListener(profile);
        addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 64));

        text = new LinkSpanDrawable.LinksTextView(context);
        text.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        text.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        text.setLinkTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteLinkText));
        text.setGravity(start);
        text.setMaxLines(MAX_LINES);
        text.setEllipsize(TextUtils.TruncateAt.END);
        // A long text opens in full when tapped.
        text.setOnClickListener(v -> text.setMaxLines(Integer.MAX_VALUE));
        addView(text, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 0, 12, 10));

        grid = new MediaGrid(context);
        addView(grid, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Under the post, as social apps show it: the comments icon with how many there are, on the reading side.
        comments = new FrameLayout(context);
        ImageView icon = new ImageView(context);
        icon.setImageResource(R.drawable.msg_msgbubble3);
        icon.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon));
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        comments.addView(icon, frame(26, 26, start | Gravity.CENTER_VERTICAL, 12, 0, 0, 0));
        commentsCount = text(context, 14, Theme.key_windowBackgroundWhiteGrayText);
        comments.addView(commentsCount, frame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, start | Gravity.CENTER_VERTICAL, 46, 0, 12, 0));
        comments.setBackground(Theme.getSelectorDrawable(false));
        comments.setOnClickListener(v -> delegate.openComments(post.get(0)));
        comments.setContentDescription(LocaleController.getString(R.string.PhogramComments));
        addView(comments, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
    }

    /** A frame's layout with margins from the reading side, so the same layout reads right in Arabic. */
    private static FrameLayout.LayoutParams frame(int width, int height, int gravity, int start, int top, int end, int bottom) {
        return LocaleController.isRTL ? LayoutHelper.createFrame(width, height, gravity, end, top, start, bottom)
                : LayoutHelper.createFrame(width, height, gravity, start, top, end, bottom);
    }

    private static TextView text(Context context, int size, int color) {
        TextView view = new TextView(context);
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size);
        view.setTextColor(Theme.getColor(color));
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    /** The video the feed plays with sound in this post: its only picture or video, when that is a video. */
    MessageObject video() {
        return grid.media.size() == 1 && grid.media.get(0).isVideo() ? grid.media.get(0) : null;
    }

    /** Where the feed's player draws this post's video; shown once its first frame is drawn (see showVideo). */
    TextureView attachVideo(boolean muted) {
        detachVideo();
        grid.texture = new TextureView(getContext());
        grid.texture.setAlpha(0f);
        // Over the picture, under the marks and the sound button.
        grid.addView(grid.texture, 1);
        setMuted(muted);
        return grid.texture;
    }

    void showVideo() {
        if (grid.texture != null) {
            grid.texture.setAlpha(1f);
        }
    }

    /** What lies over this post's video. */
    PostVideoControls controls() {
        return grid.controls;
    }

    /** Shows how far the downloads of its pictures and videos are now. */
    void updateProgress() {
        for (MediaProgressView progress : grid.progress) {
            progress.update();
        }
        grid.controls.download.update();
    }

    /** Asks for its pictures and videos again. */
    void reload() {
        grid.set(grid.media);
    }

    void detachVideo() {
        if (grid.texture != null) {
            grid.removeView(grid.texture);
            grid.texture = null;
            grid.controls.stop();
        }
    }

    void setMuted(boolean muted) {
        grid.sound.setImageResource(muted ? R.drawable.media_unmute : R.drawable.media_mute);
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
        commentsCount.setText(count > 0 ? String.valueOf(count) : "");
        this.comments.setVisibility(comments ? VISIBLE : GONE);
    }

    /**
     * A post's pictures and videos: one fills the width in its own shape (within limits), two sit side by side, three
     * put the first over the other two, and four or more show four with how many more on the last.
     */
    private final class MediaGrid extends ViewGroup {

        private static final int SHOWN = 4;
        private final BackupImageView[] images = new BackupImageView[SHOWN];
        private final ImageView[] plays = new ImageView[SHOWN];
        private final MediaProgressView[] progress = new MediaProgressView[SHOWN];
        private final TextView more;
        // What lies over a post's only video, its sound button in it, and where the feed's player draws the video.
        private final ImageView sound;
        private final PostVideoControls controls;
        private TextureView texture;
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
            for (int i = 0; i < SHOWN; i++) {
                progress[i] = new MediaProgressView(context, false, () -> delegate.retryMedia(PostCell.this));
                addView(progress[i]);
            }
            more = new TextView(context);
            more.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 24);
            more.setTypeface(AndroidUtilities.bold());
            more.setTextColor(0xffffffff);
            more.setGravity(Gravity.CENTER);
            more.setBackgroundColor(0x66000000);
            addView(more);
            sound = button(context, v -> delegate.toggleMute());
            ImageView open = button(context, v -> delegate.openMedia(media, 0));
            open.setImageResource(R.drawable.msg_maxvideo);
            open.setContentDescription(LocaleController.getString(R.string.AccSwitchToFullscreen));
            LinearLayout buttons = new LinearLayout(context);
            buttons.addView(sound, LayoutHelper.createLinear(32, 32));
            buttons.addView(open, LayoutHelper.createLinear(32, 32, 8, 0, 0, 0));
            controls = new PostVideoControls(context, buttons, () -> delegate.tapVideo(PostCell.this),
                    () -> delegate.retryMedia(PostCell.this));
            addView(controls);
        }

        private ImageView button(Context context, OnClickListener onClick) {
            ImageView button = new ImageView(context);
            button.setScaleType(ImageView.ScaleType.CENTER);
            button.setColorFilter(0xffffffff);
            button.setBackground(Theme.createCircleDrawable(AndroidUtilities.dp(32), 0x66000000));
            button.setOnClickListener(onClick);
            return button;
        }

        void set(List<MessageObject> media) {
            this.media = media;
            setVisibility(media.isEmpty() ? GONE : VISIBLE);
            boolean single = video() != null;
            for (int i = 0; i < SHOWN; i++) {
                boolean shown = i < media.size();
                images[i].setVisibility(shown ? VISIBLE : GONE);
                plays[i].setVisibility(shown && !single && media.get(i).isVideo() ? VISIBLE : GONE);
                images[i].clearImage();
                // Under "+3" there is no room for it; a post's only video has its own (see PostVideoControls).
                progress[i].set(shown && !single && (i < SHOWN - 1 || media.size() <= SHOWN) ? PostMedia.idOf(media.get(i)) : 0, media.size() > 1);
                if (shown) {
                    show(images[i], media.get(i));
                }
            }
            more.setVisibility(media.size() > SHOWN ? VISIBLE : GONE);
            controls.setVisibility(single ? VISIBLE : GONE);
            controls.set(single ? PostMedia.idOf(media.get(0)) : 0);
            setMuted(delegate.isMuted());
            more.setText("+" + (media.size() - SHOWN + 1));
            requestLayout();
        }

        /**
         * Shows a picture, or plays a video muted as it loads, as Telegram plays videos in chats; the post's small
         * preview shows blurred until then.
         */
        private void show(BackupImageView image, MessageObject message) {
            TLRPC.PhotoSize preview = null;
            if (message.photoThumbs != null) {
                for (TLRPC.PhotoSize size : message.photoThumbs) {
                    if (Posts.THUMB_TYPE.equals(size.type)) {
                        preview = size;
                    }
                }
            }
            TLRPC.Document document = message.isVideo() ? message.getDocument() : null;
            if (document != null && media.size() == 1) {
                if (preview != null) {
                    image.setImage(ImageLocation.getForDocument(preview, document), "b", (android.graphics.drawable.Drawable) null, message);
                }
                return;
            }
            if (document != null) {
                image.setImage(ImageLocation.getForDocument(document), ImageLoader.AUTOPLAY_FILTER, null, null,
                        preview == null ? null : ImageLocation.getForDocument(preview, document), "b", null, document.size, 0, message);
                return;
            }
            TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(message.photoThumbs, AndroidUtilities.getPhotoSize());
            if (size != null && size != preview) {
                image.setImage(ImageLocation.getForObject(size, message.photoThumbsObject), null,
                        preview == null ? null : ImageLocation.getForObject(preview, message.photoThumbsObject), "b", size.size, message);
            }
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

        /**
         * The height of a single picture or video: its own shape, from a wide 2:1 to a tall 9:16, and no more than most
         * of the screen, so a video filmed upright shows nearly whole.
         */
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
            int height = (int) (width * Math.max(0.5f, Math.min(16f / 9f, ratio)));
            return Math.min(height, (int) (AndroidUtilities.displaySize.y * 0.85f));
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
                // A small mark in the corner: the video under it plays.
                int mark = AndroidUtilities.dp(32);
                int markLeft = LocaleController.isRTL ? right - mark : left;
                place(plays[i], markLeft, bottom - mark, markLeft + mark, bottom);
                place(progress[i], left, top, right, bottom);
                if (i == SHOWN - 1) {
                    place(more, left, top, right, bottom);
                }
                if (i == 0 && count == 1) {
                    if (texture != null) {
                        place(texture, left, top, right, bottom);
                    }
                    place(controls, left, top, right, bottom);
                }
            }
        }

        private void place(View view, int left, int top, int right, int bottom) {
            view.measure(MeasureSpec.makeMeasureSpec(right - left, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(bottom - top, MeasureSpec.EXACTLY));
            view.layout(left, top, right, bottom);
        }
    }
}
