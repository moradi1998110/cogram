package org.telegram.cogram;

import android.content.SharedPreferences;

import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What Telegram keeps on its server of the chat list: which chats are archived, pinned (and their order) and marked
 * unread. XMPP has nothing for them, so they stay on the phone, under the same keys as the notification settings.
 *
 * Without this store every chat list answer said none of these, and Telegram applies an answer over what it shows:
 * after the app unlocked, archived chats came back to the main list.
 */
final class ChatListStore {

    private static final String ARCHIVED = "archived";
    private static final String UNREAD = "unread";
    /** The pinned chats' keys, the top one first, joined by commas. */
    private static final String PINNED = "pinned";

    private final SharedPreferences preferences;

    ChatListStore(SharedPreferences preferences) {
        this.preferences = preferences;
    }

    /** Takes a change Telegram would send its server and answers it, or null for what others must still answer. */
    synchronized TLObject handle(TLObject request) {
        if (request instanceof TLRPC.TL_folders_editPeerFolders) {
            for (TLRPC.TL_inputFolderPeer folder : ((TLRPC.TL_folders_editPeerFolders) request).folder_peers) {
                String key = NotifySettingsStore.key(folder.peer);
                if (key != null) {
                    setArchived(key, folder.folder_id != 0);
                }
            }
            return new TLRPC.TL_updates();
        } else if (request instanceof TLRPC.TL_messages_toggleDialogPin) {
            TLRPC.TL_messages_toggleDialogPin toggle = (TLRPC.TL_messages_toggleDialogPin) request;
            String key = key(toggle.peer);
            if (key != null) {
                setPinned(key, toggle.pinned);
            }
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TLRPC.TL_messages_reorderPinnedDialogs) {
            TLRPC.TL_messages_reorderPinnedDialogs reorder = (TLRPC.TL_messages_reorderPinnedDialogs) request;
            ArrayList<String> order = new ArrayList<>();
            for (TLRPC.InputDialogPeer peer : reorder.order) {
                String key = key(peer);
                if (key != null) {
                    order.add(key);
                }
            }
            // The order is one folder's: the other folder's pins stay as they are.
            Set<String> archived = set(ARCHIVED);
            for (String key : pinned()) {
                if (!order.contains(key) && (archived.contains(key) ? 1 : 0) != reorder.folder_id) {
                    order.add(key);
                }
            }
            savePinned(order);
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TLRPC.TL_messages_markDialogUnread) {
            TLRPC.TL_messages_markDialogUnread mark = (TLRPC.TL_messages_markDialogUnread) request;
            String key = key(mark.peer);
            if (key != null) {
                change(UNREAD, key, mark.unread);
            }
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TLRPC.TL_messages_readHistory) {
            // Telegram clears the unread mark itself as a chat is read, and tells its server only that it was read.
            read(NotifySettingsStore.key(((TLRPC.TL_messages_readHistory) request).peer));
        } else if (request instanceof TLRPC.TL_channels_readHistory) {
            read(key(((TLRPC.TL_channels_readHistory) request).channel));
        } else if (request instanceof TLRPC.TL_messages_deleteHistory && !((TLRPC.TL_messages_deleteHistory) request).just_clear) {
            forget(NotifySettingsStore.key(((TLRPC.TL_messages_deleteHistory) request).peer));
        } else if (request instanceof TLRPC.TL_channels_leaveChannel) {
            forget(key(((TLRPC.TL_channels_leaveChannel) request).channel));
        } else if (request instanceof TLRPC.TL_channels_deleteChannel) {
            forget(key(((TLRPC.TL_channels_deleteChannel) request).channel));
        }
        return null;
    }

    /** Puts what is kept into an answer that carries chats, as Telegram's server does. */
    void fill(TLObject response) {
        if (response instanceof TLRPC.messages_Dialogs) {
            fill(((TLRPC.messages_Dialogs) response).dialogs);
        } else if (response instanceof TLRPC.TL_messages_peerDialogs) {
            fill(((TLRPC.TL_messages_peerDialogs) response).dialogs);
        }
    }

