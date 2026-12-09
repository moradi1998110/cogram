package org.telegram.cogram;

import android.content.Context;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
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

        FrameLayout content = new FrameLayout(context);
        content.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));

        storiesCell = new DialogStoriesCell(context, this, currentAccount, DialogStoriesCell.TYPE_DIALOGS);
        content.addView(storiesCell, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, DialogStoriesCell.HEIGHT_IN_DP, Gravity.TOP));

        // The feed of posts goes here (2b); until then the page says where posts will be.
        TextView empty = new TextView(context);
        empty.setText(LocaleController.getString(R.string.PhogramPostsEmpty));
        empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        empty.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        empty.setGravity(Gravity.CENTER);
        int bottom = hasMainTabs ? DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS : 0;
        content.addView(empty, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL,
                24, DialogStoriesCell.HEIGHT_IN_DP, 24, bottom));

        fragmentView = content;
        updateStories(false);
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        updateStories(false);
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
