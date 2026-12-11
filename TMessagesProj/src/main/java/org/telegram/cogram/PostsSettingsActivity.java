package org.telegram.cogram;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.UserCell;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.ProfileActivity;

import java.util.ArrayList;
import java.util.List;

/**
 * The Posts settings, as Telegram's settings pages are: whether our account is private, whether contacts are followed
 * at once, and the lists of follow requests, followers and people we follow, each its own page of this class. Every
 * change goes to the gateway as Telegram's request for our posts channel (see XmppBackend), and only what works there
 * is offered.
 */
public class PostsSettingsActivity extends BaseFragment {

    private static final int SETTINGS = 0;
    private static final int REQUESTS = 1;
    private static final int FOLLOWERS = 2;
    private static final int FOLLOWING = 3;
    private static final int PAGE = 200;

    private static final int TYPE_CHECK = 0;
    private static final int TYPE_INFO = 1;
    private static final int TYPE_TEXT = 2;
    private static final int TYPE_SHADOW = 3;
    private static final int TYPE_USER = 4;

    private final int page;
    private RecyclerListView listView;
    private final ArrayList<TLRPC.User> people = new ArrayList<>();
    private boolean loaded;
    private boolean privateAccount;
    private int followersCount;
    private int requestsCount;

    public PostsSettingsActivity() {
        this(SETTINGS);
    }

    private PostsSettingsActivity(int page) {
        this.page = page;
    }

    private long ownChannel() {
        return Posts.channelOf(getUserConfig().getClientUserId());
    }

    /** A posts channel as a request names it; the gateway knows it by its id alone. */
    private static TLRPC.TL_inputChannel inputChannel(long channelId) {
        TLRPC.TL_inputChannel channel = new TLRPC.TL_inputChannel();
        channel.channel_id = channelId;
        channel.access_hash = channelId;
        return channel;
    }

    private static TLRPC.TL_inputPeerChannel inputPeer(long channelId) {
        TLRPC.TL_inputPeerChannel peer = new TLRPC.TL_inputPeerChannel();
        peer.channel_id = channelId;
        peer.access_hash = channelId;
        return peer;
    }

