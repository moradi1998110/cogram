package org.telegram.cogram;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.view.ViewCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.FileStreamLoadOperation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.voip.VoIPService;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.ChatAttachAlert;
import org.telegram.ui.Components.ChatAttachAlertDocumentLayout;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.LineProgressView;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.VideoPlayer;
import org.telegram.ui.Components.blur3.ViewGroupPartRenderer;
import org.telegram.ui.Components.blur3.capture.IBlur3Capture;
import org.telegram.ui.Components.blur3.source.BlurredBackgroundSourceRenderNode;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.MainTabsActivity;
import org.telegram.ui.PhotoViewer;
import org.telegram.ui.ProfileActivity;
import org.telegram.ui.Stories.DialogStoriesCell;
import org.telegram.ui.Stories.recorder.StoryRecorder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

/**
 * Phogram's Posts tab, laid out as social apps lay out a feed: the stories of our contacts, a "what's on your mind"
 * row that opens our own posts, and the posts of the people we follow as cards (see PostCell). The posts come from the
 * feed channel the gateway answers (see Posts), asked page by page as Telegram asks a channel's history.
 */
public class PostsActivity extends BaseFragment implements MainTabsActivity.TabFragmentDelegate, NotificationCenter.NotificationCenterDelegate {

    private static final int MENU_SETTINGS = 3;
    private static final int MENU_CLIPS = 4;
    private static final int PAGE = 40;
    private static final int TYPE_STORIES = 0;
    private static final int TYPE_COMPOSER = 1;
    private static final int TYPE_POST = 2;
    private static final int TYPE_FOOTER = 3;
    private static final int MENU_SEARCH = 2;

    private boolean hasMainTabs;
    // What the tab bar's glass shows of the feed; null where Android cannot blur.
    private final TabGlass tabGlass = TabGlass.create();
    private IBlur3Capture tabGlassCapture;
    private int navigationBarHeight;
    private DialogStoriesCell storiesCell;
    private RecyclerListView listView;
    private LinearLayoutManager layoutManager;
    private Adapter adapter;
    // Each post is the messages of one album, oldest first, so the caption leads.
    private final ArrayList<List<MessageObject>> posts = new ArrayList<>();
    // Newer posts that wait under the bubble while the feed is read further down.
    private final ArrayList<List<MessageObject>> waiting = new ArrayList<>();
    private TextView bubble;
    private static final int PULL_DP = 96;
    private static final long REFRESH_MS = 10 * 60 * 1000;
    private static final long SEARCH_DELAY_MS = 300;
    // When the feed was last fetched from the server, for every Posts tab while the app runs.
    private static long refreshed;
    private RadialProgressView refreshView;
    private boolean refreshing;
    private ChatAttachAlert attachAlert;
    private LineProgressView uploadBar;
    // The text searched for in the posts kept here, or null while the feed shows.
    private String query;
    private boolean loading;
    private boolean loaded;
    private boolean endReached;
    // Answers to an older load are dropped once a newer one was asked.
    private int generation;

    public PostsActivity(Bundle args) {
        super(args);
    }

    @Override
    public boolean onFragmentCreate() {
        if (arguments != null) {
            hasMainTabs = arguments.getBoolean("hasMainTabs", false);
        }
        getNotificationCenter().addObserver(this, NotificationCenter.storiesUpdated);
        getNotificationCenter().addObserver(this, NotificationCenter.didReceiveNewMessages);
        getNotificationCenter().addObserver(this, NotificationCenter.messagesDeleted);
        getNotificationCenter().addObserver(this, NotificationCenter.messageReceivedByServer);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        stopPlayer();
        PostMedia.onProgress = null;
        PostMedia.LISTENERS.remove(showDownloads);
        getNotificationCenter().removeObserver(this, NotificationCenter.storiesUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.didReceiveNewMessages);
        getNotificationCenter().removeObserver(this, NotificationCenter.messagesDeleted);
        getNotificationCenter().removeObserver(this, NotificationCenter.messageReceivedByServer);
        if (attachAlert != null) {
            attachAlert.onDestroy();
        }
        super.onFragmentDestroy();
    }

