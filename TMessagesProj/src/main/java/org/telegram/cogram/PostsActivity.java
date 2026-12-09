package org.telegram.cogram;

import android.content.Context;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.ChatActivityContainer;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.MainTabsActivity;
import org.telegram.ui.Stories.DialogStoriesCell;

/**
 * Phogram's Posts tab: the stories of our contacts at the top, as Telegram shows them over the chats, and the posts of
 * the people we follow under them (see {@link Posts}).
 */
public class PostsActivity extends BaseFragment implements MainTabsActivity.TabFragmentDelegate, NotificationCenter.NotificationCenterDelegate {

    private boolean hasMainTabs;
    private DialogStoriesCell storiesCell;
    private ChatActivityContainer feed;

    public PostsActivity(Bundle args) {
        super(args);
    }

    @Override
    public boolean onFragmentCreate() {
        if (arguments != null) {
            hasMainTabs = arguments.getBoolean("hasMainTabs", false);
        }
        getNotificationCenter().addObserver(this, NotificationCenter.storiesUpdated);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        getNotificationCenter().removeObserver(this, NotificationCenter.storiesUpdated);
        if (feed != null) {
            feed.chatActivity.onFragmentDestroy();
        }
        super.onFragmentDestroy();
    }

    @Override
    public View createView(Context context) {
        actionBar.setTitle(LocaleController.getString(R.string.PhogramPostsTab));
        actionBar.setAllowOverlayTitle(true);
        if (!hasMainTabs) {
            actionBar.setBackButtonImage(R.drawable.ic_ab_back);
            actionBar.setActionBarMenuOnItemClick(new org.telegram.ui.ActionBar.ActionBar.ActionBarMenuOnItemClick() {
                @Override
                public void onItemClick(int id) {
                    if (id == -1) {
                        finishFragment();
                    }
                }
            });
        }

        // From the top: the title, the stories, then the feed down to the tabs.
        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        actionBar.setAddToContainer(false);
        content.addView(actionBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        storiesCell = new DialogStoriesCell(context, this, currentAccount, DialogStoriesCell.TYPE_DIALOGS);
        content.addView(storiesCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, DialogStoriesCell.HEIGHT_IN_DP));

        // The feed under the stories: Telegram's own channel screen, for a channel the gateway answers (see Posts).
        getMessagesController().putChat(Posts.feedChat(), false);
        Bundle args = new Bundle();
        args.putLong("chat_id", Posts.FEED_ID);
        feed = new ChatActivityContainer(context, getParentLayout(), args);
        int bottom = hasMainTabs ? DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS : 0;
        content.addView(feed, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f, 0, 0, 0, bottom));

        fragmentView = content;
        updateStories(false);
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        updateStories(false);
        if (feed != null) {
            feed.onResume();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (feed != null) {
            feed.onPause();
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
        }
    }

    @Override
    public void onParentScrollToTop() {
    }
}
