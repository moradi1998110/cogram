package org.telegram.cogram;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.PagerSnapHelper;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.FileStreamLoadOperation;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.AspectRatioFrameLayout;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.VideoPlayer;
import org.telegram.ui.PhotoViewer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The feed's videos one screen each, swiped up and down, as short-video apps show them: the one on screen plays with
 * Telegram's own player and loops, the next one's start is fetched ahead (Telegram's video preload). Built from
 * Telegram's views; comments, deleting and unfollowing go through the feed (see PostsActivity), which shares where
 * each video stopped.
 */
public class ClipsActivity extends BaseFragment {

    private static final int MENU_SOUND = 1;
    private static final int PAGE = 40;
    // The phone's home gesture begins on this much of the bottom; the video's line is over it, and the texts over that.
    private static final int GESTURE_DP = 20;
    private static final int TEXT_DP = GESTURE_DP + PostVideoControls.BOTTOM_DP + 8;

    private final PostsActivity feed;
    private final ArrayList<MessageObject> clips;
    private final int start;
    private RecyclerListView listView;
    private LinearLayoutManager layoutManager;
    private ActionBarMenuItem soundItem;
    private boolean loading;
    private boolean endReached;

    private VideoPlayer player;
    private ClipView playingView;
    private int current = -1;
    // The video the user paused, which stays so until another plays.
    private int pausedId;
    // When the video was asked to play, until its first frame shows; for the log.
    private long playingSince;
    // Where to play once the page shows: first the video opened, then the one left when another page covered it.
    private int resumeAt;

    ClipsActivity(PostsActivity feed, List<MessageObject> clips, int start) {
        this.feed = feed;
        this.clips = new ArrayList<>(clips);
        this.start = Math.max(0, Math.min(start, clips.size() - 1));
        resumeAt = this.start;
    }

    /** The post whose video is on the screen, or was as another page covered it; 0 when there is none. */
    int shownId() {
        int at = current >= 0 ? current : resumeAt;
        return at >= 0 && at < clips.size() ? clips.get(at).getId() : 0;
    }

    /** The videos of a page of the feed that the viewer shows. */
    static List<MessageObject> clipsOf(int account, TLRPC.messages_Messages page) {
        ArrayList<MessageObject> clips = new ArrayList<>();
        for (TLRPC.Message message : page.messages) {
            MessageObject object = new MessageObject(account, message, true, true);
            if (isClip(Collections.singletonList(object))) {
                clips.add(object);
            }
        }
        return clips;
    }

    /** A post the viewer shows: a single video, not part of an album. */
    static boolean isClip(List<MessageObject> post) {
        return post.size() == 1 && post.get(0).isVideo() && post.get(0).messageOwner.grouped_id == 0;
    }

    @Override
    public View createView(Context context) {
        actionBar.setAddToContainer(false);
        actionBar.setBackgroundColor(Color.TRANSPARENT);
        actionBar.setItemsColor(Color.WHITE, false);
        actionBar.setItemsBackgroundColor(0x33ffffff, false);
        actionBar.setCastShadows(false);
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setTitle(LocaleController.getString(R.string.PhogramClips));
        actionBar.setTitleColor(Color.WHITE);
        soundItem = actionBar.createMenu().addItem(MENU_SOUND, PostsActivity.isMuted() ? R.drawable.media_unmute : R.drawable.media_mute);
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_SOUND) {
                    boolean muted = !PostsActivity.isMuted();
                    MessagesController.getGlobalMainSettings().edit().putBoolean(PostsActivity.PREFERENCE_MUTED, muted).apply();
                    soundItem.setIcon(muted ? R.drawable.media_unmute : R.drawable.media_mute);
                    if (player != null) {
                        PostsActivity.setMuted(player, muted);
                    }
                }
            }
        });

        FrameLayout frame = new FrameLayout(context) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent event) {
                if (playingView != null) {
                    playingView.controls.touched();
                }
                return super.dispatchTouchEvent(event);
            }
        };
        frame.setBackgroundColor(Color.BLACK);
        listView = new RecyclerListView(context);
        layoutManager = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false);
        listView.setLayoutManager(layoutManager);
        listView.setVerticalScrollBarEnabled(false);
        listView.setAdapter(new Adapter());
        new PagerSnapHelper().attachToRecyclerView(listView);
        listView.setOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    play(layoutManager.findFirstCompletelyVisibleItemPosition());
                }
            }
        });
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        frame.addView(actionBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        fragmentView = frame;
        layoutManager.scrollToPosition(start);
        return frame;
    }

    @Override
    public boolean isLightStatusBar() {
        return false;
    }

    @Override
    public void onResume() {
        super.onResume();
        PostMedia.LISTENERS.addIfAbsent(showDownloads);
        showDownloads.run();
        if (listView != null) {
            listView.post(() -> play(resumeAt));
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        PostMedia.LISTENERS.remove(showDownloads);
        if (current >= 0) {
            resumeAt = current;
        }
        stop();
    }

    @Override
    public void onFragmentDestroy() {
        PostMedia.LISTENERS.remove(showDownloads);
        stop();
        super.onFragmentDestroy();
    }

    /** How far the downloads of the videos in view are. */
    private final Runnable showDownloads = () -> {
        for (int i = 0; listView != null && i < listView.getChildCount(); i++) {
            ((ClipView) listView.getChildAt(i)).controls.download.update();
        }
    };

    /** Plays the video at this place, stopping the one before; the next one's start is fetched ahead. */
    private void play(int position) {
        if (position < 0 || position >= clips.size() || position == current && player != null || isPaused()) {
            return;
        }
        stop();
        View view = layoutManager.findViewByPosition(position);
        if (!(view instanceof ClipView)) {
            return;
        }
        current = position;
        playingView = (ClipView) view;
        MessageObject clip = clips.get(position);
        ClipView shown = playingView;
        playingSince = SystemClock.elapsedRealtime();
        PostMedia.watch(this, currentAccount, clip.getDocument());
        player = new VideoPlayer();
        player.setDelegate(new VideoPlayer.VideoPlayerDelegate() {
            @Override
            public void onStateChanged(boolean playWhenReady, int playbackState) {
            }

            @Override
            public void onError(VideoPlayer failed, Exception e) {
                FileLog.e("cogram: clip not played", e);
            }

            @Override
            public void onVideoSizeChanged(int width, int height, int unappliedRotationDegrees, float pixelWidthHeightRatio) {
            }

            @Override
            public void onRenderedFirstFrame() {
                if (playingView == shown) {
                    if (playingSince != 0) {
                        PostMedia.played(clip.getDocument().id, playingSince, true);
                        playingSince = 0;
                    }
                    shown.texture.setAlpha(1f);
                }
            }
        });
        player.setTextureView(shown.attachTexture());
        Uri source = FileStreamLoadOperation.prepareUri(currentAccount, clip.getDocument(), clip);
        player.preparePlayer(source, "other");
        player.setLooping(true);
        PostsActivity.setMuted(player, PostsActivity.isMuted());
        long at = feed.positionOf(clip, source);
        if (at > 0) {
            player.seekTo(at);
        }
        if (clip.getId() != pausedId) {
            pausedId = 0;
            player.play();
        }
        playingView.controls.play(player, clip, PostsActivity.isFile(source));
        if (position + 1 < clips.size()) {
            MessageObject next = clips.get(position + 1);
            getFileLoader().loadFile(next.getDocument(), next, FileLoader.PRIORITY_LOW, 10);
        }
        if (position >= clips.size() - 3) {
            loadMore();
        }
    }

    /** The video on the screen was tapped: it pauses, or plays on. */
    private void tap(ClipView view) {
        if (player == null || playingView != view) {
            play(clips.indexOf(view.clip));
        } else if (player.isPlaying()) {
            pausedId = view.clip.getId();
            player.pause();
        } else {
            pausedId = 0;
            player.play();
        }
    }

    /** Stops the video playing, keeping where it stopped for the feed and for coming back. */
    private void stop() {
        if (player != null) {
            if (current >= 0 && current < clips.size()) {
                MessageObject clip = clips.get(current);
                if (playingSince == 0) {
                    feed.positions.put(clip.getId(), player.getCurrentPosition());
                } else {
                    PostMedia.played(clip.getDocument().id, playingSince, false);
                }
                PostMedia.leave(this, currentAccount, clip.getDocument());
            }
            player.releasePlayer(true);
            player = null;
        }
        if (playingView != null) {
            playingView.detachTexture();
            playingView.controls.stop();
            playingView = null;
        }
        current = -1;
    }

    /** Fetches the feed's next page below the last video, keeping its single videos. */
    private void loadMore() {
        if (loading || endReached || clips.isEmpty()) {
            return;
        }
        loading = true;
        TLRPC.TL_messages_getHistory request = new TLRPC.TL_messages_getHistory();
        request.peer = getMessagesController().getInputPeer(-Posts.FEED_ID);
        request.offset_id = clips.get(clips.size() - 1).getId();
        request.limit = PAGE;
        getConnectionsManager().sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            loading = false;
            if (!(response instanceof TLRPC.messages_Messages)) {
                return;
            }
            TLRPC.messages_Messages page = (TLRPC.messages_Messages) response;
            getMessagesController().putUsers(page.users, false);
            endReached = page.messages.isEmpty();
            int before = clips.size();
            clips.addAll(clipsOf(currentAccount, page));
            listView.getAdapter().notifyItemRangeInserted(before, clips.size() - before);
            if (clips.size() == before && !endReached) {
                // A page of no videos: the one below may have some.
                loadMore();
            }
        }));
    }

    private void remove(MessageObject clip) {
        int at = clips.indexOf(clip);
        if (at < 0) {
            return;
        }
        if (at == current) {
            stop();
        }
        clips.remove(at);
        listView.getAdapter().notifyItemRemoved(at);
        if (clips.isEmpty()) {
            finishFragment();
        } else {
            listView.post(() -> play(layoutManager.findFirstCompletelyVisibleItemPosition()));
        }
    }

    private void openMenu(View anchor, MessageObject clip) {
        long author = clip.getFromChatId();
        ItemOptions options = ItemOptions.makeOptions(this, anchor);
        // Telegram's full viewer, to seek about the video.
        options.add(R.drawable.msg_openin, LocaleController.getString(R.string.PhogramOpenVideo), () -> {
            PhotoViewer.getInstance().setParentActivity(this);
            PhotoViewer.getInstance().openPhoto(new ArrayList<>(Collections.singletonList(clip)), 0, -Posts.FEED_ID, 0, 0,
                    new PhotoViewer.EmptyPhotoViewerProvider());
        });
        if (author == getUserConfig().getClientUserId()) {
            options.add(R.drawable.msg_delete, LocaleController.getString(R.string.Delete), true,
                    () -> feed.deletePost(Collections.singletonList(clip), () -> remove(clip)));
        } else {
            options.add(R.drawable.msg_leave, LocaleController.getString(R.string.PhogramUnfollow), true, () -> {
                feed.unfollow(author);
                for (int i = clips.size() - 1; i >= 0; i--) {
                    if (clips.get(i).getFromChatId() == author) {
                        remove(clips.get(i));
                    }
                }
            });
        }
        options.show();
    }

    /** One video on a whole screen: its preview until it plays, who posted it, its text, comments and menu. */
    private final class ClipView extends FrameLayout {

        final AspectRatioFrameLayout video;
        final BackupImageView preview;
        final BackupImageView avatar;
        final AvatarDrawable avatarDrawable = new AvatarDrawable();
        final TextView name;
        final TextView text;
        final TextView comments;
        final PostVideoControls controls;
        TextureView texture;
        MessageObject clip;

        ClipView(Context context) {
            super(context);
            setBackgroundColor(Color.BLACK);
            video = new AspectRatioFrameLayout(context);
            addView(video, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.CENTER));
            preview = new BackupImageView(context);
            video.addView(preview, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            controls = new PostVideoControls(context, null, () -> tap(this), () -> {
                int position = clips.indexOf(clip);
                if (position == current) {
                    stop();
                }
                play(position);
            });

            // Under the text, so it reads over a bright video.
            View shade = new View(context);
            shade.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[]{0x99000000, 0}));
            addView(shade, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 200, Gravity.BOTTOM));
            // Under the page's own bar, and over where the phone's home gesture begins.
            controls.setPadding(0, AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight(), 0, AndroidUtilities.dp(GESTURE_DP));
            addView(controls, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            LinearLayout side = new LinearLayout(context);
            side.setOrientation(LinearLayout.VERTICAL);
            side.setGravity(Gravity.CENTER_HORIZONTAL);
            avatar = new BackupImageView(context);
            avatar.setRoundRadius(AndroidUtilities.dp(24));
            side.addView(avatar, LayoutHelper.createLinear(48, 48, 0, 0, 0, 20));
            ImageView commentsIcon = new ImageView(context);
            commentsIcon.setImageResource(R.drawable.msg_msgbubble3);
            commentsIcon.setColorFilter(Color.WHITE);
            commentsIcon.setScaleType(ImageView.ScaleType.CENTER);
            side.addView(commentsIcon, LayoutHelper.createLinear(48, 40));
            comments = label(context, 13, false);
            comments.setGravity(Gravity.CENTER);
            side.addView(comments, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 16));
            ImageView more = new ImageView(context);
            more.setImageResource(R.drawable.ic_ab_other);
            more.setColorFilter(Color.WHITE);
            more.setScaleType(ImageView.ScaleType.CENTER);
            side.addView(more, LayoutHelper.createLinear(48, 48));
            addView(side, LayoutHelper.createFrame(56, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM | Gravity.RIGHT, 0, 0, 4, TEXT_DP));

            LinearLayout bottom = new LinearLayout(context);
            bottom.setOrientation(LinearLayout.VERTICAL);
            name = label(context, 15, true);
            bottom.addView(name, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            text = label(context, 14, false);
            text.setMaxLines(2);
            text.setEllipsize(TextUtils.TruncateAt.END);
            bottom.addView(text, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));
            addView(bottom, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM, 14, 0, 72, TEXT_DP));

            avatar.setOnClickListener(v -> {
                android.os.Bundle args = new android.os.Bundle();
                args.putLong("user_id", clip.getFromChatId());
                presentFragment(new org.telegram.ui.ProfileActivity(args));
            });
            View.OnClickListener openComments = v -> feed.openComments(clip, ClipsActivity.this);
            commentsIcon.setOnClickListener(openComments);
            comments.setOnClickListener(openComments);
            more.setOnClickListener(v -> openMenu(v, clip));
            text.setOnClickListener(v -> text.setMaxLines(text.getMaxLines() == 2 ? Integer.MAX_VALUE : 2));
        }

        private TextView label(Context context, int size, boolean bold) {
            TextView label = new TextView(context);
            label.setTextColor(Color.WHITE);
            label.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size);
            label.setShadowLayer(AndroidUtilities.dp(2), 0, 0, 0x80000000);
            if (bold) {
                label.setTypeface(AndroidUtilities.bold());
            }
            return label;
        }

        void set(MessageObject clip) {
            this.clip = clip;
            TLRPC.Document document = clip.getDocument();
            int width = 0;
            int height = 0;
            for (TLRPC.DocumentAttribute attribute : document.attributes) {
                if (attribute instanceof TLRPC.TL_documentAttributeVideo) {
                    width = attribute.w;
                    height = attribute.h;
                }
            }
            video.setAspectRatio(width > 0 && height > 0 ? width / (float) height : 9f / 16f, 0);
            TLRPC.PhotoSize thumb = null;
            if (clip.photoThumbs != null) {
                for (TLRPC.PhotoSize size : clip.photoThumbs) {
                    if (Posts.THUMB_TYPE.equals(size.type)) {
                        thumb = size;
                    }
                }
            }
            preview.clearImage();
            if (thumb != null) {
                preview.setImage(ImageLocation.getForDocument(thumb, document), "b", (android.graphics.drawable.Drawable) null, clip);
            }
            TLRPC.User user = getMessagesController().getUser(clip.getFromChatId());
            avatarDrawable.setInfo(currentAccount, user);
            avatar.setForUserOrChat(user, avatarDrawable);
            name.setText(user == null ? "" : UserObject.getUserName(user));
            text.setText(clip.caption);
            text.setMaxLines(2);
            text.setVisibility(TextUtils.isEmpty(clip.caption) ? GONE : VISIBLE);
            TLRPC.MessageReplies replies = clip.messageOwner.replies;
            comments.setText(replies != null && replies.replies > 0 ? String.valueOf(replies.replies) : "");
            controls.set(document.id);
        }

        TextureView attachTexture() {
            detachTexture();
            texture = new TextureView(getContext());
            texture.setAlpha(0f);
            video.addView(texture, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            return texture;
        }

        void detachTexture() {
            if (texture != null) {
                video.removeView(texture);
                texture = null;
            }
        }
    }

    private final class Adapter extends RecyclerListView.SelectionAdapter {

        @Override
        public int getItemCount() {
            return clips.size();
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return false;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            ClipView view = new ClipView(parent.getContext());
            view.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.MATCH_PARENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            ((ClipView) holder.itemView).set(clips.get(position));
        }

        @Override
        public void onViewRecycled(RecyclerView.ViewHolder holder) {
            if (holder.itemView == playingView) {
                stop();
            }
        }
    }
}