    @Override
    public View createView(Context context) {
        actionBar.setTitle(LocaleController.getString(R.string.PhogramPostsTab));
        actionBar.setAllowOverlayTitle(true);
        if (!hasMainTabs) {
            actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        }
        org.telegram.ui.ActionBar.ActionBarMenu menu = actionBar.createMenu();
        // The search finds posts kept here by a word of their text.
        org.telegram.ui.ActionBar.ActionBarMenuItem searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search).setIsSearchField(true)
                .setActionBarMenuItemSearchListener(new org.telegram.ui.ActionBar.ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                    @Override
                    public void onSearchExpand() {
                        // A tab has no back arrow; the search shows one that closes it, as the back key does.
                        if (hasMainTabs) {
                            actionBar.setBackButtonImage(R.drawable.ic_ab_back);
                        }
                        search("");
                    }

                    @Override
                    public void onSearchCollapse() {
                        if (hasMainTabs) {
                            actionBar.setBackButtonImage(0);
                        }
                        search(null);
                    }

                    @Override
                    public void onTextChanged(android.widget.EditText editText) {
                        search(editText.getText().toString());
                    }
                });
        searchItem.setSearchFieldHint(LocaleController.getString(R.string.PhogramSearchPosts));
        menu.addItem(MENU_CLIPS, R.drawable.msg_video).setContentDescription(LocaleController.getString(R.string.PhogramClips));
        menu.addItem(0, R.drawable.ic_ab_other).addSubItem(MENU_SETTINGS, R.drawable.msg_settings, LocaleController.getString(R.string.PhogramPostsSettings));
        actionBar.setActionBarMenuOnItemClick(new org.telegram.ui.ActionBar.ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_CLIPS) {
                    openClips(null);
                } else if (id == MENU_SETTINGS) {
                    presentFragment(new PostsSettingsActivity());
                }
            }
        });

        // A tap on the title scrolls up, as the tab's own button makes a new post.
        actionBar.setTitleActionRunnable(this::onParentScrollToTop);

        LinearLayout content = new LinearLayout(context) {
            @Override
            protected void dispatchDraw(android.graphics.Canvas canvas) {
                updateTabGlass();
                super.dispatchDraw(canvas);
            }
        };
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        actionBar.setAddToContainer(false);
        content.addView(actionBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        // How much of a post of ours being uploaded is sent, under the title while it goes on.
        uploadBar = new LineProgressView(context);
        uploadBar.setProgressColor(Theme.getColor(Theme.key_featuredStickers_addButton));
        content.addView(uploadBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 3));
        PostMedia.onProgress = this::showUpload;
        showUpload();

        storiesCell = new DialogStoriesCell(context, this, currentAccount, DialogStoriesCell.TYPE_DIALOGS);
        // The bar draws around the action bar's menu, as over the chats, and opens as there at their top.
        storiesCell.setActionBar(actionBar);
        storiesCell.setProgressToCollapse(0f, false);

        getMessagesController().putChat(Posts.feedChat(), false);
        listView = new RecyclerListView(context) {
            // The posts take their own touches; the list would end a button's press before its tap.
            @Override
            protected boolean allowSelectChildAtPosition(float x, float y) {
                return false;
            }
        };
        layoutManager = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false);
        listView.setLayoutManager(layoutManager);
        listView.setVerticalScrollBarEnabled(false);
        listView.setAdapter(adapter = new Adapter());
        // A post that changed is shown again in its own row, so the video playing in it stays on screen.
        if (listView.getItemAnimator() instanceof androidx.recyclerview.widget.SimpleItemAnimator) {
            ((androidx.recyclerview.widget.SimpleItemAnimator) listView.getItemAnimator()).setSupportsChangeAnimations(false);
        }
        listView.setOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(RecyclerView recyclerView, int dx, int dy) {
                if (layoutManager.findLastVisibleItemPosition() >= adapter.getItemCount() - 4) {
                    load(true);
                }
                if (!waiting.isEmpty() && isAtTop()) {
                    showWaiting(false);
                }
                updateStoriesPosition();
                checkPlayer();
                if (tabGlass != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    tabGlass.onScrolled(dx, dy);
                    updateTabGlass();
                }
            }
        });
        tabGlassCapture = new ViewGroupPartRenderer(listView, content, listView::drawChild);
        FrameLayout feed = new FrameLayout(context) {
            private float startY;
            private boolean pulled;

            // Pulled down at the top of the feed, past a finger's length: the feed is fetched from the server again.
            @Override
            public boolean dispatchTouchEvent(android.view.MotionEvent event) {
                if (playingCell != null) {
                    playingCell.controls().touched();
                }
                int action = event.getActionMasked();
                if (action == android.view.MotionEvent.ACTION_DOWN) {
                    startY = event.getY();
                    pulled = false;
                } else if (action == android.view.MotionEvent.ACTION_MOVE && !refreshing && query == null && !listView.canScrollVertically(-1)
                        && (playingCell == null || !playingCell.controls().isHeld())) {
                    float pull = Math.max(0, event.getY() - startY);
                    pulled = pull > AndroidUtilities.dp(PULL_DP);
                    refreshView.setVisibility(pull > 0 ? View.VISIBLE : View.GONE);
                    refreshView.setTranslationY(Math.min(pull, AndroidUtilities.dp(PULL_DP)) / 2f);
                    refreshView.setAlpha(Math.min(1f, pull / AndroidUtilities.dp(PULL_DP)));
                } else if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
                    if (pulled && action == android.view.MotionEvent.ACTION_UP) {
                        refresh(Posts.REFRESH);
                    } else if (!refreshing) {
                        refreshView.setVisibility(View.GONE);
                    }
                    pulled = false;
                }
                return super.dispatchTouchEvent(event);
            }
        };
        // Under the tabs too, as the chats are, where it fades out behind them.
        listView.setPadding(0, 0, 0, coveredByTabs());
        if (hasMainTabs) {
            ViewCompat.setOnApplyWindowInsetsListener(content, (v, insets) -> {
                navigationBarHeight = AndroidUtilities.getDefaultWindowInsets(insets, false).bottom;
                listView.setPadding(0, 0, 0, coveredByTabs());
                return insets;
            });
        }
        listView.setClipToPadding(false);
        feed.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        // Over the list's first row, as over the chats: scrolled up, the stories shrink into the title.
        feed.addView(storiesCell, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
        feed.setClipChildren(false);
        // The stories alone draw over the title; the posts scroll under it.
        listView.setOutlineProvider(android.view.ViewOutlineProvider.BOUNDS);
        listView.setClipToOutline(true);
        content.setClipChildren(false);
        bubble = new TextView(context);
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        bubble.setTypeface(AndroidUtilities.bold());
        bubble.setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText));
        bubble.setGravity(Gravity.CENTER);
        bubble.setPadding(AndroidUtilities.dp(14), 0, AndroidUtilities.dp(16), 0);
        bubble.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(18), Theme.getColor(Theme.key_featuredStickers_addButton)));
        android.graphics.drawable.Drawable up = context.getResources().getDrawable(R.drawable.msg_go_up).mutate();
        up.setColorFilter(new android.graphics.PorterDuffColorFilter(Theme.getColor(Theme.key_featuredStickers_buttonText), android.graphics.PorterDuff.Mode.SRC_IN));
        bubble.setCompoundDrawablesWithIntrinsicBounds(up, null, null, null);
        bubble.setCompoundDrawablePadding(AndroidUtilities.dp(4));
        bubble.setElevation(AndroidUtilities.dp(2));
        bubble.setVisibility(View.GONE);
        bubble.setAlpha(0f);
        bubble.setOnClickListener(v -> showWaiting(true));
        feed.addView(bubble, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 36, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, 12, 0, 0));
        refreshView = new RadialProgressView(context);
        refreshView.setSize(AndroidUtilities.dp(22));
        refreshView.setBackground(Theme.createCircleDrawable(AndroidUtilities.dp(40), Theme.getColor(Theme.key_windowBackgroundWhite)));
        refreshView.setElevation(AndroidUtilities.dp(3));
        refreshView.setVisibility(View.GONE);
        feed.addView(refreshView, LayoutHelper.createFrame(40, 40, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, 12, 0, 0));
        content.addView(feed, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        fragmentView = content;
        updateStories(false);
        goToPlace();
        listView.post(this::updateStoriesPosition);
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        updateStories(false);
        PostMedia.LISTENERS.addIfAbsent(showDownloads);
        showDownloads();
        // Back from posting or commenting, or from another tab: the newest posts and counts, and the video in view.
        load(false);
        if (listView != null) {
            listView.post(this::checkPlayer);
        }
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        // The back key closes the search first, as over the chats, rather than leaving the tab.
        if (actionBar != null && actionBar.isSearchFieldVisible()) {
            if (invoked) {
                actionBar.closeSearchField();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    // Where the feed is read to, kept while its view is made again, as after the lock screen: the first post in view (0:
    // a row above the posts), its row, and how far down its top is.
    private int placePost;
    private int placeRow = RecyclerView.NO_POSITION;
    private int placeTop;

    @Override
    public void clearViews() {
        keepPlace();
        super.clearViews();
    }

    private void keepPlace() {
        if (query != null) {
            // The new view has no search open: it shows the feed, loaded again.
            AndroidUtilities.cancelRunOnUIThread(searchLater);
            query = null;
            posts.clear();
            endReached = false;
            loaded = false;
            placeRow = RecyclerView.NO_POSITION;
            return;
        }
        View first = listView == null ? null : layoutManager.findViewByPosition(layoutManager.findFirstVisibleItemPosition());
        if (first != null) {
            placeRow = layoutManager.getPosition(first);
            int post = placeRow - headers();
            placePost = post >= 0 && post < posts.size() ? posts.get(post).get(0).getId() : 0;
            placeTop = first.getTop() - ((RecyclerView.LayoutParams) first.getLayoutParams()).topMargin;
        }
        returning = lastPlayed;
    }

    private void goToPlace() {
        int post = placePost == 0 ? -1 : indexOf(placePost);
        int row = post >= 0 ? headers() + post : placePost == 0 ? placeRow : RecyclerView.NO_POSITION;
        if (row != RecyclerView.NO_POSITION) {
            layoutManager.scrollToPositionWithOffset(row, placeTop);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        PostMedia.LISTENERS.remove(showDownloads);
        stopPlayer();
    }

    // The feed plays one video at a time, with sound: the most visible post whose only media is a video. Where each
    // video stopped is kept, so it goes on from there when it comes back, in the feed or opened in full.
    static final String PREFERENCE_MUTED = "posts_feed_muted";
    private static final float VISIBLE_TO_PLAY = 0.6f;
    // How often the page looks for something over it, while a video plays or waits for that to close.
    private static final long COVER_MS = 250;
    private VideoPlayer player;
    private PostCell playingCell;
    private MessageObject playing;
    // When it was asked to play, until its first frame shows; for the log.
    private long playingSince;
    final HashMap<Integer, Long> positions = new HashMap<>();
    // The post whose video played last, and the one gone back to after the lock, which deletes what of it was here: that
    // one waits for its place to download again rather than start over.
    private int lastPlayed;
    private int returning;

    // The video the user paused, which stays so until another plays or it opens on a whole screen.
    private int pausedId;

    private final Runnable checkPlayer = this::checkPlayer;

    /**
     * Plays the video most in view, if any is enough in view, and stops the one that no longer is, or any while
     * something else is over the page, which is looked at again until it closed.
     */
    private void checkPlayer() {
        AndroidUtilities.cancelRunOnUIThread(checkPlayer);
        if (listView == null || isPaused() || getParentActivity() == null) {
            return;
        }
        if (SharedConfig.appLocked) {
            // Nothing plays behind the lock screen; the passcode makes the view again, which looks again.
            stopPlayer();
            return;
        }
        if (isCovered()) {
            stopPlayer();
            AndroidUtilities.runOnUIThread(checkPlayer, COVER_MS);
            return;
        }
        PostCell best = null;
        float bestShown = VISIBLE_TO_PLAY;
        for (int i = 0; i < listView.getChildCount(); i++) {
            View child = listView.getChildAt(i);
            if (!(child instanceof PostCell) || ((PostCell) child).video() == null || child.getHeight() == 0) {
                continue;
            }
            int top = Math.max(child.getTop(), 0);
            int bottom = Math.min(child.getBottom(), listView.getHeight() - listView.getPaddingBottom());
            float shown = (bottom - top) / (float) Math.min(child.getHeight(), listView.getHeight() - listView.getPaddingBottom());
            if (shown >= bestShown) {
                bestShown = shown;
                best = (PostCell) child;
            }
        }
        // The same video, shown again after the feed reloaded, goes on playing.
        if (best == playingCell && (best == null || playing != null && best.video().getId() == playing.getId())) {
            playing = best == null ? null : best.video();
            if (best != null) {
                AndroidUtilities.runOnUIThread(checkPlayer, COVER_MS);
            }
            return;
        }
        // The same video in another card, as the feed loads again, stays paused.
        if (playing != null && (best == null || best.video().getId() != playing.getId())) {
            pausedId = 0;
        }
        stopPlayer();
        if (best != null) {
            startPlayer(best, best.video());
        }
    }

    /**
     * Whether a story, the camera, a picture, a sheet or a call is over the page: none of them pauses it, and each may
     * have a sound of its own.
     */
    private boolean isCovered() {
        BaseFragment top = LaunchActivity.getLastFragment();
        return hasStoryViewer() || top != null && top.hasStoryViewer() || StoryRecorder.isVisible()
                || PhotoViewer.hasInstance() && PhotoViewer.getInstance().isVisible()
                || getVisibleDialog() != null && getVisibleDialog().isShowing()
                || VoIPService.getSharedInstance() != null;
    }

    private void startPlayer(PostCell cell, MessageObject video) {
        playingCell = cell;
        playing = video;
        lastPlayed = video.getId();
        playingSince = SystemClock.elapsedRealtime();
        PostMedia.watch(this, currentAccount, video.getDocument());
        player = new VideoPlayer();
        player.setDelegate(new VideoPlayer.VideoPlayerDelegate() {
            @Override
            public void onStateChanged(boolean playWhenReady, int playbackState) {
            }

            @Override
            public void onError(VideoPlayer failed, Exception e) {
                FileLog.e("cogram: feed video not played", e);
                if (failed == player) {
                    stopPlayer();
                }
            }

            @Override
            public void onVideoSizeChanged(int width, int height, int unappliedRotationDegrees, float pixelWidthHeightRatio) {
            }

            @Override
            public void onRenderedFirstFrame() {
                if (playingCell == cell) {
                    if (playingSince != 0) {
                        PostMedia.played(video.getDocument().id, playingSince, true);
                        playingSince = 0;
                    }
                    cell.showVideo();
                }
            }
        });
        player.setTextureView(cell.attachVideo(isMuted()));
        Uri source = FileStreamLoadOperation.prepareUri(currentAccount, video.getDocument(), video);
        player.preparePlayer(source, "other");
        player.setLooping(true);
        setMuted(player, isMuted());
        long position = positionOf(video, source);
        if (position > 0) {
            player.seekTo(position);
        }
        if (video.getId() != pausedId) {
            player.play();
        }
        cell.controls().play(player, video, isFile(source));
        AndroidUtilities.runOnUIThread(checkPlayer, COVER_MS);
    }

    /** Whether a video plays from a file that is here whole, not from its download. */
    static boolean isFile(Uri source) {
        return source != null && "file".equals(source.getScheme());
    }

    /** Where a video goes on from: where it stopped, or its start (0) while that part of it is not here. */
    long positionOf(MessageObject video, Uri source) {
        Long position = positions.get(video.getId());
        double duration = video.getDuration() * 1000;
        if (position == null || duration <= 0) {
            return 0;
        }
        boolean here = video.getId() == returning || isFile(source)
                || PostMedia.isHere(ApplicationLoader.applicationContext, video.getDocument().id, (float) (position / duration));
        return here ? position : 0;
    }

    /** Stops the feed's video, keeping where it stopped. */
    private void stopPlayer() {
        AndroidUtilities.cancelRunOnUIThread(checkPlayer);
        if (player != null) {
            if (playing != null) {
                if (playingSince == 0) {
                    positions.put(playing.getId(), player.getCurrentPosition());
                } else {
                    PostMedia.played(playing.getDocument().id, playingSince, false);
                }
                PostMedia.leave(this, currentAccount, playing.getDocument());
            }
            player.releasePlayer(true);
            player = null;
        }
        if (playingCell != null) {
            playingCell.detachVideo();
        }
        playingCell = null;
        playing = null;
    }

    private final Runnable showDownloads = this::showDownloads;

    /** How far the downloads of the posts in view are. */
    private void showDownloads() {
        for (int i = 0; listView != null && i < listView.getChildCount(); i++) {
            if (listView.getChildAt(i) instanceof PostCell) {
                ((PostCell) listView.getChildAt(i)).updateProgress();
            }
        }
    }

    private void showUpload() {
        if (uploadBar == null) {
            return;
        }
        float progress = PostMedia.progress();
        uploadBar.setVisibility(progress < 0 ? View.GONE : View.VISIBLE);
        uploadBar.setProgress(Math.max(0f, progress), progress > 0);
    }

    /**
     * Turns a video's sound on or off. With sound it asks the phone for it, as players do: what else plays stops, and
     * the video stops when a call or another app takes the sound. To be called once the player is prepared.
     */
    static void setMuted(VideoPlayer player, boolean muted) {
        player.setMute(muted);
        player.handleAudioFocus(!muted);
    }

    /** Sound is on unless turned off here, or the phone is silent. */
    static boolean isMuted() {
        android.media.AudioManager audio = (android.media.AudioManager) ApplicationLoader.applicationContext.getSystemService(Context.AUDIO_SERVICE);
        boolean silent = audio != null && audio.getRingerMode() != android.media.AudioManager.RINGER_MODE_NORMAL;
        return silent || MessagesController.getGlobalMainSettings().getBoolean(PREFERENCE_MUTED, false);
    }

    private void load(boolean more) {
        load(more, 0);
    }

    /**
     * Asks for the newest page of the feed, or the page below. With {@link Posts#REFRESH} or {@link Posts#CHECK} the
     * newest are fetched from the server first.
     */
    private void load(boolean more, long how) {
        boolean refresh = how != 0;
        if (more && (loading || endReached || posts.isEmpty())) {
            return;
        }
        loading = true;
        int asked = ++generation;
        TLObject request;
        if (query != null) {
            TLRPC.TL_messages_search search = new TLRPC.TL_messages_search();
            search.peer = getMessagesController().getInputPeer(-Posts.FEED_ID);
            search.q = query;
            search.filter = new TLRPC.TL_inputMessagesFilterEmpty();
            search.offset_id = more ? oldestId() : 0;
            search.limit = PAGE;
            request = search;
        } else {
            TLRPC.TL_messages_getHistory history = new TLRPC.TL_messages_getHistory();
            history.peer = getMessagesController().getInputPeer(-Posts.FEED_ID);
            history.offset_id = more ? oldestId() : 0;
            history.limit = PAGE;
            if (refresh) {
                history.hash = how;
            }
            request = history;
        }
        boolean searching = query != null;
        getConnectionsManager().sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (asked != generation) {
                // A newer load took its place; what this refresh fetched is kept here and shows with that load.
                if (how == Posts.REFRESH) {
                    setRefreshing(false);
                }
                return;
            }
            loading = false;
            if (how == Posts.REFRESH) {
                setRefreshing(false);
            }
            boolean first = !loaded;
            loaded = true;
            if (!(response instanceof TLRPC.messages_Messages)) {
                adapter.notifyDataSetChanged();
                return;
            }
            TLRPC.messages_Messages page = (TLRPC.messages_Messages) response;
            getMessagesController().putUsers(page.users, false);
            getMessagesController().putChats(page.chats, false);
            if (more) {
                endReached = page.messages.isEmpty();
                int before = posts.size();
                group(page.messages, posts);
                // The last post may have gone on with this page (an album), then the new ones, then the end.
                adapter.notifyItemChanged(headers() + before - 1);
                adapter.notifyItemRangeInserted(headers() + before, posts.size() - before);
                if (endReached) {
                    adapter.notifyItemRemoved(headers() + posts.size());
                }
            } else if (first || posts.isEmpty() || searching) {
                posts.clear();
                waiting.clear();
                endReached = page.messages.isEmpty();
                group(page.messages, posts);
                adapter.notifyDataSetChanged();
            } else {
                merge(group(page.messages, new ArrayList<>()));
            }
            // Shown at once from what is kept; then the server is asked for newer ones, now and then, without a word
            // unless there is nothing to show meanwhile.
            if (!more && !refresh && !searching && System.currentTimeMillis() - refreshed > REFRESH_MS) {
                refresh(posts.isEmpty() ? Posts.REFRESH : Posts.CHECK);
            }
        }));
    }

    /**
     * Shows the posts kept here whose text has these words (empty: none yet), or the feed again (null). A search is
     * asked once typing pauses.
     */
    private void search(String text) {
        String wanted = text == null ? null : text.trim();
        if (wanted == null ? query == null : wanted.equals(query)) {
            return;
        }
        stopPlayer();
        query = wanted;
        posts.clear();
        waiting.clear();
        endReached = wanted != null && wanted.isEmpty();
        loaded = wanted != null;
        updateBubble();
        updateStoriesPosition();
        adapter.notifyDataSetChanged();
        AndroidUtilities.cancelRunOnUIThread(searchLater);
        if (wanted == null) {
            load(false);
        } else if (!wanted.isEmpty()) {
            AndroidUtilities.runOnUIThread(searchLater, SEARCH_DELAY_MS);
        }
    }

    private final Runnable searchLater = () -> load(false);

    /**
     * Fetches the feed from the server again and merges what is new (see merge): all of it with the spinner at its top
     * ({@link Posts#REFRESH}), or quietly, only what is new ({@link Posts#CHECK}).
     */
    private void refresh(long how) {
        refreshed = System.currentTimeMillis();
        if (how == Posts.REFRESH) {
            setRefreshing(true);
        }
        load(false, how);
    }

    /**
     * Groups messages, newest first, into posts (an album's messages are next to each other), added to the list
     * given, which an album may go on from. Returns that list.
     */
    private List<List<MessageObject>> group(List<TLRPC.Message> messages, List<List<MessageObject>> into) {
        List<MessageObject> post = into.isEmpty() ? null : into.get(into.size() - 1);
        for (TLRPC.Message message : messages) {
            MessageObject object = new MessageObject(currentAccount, message, true, true);
            long group = message.grouped_id;
            if (post != null && group != 0 && group == post.get(0).messageOwner.grouped_id) {
                post.add(0, object);
            } else {
                post = new ArrayList<>();
                post.add(object);
                into.add(post);
            }
        }
        return into;
    }

    /**
     * Takes the newest page into the feed without moving what is read: posts shown are updated where they are, and
     * newer ones go on top at once when the top is in view or the newest is ours, or else wait under the bubble.
     */
    private void merge(List<List<MessageObject>> page) {
        int newest = posts.get(0).get(0).getId();
        ArrayList<List<MessageObject>> newer = new ArrayList<>();
        boolean ours = false;
        for (List<MessageObject> post : page) {
            int at = indexOf(post.get(0).getId());
            if (at >= 0) {
                if (!sameAs(posts.get(at), post)) {
                    posts.set(at, post);
                    adapter.notifyItemChanged(headers() + at);
                }
            } else if (post.get(0).getId() > newest) {
                newer.add(post);
                ours |= post.get(0).getFromChatId() == getUserConfig().getClientUserId();
            }
        }
        waiting.clear();
        waiting.addAll(newer);
        if (!waiting.isEmpty() && (ours || isAtTop())) {
            showWaiting(ours);
        } else {
            updateBubble();
        }
        listView.post(this::checkPlayer);
    }

    /** Whether a post fetched again shows as it is shown: its messages, text and comments count. */
    private static boolean sameAs(List<MessageObject> shown, List<MessageObject> fetched) {
        if (shown.size() != fetched.size()) {
            return false;
        }
        for (int i = 0; i < shown.size(); i++) {
            TLRPC.Message a = shown.get(i).messageOwner;
            TLRPC.Message b = fetched.get(i).messageOwner;
            if (a.id != b.id || a.edit_date != b.edit_date || !android.text.TextUtils.equals(a.message, b.message)
                    || (a.replies == null ? -1 : a.replies.replies) != (b.replies == null ? -1 : b.replies.replies)) {
                return false;
            }
        }
        return true;
    }

    private int indexOf(int postId) {
        for (int i = 0; i < posts.size(); i++) {
            if (posts.get(i).get(0).getId() == postId) {
                return i;
            }
        }
        return -1;
    }

    /** The rows before the posts: the room of the stories and the "what's on your mind" row; none while searching. */
    private int headers() {
        return query == null ? 2 : 0;
    }

    /** Whether the top of the feed is in view, where new posts may go in at once. */
    private boolean isAtTop() {
        return layoutManager.findFirstVisibleItemPosition() <= headers();
    }

    /** Puts the posts waiting under the bubble on top of the feed, and goes up to them when asked. */
    private void showWaiting(boolean scroll) {
        if (!waiting.isEmpty()) {
            posts.addAll(0, waiting);
            adapter.notifyItemRangeInserted(headers(), waiting.size());
            waiting.clear();
        }
        updateBubble();
        if (scroll) {
            listView.smoothScrollToPosition(0);
        }
    }

    /** The bubble over the feed that tells how many new posts wait, which shows them when tapped. */
    private void updateBubble() {
        if (bubble == null) {
            return;
        }
        boolean show = !waiting.isEmpty();
        if (show) {
            bubble.setText(waiting.size() == 1 ? LocaleController.getString(R.string.PhogramNewPostOne)
                    : LocaleController.formatString(R.string.PhogramNewPostsCount, waiting.size()));
        }
        if (show == (bubble.getTag() != null)) {
            return;
        }
        bubble.setTag(show ? 1 : null);
        bubble.animate().cancel();
        if (show) {
            bubble.setVisibility(View.VISIBLE);
        }
        bubble.animate().alpha(show ? 1f : 0f).translationY(show ? 0 : -AndroidUtilities.dp(16)).setDuration(200)
                .withEndAction(() -> {
                    if (bubble.getTag() == null) {
                        bubble.setVisibility(View.GONE);
                    }
                }).start();
    }

    private void setRefreshing(boolean on) {
        refreshing = on;
        // An empty feed shows placeholder cards while it is fetched, or what it is for once it was (see footer).
        if (posts.isEmpty() && adapter != null) {
            adapter.notifyItemChanged(headers());
        }
        if (refreshView != null) {
            refreshView.setVisibility(on ? View.VISIBLE : View.GONE);
            refreshView.setAlpha(1f);
            refreshView.setTranslationY(on ? AndroidUtilities.dp(PULL_DP) / 2f : 0);
        }
    }

    /** Takes deleted posts out where they are, so nothing else moves. */
    private void removePosts(List<Integer> messageIds) {
        for (int i = posts.size() - 1; i >= 0; i--) {
            for (MessageObject message : posts.get(i)) {
                if (messageIds.contains(message.getId())) {
                    posts.remove(i);
                    adapter.notifyItemRemoved(headers() + i);
                    break;
                }
            }
        }
        for (int i = waiting.size() - 1; i >= 0; i--) {
            if (messageIds.contains(waiting.get(i).get(0).getId())) {
                waiting.remove(i);
            }
        }
        updateBubble();
    }

    private int oldestId() {
        List<MessageObject> last = posts.get(posts.size() - 1);
        return last.get(0).getId();
    }

    /**
     * Our own posts channel, where what we post is sent: the gateway publishes what is sent there (see
     * CogramGateway#sendPost). Returns its dialog id.
     */
    private long ownPosts() {
        long self = getUserConfig().getClientUserId();
        TLRPC.User user = getUserConfig().getCurrentUser();
        String name = user == null || user.first_name == null ? "" : user.first_name;
        getMessagesController().putChat(Posts.chat(Posts.channelOf(self), name, true), false);
        return -Posts.channelOf(self);
    }

    /** Writes a post of text alone. */
    private void openTextPost() {
        if (getParentActivity() == null) {
            return;
        }
        EditTextBoldCursor field = new EditTextBoldCursor(getParentActivity());
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        field.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        field.setHint(LocaleController.getString(R.string.PhogramWhatsOnYourMind));
        field.setGravity(Gravity.TOP | (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT));
        field.setMinLines(3);
        field.setMaxLines(10);
        field.setBackground(null);
        field.setLineColors(Theme.getColor(Theme.key_dialogInputField), Theme.getColor(Theme.key_dialogInputFieldActivated), Theme.getColor(Theme.key_text_RedBold));
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(Posts.MAX_TEXT)});
        FrameLayout box = new FrameLayout(getParentActivity());
        box.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 8, 24, 0));
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle(LocaleController.getString(R.string.PhogramNewPost));
        builder.setView(box);
        builder.setPositiveButton(LocaleController.getString(R.string.PhogramPublish), (dialog, which) -> {
            String text = field.getText() == null ? "" : field.getText().toString().trim();
            if (!text.isEmpty()) {
                getSendMessagesHelper().sendMessage(SendMessagesHelper.SendMessageParams.of(text, ownPosts()));
            }
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> {
            field.requestFocus();
            AndroidUtilities.showKeyboard(field);
        });
        showDialog(dialog);
    }

    /**
     * Picks up to ten photos and videos, with a caption, from Telegram's gallery sheet (its camera and photo editor
     * included), and posts them as one album.
     */
    private void openGallery() {
        if (getParentActivity() == null) {
            return;
        }
        long dialogId = ownPosts();
        if (attachAlert == null) {
            attachAlert = new ChatAttachAlert(getParentActivity(), this, false, false, true, getResourceProvider());
            attachAlert.setAllowEnterCaption(true);
            attachAlert.setMaxSelectedPhotos(Posts.MAX_MEDIA, true);
            attachAlert.setDelegate(new ChatAttachAlert.ChatAttachViewDelegate() {
                @Override
                public void didPressedButton(int button, boolean arg, boolean notify, int scheduleDate, int scheduleRepeatPeriod, long effectId, boolean invertMedia, boolean forceDocument, long payStars) {
                    if (button == 7 || button == 8) {
                        sendPicked(dialogId);
                    }
                }

                @Override
                public void doOnIdle(Runnable runnable) {
                    getNotificationCenter().doOnIdle(runnable);
                }
            });
            // Files picked in the sheet's file list: their pictures and videos are posted, as the gallery's are.
            attachAlert.setDocumentsDelegate(new ChatAttachAlertDocumentLayout.DocumentSelectActivityDelegate() {
                @Override
                public void didSelectFiles(ArrayList<String> files, String caption, ArrayList<TLRPC.MessageEntity> entities, ArrayList<MessageObject> messages, boolean notify, int scheduleDate, int scheduleRepeatPeriod, long effectId, boolean invertMedia, long payStars) {
                    ArrayList<SendMessagesHelper.SendingMediaInfo> media = new ArrayList<>();
                    for (int i = 0; files != null && i < files.size(); i++) {
                        String mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                                android.webkit.MimeTypeMap.getFileExtensionFromUrl(files.get(i).toLowerCase(java.util.Locale.ROOT)));
                        if (mime == null || !mime.startsWith("image/") && !mime.startsWith("video/")) {
                            media.clear();
                            break;
                        }
                        SendMessagesHelper.SendingMediaInfo info = new SendMessagesHelper.SendingMediaInfo();
                        info.path = files.get(i);
                        info.isVideo = mime.startsWith("video/");
                        media.add(info);
                    }
                    if (!media.isEmpty()) {
                        media.get(0).caption = caption;
                        media.get(0).entities = entities;
                    }
                    send(dialogId, media);
                }

                @Override
                public void didSelectPhotos(ArrayList<SendMessagesHelper.SendingMediaInfo> photos, boolean notify, int scheduleDate, int scheduleRepeatPeriod, long payStars) {
                    send(dialogId, photos);
                }
            });
            // Videos too, which the sheet leaves out of its gallery outside a chat.
            attachAlert.getPhotoLayout().setIncludeVideosInGallery(true);
        }
        attachAlert.setDialogId(dialogId);
        attachAlert.getPhotoLayout().loadGalleryPhotos();
        attachAlert.enableDefaultMode();
        attachAlert.init();
        showDialog(attachAlert);
    }

    /** Sends what was picked in the gallery sheet to our posts, as Telegram sends an album to a chat. */
    private void sendPicked(long dialogId) {
        HashMap<Object, Object> picked = attachAlert.getPhotoLayout().getSelectedPhotos();
        ArrayList<Object> order = attachAlert.getPhotoLayout().getSelectedPhotosOrder();
        ArrayList<SendMessagesHelper.SendingMediaInfo> media = new ArrayList<>();
        for (int i = 0; i < order.size() && media.size() < Posts.MAX_MEDIA; i++) {
            Object entry = picked.get(order.get(i));
            if (!(entry instanceof MediaController.PhotoEntry)) {
                continue;
            }
            MediaController.PhotoEntry photo = (MediaController.PhotoEntry) entry;
            SendMessagesHelper.SendingMediaInfo info = new SendMessagesHelper.SendingMediaInfo();
            info.isVideo = photo.isVideo;
            info.path = !photo.isVideo && photo.imagePath != null ? photo.imagePath : photo.path;
            info.thumbPath = photo.thumbPath;
            info.caption = photo.caption != null ? photo.caption.toString() : null;
            info.entities = photo.entities;
            info.masks = photo.stickers;
            info.videoEditedInfo = photo.editedInfo;
            media.add(info);
            photo.reset();
        }
        send(dialogId, media);
    }

    /**
     * Posts pictures and videos as one album, as Telegram sends an album to a chat; tells what a post may hold when
     * there is none to post or too many.
     */
    private void send(long dialogId, ArrayList<SendMessagesHelper.SendingMediaInfo> media) {
        if (attachAlert != null) {
            attachAlert.dismiss(true);
        }
        if (media == null || media.isEmpty() || media.size() > Posts.MAX_MEDIA) {
            CogramGateway.showPostUnavailable();
            return;
        }
        // Told before Telegram spends a while compressing it, not after.
        for (SendMessagesHelper.SendingMediaInfo info : media) {
            if (info.isVideo && durationMs(info) > Posts.MAX_VIDEO_MS) {
                CogramGateway.showPostBulletin(R.string.PhogramVideoTooLong);
                return;
            }
        }
        SendMessagesHelper.prepareSendingMedia(getAccountInstance(), media, dialogId, null, null, null, null, false, true,
                null, true, 0, 0, 0, false, null, null, 0, false, 0, 0, null);
    }

    /** How long a picked video plays, once trimmed if it was; 0 when it cannot be told, which the backend checks. */
    private static long durationMs(SendMessagesHelper.SendingMediaInfo info) {
        if (info.videoEditedInfo != null && info.videoEditedInfo.estimatedDuration > 0) {
            return info.videoEditedInfo.estimatedDuration;
        }
        if (info.path == null) {
            return 0;
        }
        android.media.MediaMetadataRetriever retriever = new android.media.MediaMetadataRetriever();
        try {
            retriever.setDataSource(info.path);
            String duration = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            return duration == null ? 0 : Long.parseLong(duration);
        } catch (Exception e) {
            return 0;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    // Closed, the viewer leaves the feed's video going on from where it was watched in full.
    private final PhotoViewer.EmptyPhotoViewerProvider viewerProvider = new PhotoViewer.EmptyPhotoViewerProvider() {
        @Override
        public void willHidePhotoViewer() {
            PhotoViewer viewer = PhotoViewer.getInstance();
            MessageObject shown = viewer.getCurrentMessageObject();
            VideoPlayer full = viewer.getVideoPlayer();
            if (shown != null && shown.isVideo() && full != null) {
                positions.put(shown.getId(), full.getCurrentPosition());
            }
            if (listView != null) {
                listView.post(PostsActivity.this::checkPlayer);
            }
        }
    };

    private final PostCell.Delegate cellDelegate = new PostCell.Delegate() {
        @Override
        public void openProfile(long userId) {
            Bundle args = new Bundle();
            args.putLong("user_id", userId);
            presentFragment(new ProfileActivity(args));
        }

        @Override
        public void openMedia(List<MessageObject> media, int index) {
            if (getParentActivity() == null || index >= media.size()) {
                return;
            }
            // A single video opens among the feed's other videos, swiped up and down; an album in Telegram's viewer.
            MessageObject opened = media.get(index);
            if (media.size() == 1 && opened.isVideo() && opened.messageOwner.grouped_id == 0) {
                openClips(opened);
                return;
            }
            if (opened == playing && player != null && opened.getDuration() > 0) {
                opened.forceSeekTo = Math.min(1f, player.getCurrentPosition() / 1000f / (float) opened.getDuration());
            }
            stopPlayer();
            PhotoViewer.getInstance().setParentActivity(PostsActivity.this);
            PhotoViewer.getInstance().openPhoto(new ArrayList<>(media), index, -Posts.FEED_ID, 0, 0, viewerProvider);
        }

        @Override
        public void openComments(MessageObject post) {
            PostsActivity.this.openComments(post, PostsActivity.this);
        }

        @Override
        public void retryMedia(PostCell cell) {
            if (cell == playingCell) {
                stopPlayer();
            }
            cell.reload();
            checkPlayer();
        }

        @Override
        public boolean isMuted() {
            return PostsActivity.this.isMuted();
        }

        @Override
        public void tapVideo(PostCell cell) {
            if (cell != playingCell || player == null) {
                openMedia(Collections.singletonList(cell.video()), 0);
            } else if (player.isPlaying()) {
                pausedId = playing.getId();
                player.pause();
            } else {
                pausedId = 0;
                player.play();
            }
        }

        @Override
        public void toggleMute() {
            boolean muted = !isMuted();
            MessagesController.getGlobalMainSettings().edit().putBoolean(PREFERENCE_MUTED, muted).apply();
            if (player != null) {
                PostsActivity.setMuted(player, muted);
            }
            if (playingCell != null) {
                playingCell.setMuted(muted);
            }
        }

        @Override
        public void openMenu(View anchor, List<MessageObject> post) {
            MessageObject first = post.get(0);
            long author = first.getFromChatId();
            ItemOptions options = ItemOptions.makeOptions(PostsActivity.this, anchor);
            if (author == getUserConfig().getClientUserId()) {
                options.add(R.drawable.msg_delete, LocaleController.getString(R.string.Delete), true, () -> deletePost(post, null));
            } else {
                options.add(R.drawable.msg_openprofile, LocaleController.getString(R.string.PhogramViewProfile), () -> openProfile(author));
                options.add(R.drawable.msg_leave, LocaleController.getString(R.string.PhogramUnfollow), true, () -> unfollow(author));
            }
            options.show();
        }
    };

    /** Opens the feed's videos from this one, or from the newest (null). */
    private void openClips(MessageObject from) {
        ArrayList<MessageObject> clips = new ArrayList<>();
        for (List<MessageObject> post : posts) {
            if (ClipsActivity.isClip(post)) {
                clips.add(post.get(0));
            }
        }
        if (clips.isEmpty()) {
            return;
        }
        if (from != null && from == playing && player != null) {
            positions.put(from.getId(), player.getCurrentPosition());
        }
        pausedId = 0;
        presentFragment(new ClipsActivity(this, clips, Math.max(0, clips.indexOf(from))));
    }

    /** Opens the feed's videos again at this one, which the lock closed (see LockReturn), where it was watched to. */
    void reopenClip(int id) {
        returning = id;
        int at = indexOf(id);
        if (at >= 0) {
            openClips(posts.get(at).get(0));
            return;
        }
        // Swiped to below what the feed has loaded: its videos from there on.
        TLRPC.TL_messages_getHistory request = new TLRPC.TL_messages_getHistory();
        request.peer = getMessagesController().getInputPeer(-Posts.FEED_ID);
        request.offset_id = id + 1;
        request.limit = PAGE;
        getConnectionsManager().sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (!(response instanceof TLRPC.messages_Messages) || isPaused() || getParentActivity() == null) {
                return;
            }
            TLRPC.messages_Messages page = (TLRPC.messages_Messages) response;
            getMessagesController().putUsers(page.users, false);
            List<MessageObject> clips = ClipsActivity.clipsOf(currentAccount, page);
            if (!clips.isEmpty() && clips.get(0).getId() == id) {
                presentFragment(new ClipsActivity(this, clips, 0));
            }
        }));
    }

    /** Opens a post's comments: Telegram's page of a channel post's comments, for the thread the gateway answers. */
    void openComments(MessageObject post, BaseFragment from) {
        TLRPC.TL_messages_getDiscussionMessage request = new TLRPC.TL_messages_getDiscussionMessage();
        request.peer = getMessagesController().getInputPeer(-Posts.FEED_ID);
        request.msg_id = post.getId();
        getConnectionsManager().sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (!(response instanceof TLRPC.TL_messages_discussionMessage) || getParentActivity() == null) {
                return;
            }
            TLRPC.TL_messages_discussionMessage discussion = (TLRPC.TL_messages_discussionMessage) response;
            getMessagesController().putUsers(discussion.users, false);
            getMessagesController().putChats(discussion.chats, false);
            ArrayList<MessageObject> thread = new ArrayList<>();
            for (TLRPC.Message message : discussion.messages) {
                message.isThreadMessage = true;
                thread.add(new MessageObject(currentAccount, message, true, true));
            }
            if (thread.isEmpty()) {
                return;
            }
            Bundle args = new Bundle();
            args.putLong("chat_id", -thread.get(0).getDialogId());
            args.putInt("message_id", Math.max(1, discussion.read_inbox_max_id));
            ChatActivity comments = new ChatActivity(args);
            comments.setThreadMessages(thread, getMessagesController().getChat(Posts.FEED_ID), post.getId(),
                    discussion.read_inbox_max_id, discussion.read_outbox_max_id, null);
            from.presentFragment(comments);
        }));
    }

    void deletePost(List<MessageObject> post, Runnable deleted) {
        if (getParentActivity() == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle(LocaleController.getString(R.string.PhogramDeletePost));
        builder.setMessage(LocaleController.getString(R.string.PhogramDeletePostText));
        builder.setPositiveButton(LocaleController.getString(R.string.Delete), (dialog, which) -> {
            ArrayList<Integer> ids = new ArrayList<>();
            for (MessageObject message : post) {
                ids.add(message.getId());
            }
            getMessagesController().deleteMessages(ids, null, null, -Posts.FEED_ID, 0, true, ChatActivity.MODE_DEFAULT);
            removePosts(ids);
            if (deleted != null) {
                deleted.run();
            }
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog dialog = builder.create();
        showDialog(dialog);
        View button = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
        if (button instanceof TextView) {
            ((TextView) button).setTextColor(Theme.getColor(Theme.key_text_RedBold));
        }
    }

    /** Stops following someone, as leaving their posts channel does (see XmppBackend#follow). */
    void unfollow(long userId) {
        TLRPC.User user = getMessagesController().getUser(userId);
        TLRPC.User self = getUserConfig().getCurrentUser();
        if (user == null || self == null) {
            return;
        }
        TLRPC.TL_channel channel = Posts.chat(Posts.channelOf(userId), user.first_name == null ? "" : user.first_name, false);
        getMessagesController().putChat(channel, false);
        getMessagesController().deleteParticipantFromChat(channel.id, self);
        for (int i = posts.size() - 1; i >= 0; i--) {
            if (posts.get(i).get(0).getFromChatId() == userId) {
                posts.remove(i);
                adapter.notifyItemRemoved(headers() + i);
            }
        }
    }

    /**
     * Places the stories over their room in the list, as the chats do: in full at the top, and shrunk into the
     * title as the room scrolls away.
     */
    private void updateStoriesPosition() {
        if (storiesCell == null || listView == null) {
            return;
        }
        storiesCell.setVisibility(query == null ? View.VISIBLE : View.GONE);
        int room = AndroidUtilities.dp(DialogStoriesCell.HEIGHT_IN_DP);
        View first = layoutManager.findViewByPosition(0);
        int scrolled = query != null ? room : first != null ? Math.max(0, Math.min(room, -first.getTop()))
                : layoutManager.findFirstVisibleItemPosition() > 0 ? room : 0;
        // The bar has 8dp of room on its top, which the chats lift it by too.
        storiesCell.setTranslationY(-scrolled - AndroidUtilities.dp(8));
        storiesCell.setProgressToCollapse(scrolled / (float) room);
        // The title gives way to the shrunk stories, which tell their own, as over the chats.
        if (actionBar.getTitleTextView() != null) {
            actionBar.getTitleTextView().setAlpha(1f - scrolled / (float) room);
        }
    }

    private void updateStories(boolean animated) {
        if (storiesCell != null) {
            storiesCell.updateItems(animated, false);
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.storiesUpdated) {
            updateStories(true);
        } else if (id == NotificationCenter.didReceiveNewMessages) {
            long dialogId = (Long) args[0];
            if ((dialogId == -Posts.FEED_ID || dialogId == -Posts.DISCUSSION_ID) && !(Boolean) args[2]) {
                load(false);
            }
        } else if (id == NotificationCenter.messageReceivedByServer) {
            // A post of ours, published: it goes on top (see merge).
            if (args.length > 3 && args[3] instanceof Long && (Long) args[3] == -Posts.channelOf(getUserConfig().getClientUserId())) {
                load(false);
            }
        } else if (id == NotificationCenter.messagesDeleted) {
            long channelId = (Long) args[1];
            if (channelId == Posts.DISCUSSION_ID) {
                load(false);
            } else if (channelId == Posts.FEED_ID || channelId == Posts.channelOf(getUserConfig().getClientUserId())) {
                @SuppressWarnings("unchecked")
                List<Integer> deleted = (List<Integer>) args[0];
                removePosts(deleted);
            }
        }
    }

    /** How much of the page's bottom the tab bar and the system's navigation bar cover. */
    private int coveredByTabs() {
        return hasMainTabs ? navigationBarHeight + AndroidUtilities.dp(DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS) : 0;
    }

    private void updateTabGlass() {
        if (tabGlass != null && tabGlassCapture != null && fragmentView != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            tabGlass.update(fragmentView, coveredByTabs(), Theme.getColor(Theme.key_windowBackgroundGray), tabGlassCapture);
        }
    }

    @Override
    public BlurredBackgroundSourceRenderNode getGlassSource() {
        return tabGlass != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S ? tabGlass.source() : null;
    }

    @Override
    public void onParentTabReselected() {
        openGallery();
    }

    @Override
    public void onParentScrollToTop() {
        if (listView != null) {
            listView.smoothScrollToPosition(0);
        }
    }

    /** The "what's on your mind" row: our picture and a field that opens our posts, where we post. */
    private View composer(Context context) {
        FrameLayout row = new FrameLayout(context);
        row.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        int start = LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT;
        int end = LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT;
        BackupImageView avatar = new BackupImageView(context);
        avatar.setRoundRadius(AndroidUtilities.dp(20));
        TLRPC.User self = getUserConfig().getCurrentUser();
        AvatarDrawable drawable = new AvatarDrawable();
        drawable.setInfo(currentAccount, self);
        avatar.setForUserOrChat(self, drawable);
        row.addView(avatar, frame(40, 40, start | Gravity.CENTER_VERTICAL, 12, 0, 0, 0));
        TextView field = new TextView(context);
        field.setText(LocaleController.getString(R.string.PhogramWhatsOnYourMind));
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        field.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        field.setGravity(Gravity.CENTER_VERTICAL | start);
        field.setPadding(AndroidUtilities.dp(14), 0, AndroidUtilities.dp(14), 0);
        field.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(20), Theme.getColor(Theme.key_windowBackgroundGray)));
        row.addView(field, frame(LayoutHelper.MATCH_PARENT, 40, start | Gravity.CENTER_VERTICAL, 62, 0, 56, 0));
        ImageView photo = new ImageView(context);
        photo.setImageResource(R.drawable.msg_photos);
        photo.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGreenText));
        photo.setScaleType(ImageView.ScaleType.CENTER);
        row.addView(photo, frame(40, 40, end | Gravity.CENTER_VERTICAL, 0, 0, 8, 0));
        row.setOnClickListener(v -> openTextPost());
        field.setOnClickListener(v -> openTextPost());
        photo.setOnClickListener(v -> openGallery());
        row.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(64)));
        return row;
    }

    /** A frame's layout with margins from the reading side, so the same layout reads right in Arabic. */
    private static FrameLayout.LayoutParams frame(int width, int height, int gravity, int start, int top, int end, int bottom) {
        return LocaleController.isRTL ? LayoutHelper.createFrame(width, height, gravity, end, top, start, bottom)
                : LayoutHelper.createFrame(width, height, gravity, start, top, end, bottom);
    }

    private final class Adapter extends RecyclerListView.SelectionAdapter {

        @Override
        public int getItemCount() {
            return headers() + posts.size() + (endReached && !posts.isEmpty() ? 0 : 1);
        }

        @Override
        public int getItemViewType(int position) {
            if (position < headers()) {
                return position == 0 ? TYPE_STORIES : TYPE_COMPOSER;
            }
            return position < headers() + posts.size() ? TYPE_POST : TYPE_FOOTER;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return false;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            Context context = parent.getContext();
            View view;
            if (viewType == TYPE_STORIES) {
                // The room the stories are drawn over (see updateStoriesPosition).
                view = new View(context);
                view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                view.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(DialogStoriesCell.HEIGHT_IN_DP)));
            } else if (viewType == TYPE_COMPOSER) {
                view = composer(context);
            } else if (viewType == TYPE_POST) {
                view = new PostCell(context, cellDelegate);
                RecyclerView.LayoutParams params = new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                params.topMargin = AndroidUtilities.dp(8);
                view.setLayoutParams(params);
            } else {
                view = new FrameLayout(context);
                view.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            if (holder.getItemViewType() == TYPE_POST) {
                // A cell shown again for another post no longer plays what it played.
                List<MessageObject> post = posts.get(position - headers());
                if (holder.itemView == playingCell && (playing == null || post.get(0).getId() != playing.getId())) {
                    stopPlayer();
                }
                ((PostCell) holder.itemView).set(post);
                listView.post(PostsActivity.this::checkPlayer);
            } else if (holder.getItemViewType() == TYPE_FOOTER) {
                footer((FrameLayout) holder.itemView);
            }
        }

        /** Under the posts: loading, or what the feed is for while it has none. */
        private void footer(FrameLayout footer) {
            footer.removeAllViews();
            Context context = footer.getContext();
            if (query != null && query.isEmpty()) {
                return;
            }
            if (posts.isEmpty() && (!loaded || refreshing)) {
                // Placeholder cards, as Telegram shows while a list loads.
                FlickerLoadingView placeholder = new FlickerLoadingView(context);
                placeholder.setViewType(FlickerLoadingView.DIALOG_CELL_TYPE);
                placeholder.setIsSingleCell(false);
                footer.addView(placeholder, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 240, Gravity.TOP));
            } else if (posts.isEmpty()) {
                TextView empty = new TextView(context);
                empty.setText(LocaleController.getString(query != null ? R.string.PhogramSearchEmpty : R.string.PhogramFeedEmpty));
                empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
                empty.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
                empty.setGravity(Gravity.CENTER);
                footer.addView(empty, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 32, 48, 32, 48));
            } else {
                RadialProgressView progress = new RadialProgressView(context);
                progress.setSize(AndroidUtilities.dp(28));
                footer.addView(progress, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 0, 24, 0, 24));
            }
        }
    }
}