    private synchronized void fill(List<TLRPC.Dialog> dialogs) {
        Set<String> archived = set(ARCHIVED);
        Set<String> unread = set(UNREAD);
        List<String> pinned = pinned();
        for (TLRPC.Dialog dialog : dialogs) {
            String key = key(dialog.peer);
            if (key == null) {
                continue;
            }
            if (archived.contains(key)) {
                dialog.folder_id = 1;
                dialog.flags |= TLObject.FLAG_4;
            }
            int place = pinned.indexOf(key);
            if (place >= 0) {
                dialog.pinned = true;
                // Telegram shows the higher number first.
                dialog.pinnedNum = pinned.size() - place;
                dialog.flags |= TLObject.FLAG_2;
            }
            if (unread.contains(key)) {
                dialog.unread_mark = true;
                dialog.flags |= TLObject.FLAG_3;
            }
        }
    }

    /** The pinned ones of these chats in a folder, the top one first. */
    synchronized List<TLRPC.Dialog> pinned(List<TLRPC.Dialog> dialogs, int folderId) {
        Map<String, TLRPC.Dialog> byKey = new HashMap<>();
        for (TLRPC.Dialog dialog : dialogs) {
            byKey.put(key(dialog.peer), dialog);
        }
        Set<String> archived = set(ARCHIVED);
        ArrayList<TLRPC.Dialog> result = new ArrayList<>();
        for (String key : pinned()) {
            TLRPC.Dialog dialog = byKey.get(key);
            if (dialog != null && (archived.contains(key) ? 1 : 0) == folderId) {
                result.add(dialog);
            }
        }
        return result;
    }

    synchronized boolean hasPins() {
        return !pinned().isEmpty();
    }

    private void read(String key) {
        if (key != null) {
            change(UNREAD, key, false);
        }
    }

    /** A chat deleted or left starts in the main list should it come back, as with Telegram's server. */
    private void forget(String key) {
        if (key != null) {
            change(ARCHIVED, key, false);
            change(UNREAD, key, false);
            setPinned(key, false);
        }
    }

    /** Moving a chat into or out of the archive unpins it, as Telegram's screens do. */
    private void setArchived(String key, boolean archived) {
        if (set(ARCHIVED).contains(key) != archived) {
            setPinned(key, false);
            change(ARCHIVED, key, archived);
        }
    }

    private void setPinned(String key, boolean pin) {
        List<String> pinned = pinned();
        if (pin == pinned.contains(key)) {
            return;
        }
        if (pin) {
            pinned.add(0, key);
        } else {
            pinned.remove(key);
        }
        savePinned(pinned);
    }

    private List<String> pinned() {
        String stored = preferences.getString(PINNED, "");
        return stored == null || stored.isEmpty() ? new ArrayList<>() : new ArrayList<>(Arrays.asList(stored.split(",")));
    }

    private void savePinned(List<String> pinned) {
        preferences.edit().putString(PINNED, String.join(",", pinned)).apply();
    }

    /** A copy: what the preferences hand out must not be changed. */
    private Set<String> set(String name) {
        Set<String> stored = preferences.getStringSet(name, null);
        return stored == null ? new HashSet<>() : new HashSet<>(stored);
    }

    private void change(String name, String key, boolean member) {
        Set<String> members = set(name);
        if (member ? members.add(key) : members.remove(key)) {
            preferences.edit().putStringSet(name, members).apply();
        }
    }

    private static String key(TLRPC.InputDialogPeer peer) {
        return peer instanceof TLRPC.TL_inputDialogPeer ? NotifySettingsStore.key(((TLRPC.TL_inputDialogPeer) peer).peer) : null;
    }

    private static String key(TLRPC.InputChannel channel) {
        return channel == null || channel.channel_id == 0 ? null : NotifySettingsStore.chatKey(channel.channel_id);
    }

    private static String key(TLRPC.Peer peer) {
        if (peer == null) {
            return null;
        }
        long chat = peer.channel_id != 0 ? peer.channel_id : peer.chat_id;
        return chat != 0 ? NotifySettingsStore.chatKey(chat) : NotifySettingsStore.userKey(peer.user_id);
    }
}