    private static SharedPreferences settings() {
        return ApplicationLoader.applicationContext.getSharedPreferences(Posts.SETTINGS, Context.MODE_PRIVATE);
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(LocaleController.getString(page == REQUESTS ? R.string.PhogramFollowRequests : page == FOLLOWERS
                ? R.string.PhogramFollowers : page == FOLLOWING ? R.string.PhogramFollowing : R.string.PhogramPostsSettings));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });
        FrameLayout frame = new FrameLayout(context);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(false);
        listView.setAdapter(new Adapter());
        listView.setOnItemClickListener(this::onClick);
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        fragmentView = frame;
        return frame;
    }

    @Override
    public void onResume() {
        super.onResume();
        load();
    }

    /** Fetches what this page shows, as the server says now. */
    private void load() {
        TLObject request;
        if (page == SETTINGS) {
            TLRPC.TL_channels_getFullChannel full = new TLRPC.TL_channels_getFullChannel();
            full.channel = inputChannel(ownChannel());
            request = full;
        } else if (page == FOLLOWING) {
            TLRPC.TL_channels_getParticipants participants = new TLRPC.TL_channels_getParticipants();
            participants.channel = inputChannel(Posts.FEED_ID);
            participants.filter = new TLRPC.TL_channelParticipantsRecent();
            participants.limit = PAGE;
            request = participants;
        } else {
            TLRPC.TL_messages_getChatInviteImporters importers = new TLRPC.TL_messages_getChatInviteImporters();
            importers.peer = inputPeer(ownChannel());
            importers.requested = page == REQUESTS;
            importers.offset_user = new TLRPC.TL_inputUserEmpty();
            importers.limit = PAGE;
            request = importers;
        }
        getConnectionsManager().sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> show(response)));
    }

    private void show(TLObject response) {
        if (response instanceof TLRPC.TL_messages_chatFull) {
            TLRPC.TL_messages_chatFull full = (TLRPC.TL_messages_chatFull) response;
            getMessagesController().putChats(full.chats, false);
            TLRPC.Chat own = getMessagesController().getChat(ownChannel());
            privateAccount = own != null && own.join_request;
            followersCount = full.full_chat.participants_count;
            requestsCount = full.full_chat.requests_pending;
        } else if (response instanceof TLRPC.TL_messages_chatInviteImporters) {
            people.clear();
            people.addAll(((TLRPC.TL_messages_chatInviteImporters) response).users);
        } else if (response instanceof TLRPC.TL_channels_channelParticipants) {
            people.clear();
            people.addAll(((TLRPC.TL_channels_channelParticipants) response).users);
        } else {
            return;
        }
        getMessagesController().putUsers(people, false);
        loaded = true;
        if (listView != null && listView.getAdapter() != null) {
            listView.getAdapter().notifyDataSetChanged();
        }
    }

    // The settings page's rows; a list page has its people, or one line that there is no one.
    private static final int ROW_PRIVATE = 0;
    private static final int ROW_PRIVATE_INFO = 1;
    private static final int ROW_CONTACTS = 2;
    private static final int ROW_CONTACTS_INFO = 3;
    private static final int ROW_REQUESTS = 4;
    private static final int ROW_FOLLOWERS = 5;
    private static final int ROW_FOLLOWING = 6;
    private static final int ROW_END = 7;

    private void onClick(View view, int position) {
        if (page != SETTINGS) {
            if (position < people.size()) {
                showOptions(view, people.get(position));
            }
        } else if (position == ROW_PRIVATE) {
            setPrivate(!privateAccount);
        } else if (position == ROW_CONTACTS) {
            boolean enabled = !settings().getBoolean(Posts.AUTO_FOLLOW, true);
            settings().edit().putBoolean(Posts.AUTO_FOLLOW, enabled).apply();
            ((TextCheckCell) view).setChecked(enabled);
        } else if (position == ROW_REQUESTS) {
            presentFragment(new PostsSettingsActivity(REQUESTS));
        } else if (position == ROW_FOLLOWERS) {
            presentFragment(new PostsSettingsActivity(FOLLOWERS));
        } else if (position == ROW_FOLLOWING) {
            presentFragment(new PostsSettingsActivity(FOLLOWING));
        }
    }

    private void setPrivate(boolean enabled) {
        TLRPC.TL_channels_toggleJoinRequest request = new TLRPC.TL_channels_toggleJoinRequest();
        request.channel = inputChannel(ownChannel());
        request.enabled = enabled;
        send(request, this::load);
    }

    /** What may be done with someone on a list page: as for a request, a follower, or someone we follow. */
    private void showOptions(View anchor, TLRPC.User user) {
        ItemOptions options = ItemOptions.makeOptions(this, anchor);
        if (page == REQUESTS) {
            options.add(R.drawable.msg_select, LocaleController.getString(R.string.PhogramApproveFollow), () -> answer(user, true));
            options.add(R.drawable.msg_cancel, LocaleController.getString(R.string.PhogramDeclineFollow), true, () -> answer(user, false));
        }
        options.add(R.drawable.msg_openprofile, LocaleController.getString(R.string.PhogramViewProfile), () -> {
            Bundle args = new Bundle();
            args.putLong("user_id", user.id);
            presentFragment(new ProfileActivity(args));
        });
        if (page == FOLLOWERS) {
            options.add(R.drawable.msg_remove, LocaleController.getString(R.string.PhogramRemoveFollower), true, () -> {
                TLRPC.TL_channels_editBanned request = new TLRPC.TL_channels_editBanned();
                request.channel = inputChannel(ownChannel());
                request.participant = getMessagesController().getInputPeer(user.id);
                request.banned_rights = new TLRPC.TL_chatBannedRights();
                request.banned_rights.view_messages = true;
                send(request, () -> drop(user));
            });
        } else if (page == FOLLOWING) {
            options.add(R.drawable.msg_leave, LocaleController.getString(R.string.PhogramUnfollow), true, () -> {
                TLRPC.TL_channels_leaveChannel request = new TLRPC.TL_channels_leaveChannel();
                request.channel = inputChannel(Posts.channelOf(user.id));
                send(request, () -> drop(user));
            });
        }
        options.show();
    }

    private void answer(TLRPC.User user, boolean approved) {
        TLRPC.TL_messages_hideChatJoinRequest request = new TLRPC.TL_messages_hideChatJoinRequest();
        request.peer = inputPeer(ownChannel());
        request.user_id = getMessagesController().getInputUser(user);
        request.approved = approved;
        send(request, () -> drop(user));
    }

    /** Sends a change, applies the gateway's answer and runs done once it took it. */
    private void send(TLObject request, Runnable done) {
        getConnectionsManager().sendRequest(request, (response, error) -> {
            if (response instanceof TLRPC.Updates) {
                getMessagesController().processUpdates((TLRPC.Updates) response, false);
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (error == null) {
                    done.run();
                } else {
                    CogramGateway.showPostBulletin(R.string.PhogramSettingNotSaved);
                }
            });
        });
    }

    private void drop(TLRPC.User user) {
        int at = people.indexOf(user);
        if (at >= 0) {
            people.remove(at);
            listView.getAdapter().notifyDataSetChanged();
        }
    }

    private final class Adapter extends RecyclerListView.SelectionAdapter {

        @Override
        public int getItemCount() {
            if (page == SETTINGS) {
                return loaded ? ROW_END + 1 : 0;
            }
            return loaded ? Math.max(1, people.size()) : 0;
        }

        @Override
        public int getItemViewType(int position) {
            if (page != SETTINGS) {
                return people.isEmpty() ? TYPE_INFO : TYPE_USER;
            }
            switch (position) {
                case ROW_PRIVATE:
                case ROW_CONTACTS:
                    return TYPE_CHECK;
                case ROW_PRIVATE_INFO:
                case ROW_CONTACTS_INFO:
                    return TYPE_INFO;
                case ROW_END:
                    return TYPE_SHADOW;
                default:
                    return TYPE_TEXT;
            }
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int type = holder.getItemViewType();
            return type == TYPE_CHECK || type == TYPE_TEXT || type == TYPE_USER;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            Context context = parent.getContext();
            View view;
            if (viewType == TYPE_CHECK) {
                view = new TextCheckCell(context);
            } else if (viewType == TYPE_TEXT) {
                view = new TextCell(context);
            } else if (viewType == TYPE_USER) {
                view = new UserCell(context, 6, 0, false);
            } else if (viewType == TYPE_SHADOW) {
                view = new ShadowSectionCell(context);
            } else {
                view = new TextInfoPrivacyCell(context);
            }
            if (viewType == TYPE_CHECK || viewType == TYPE_TEXT || viewType == TYPE_USER) {
                view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            View view = holder.itemView;
            if (page != SETTINGS) {
                if (view instanceof UserCell) {
                    ((UserCell) view).setData(people.get(position), null, null, 0, position < people.size() - 1);
                } else {
                    ((TextInfoPrivacyCell) view).setText(LocaleController.getString(R.string.PhogramNoOneYet));
                }
                return;
            }
            switch (position) {
                case ROW_PRIVATE:
                    ((TextCheckCell) view).setTextAndCheck(LocaleController.getString(R.string.PhogramPrivateAccount), privateAccount, false);
                    break;
                case ROW_PRIVATE_INFO:
                    ((TextInfoPrivacyCell) view).setText(LocaleController.getString(R.string.PhogramPrivateAccountInfo));
                    break;
                case ROW_CONTACTS:
                    ((TextCheckCell) view).setTextAndCheck(LocaleController.getString(R.string.PhogramFollowContacts),
                            settings().getBoolean(Posts.AUTO_FOLLOW, true), false);
                    break;
                case ROW_CONTACTS_INFO:
                    ((TextInfoPrivacyCell) view).setText(LocaleController.getString(R.string.PhogramFollowContactsInfo));
                    break;
                case ROW_REQUESTS:
                    ((TextCell) view).setTextAndValue(LocaleController.getString(R.string.PhogramFollowRequests),
                            requestsCount > 0 ? String.valueOf(requestsCount) : "", true);
                    break;
                case ROW_FOLLOWERS:
                    ((TextCell) view).setTextAndValue(LocaleController.getString(R.string.PhogramFollowers),
                            String.valueOf(followersCount), true);
                    break;
                case ROW_FOLLOWING:
                    ((TextCell) view).setTextAndValue(LocaleController.getString(R.string.PhogramFollowing), "", false);
                    break;
            }
        }
    }
}
