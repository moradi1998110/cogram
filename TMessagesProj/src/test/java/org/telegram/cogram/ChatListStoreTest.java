package org.telegram.cogram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;

import org.junit.Test;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class ChatListStoreTest {

    private final Map<String, Object> stored = new HashMap<>();
    private final ChatListStore store = new ChatListStore(preferences(stored));

    @Test
    public void anArchivedChatStaysArchivedInEveryAnswer() {
        archive(1, 1);
        assertEquals(1, filled(1).folder_id);
        assertEquals(0, filled(2).folder_id);
        // Kept, not only held in memory: the app may have been restarted since.
        assertEquals(1, filled(new ChatListStore(preferences(stored)), 1).folder_id);
        archive(1, 0);
        assertEquals(0, filled(1).folder_id);
    }

    @Test
    public void pinsKeepTheirOrderTheNewestFirst() {
        pin(1, true);
        pin(2, true);
        assertTrue(filled(2).pinnedNum > filled(1).pinnedNum);
        assertEquals(List.of(2L, 1L), pinned(0));

        TLRPC.TL_messages_reorderPinnedDialogs reorder = new TLRPC.TL_messages_reorderPinnedDialogs();
        reorder.order.add(dialogPeer(1));
        reorder.order.add(dialogPeer(2));
        store.handle(reorder);
        assertEquals(List.of(1L, 2L), pinned(0));

        pin(1, false);
        assertFalse(filled(1).pinned);
        assertEquals(List.of(2L), pinned(0));
    }

    @Test
    public void archivingUnpinsAndEachFolderHasItsOwnPins() {
        pin(1, true);
        pin(2, true);
        archive(2, 1);
        assertFalse(filled(2).pinned);
        pin(2, true);
        assertEquals(List.of(1L), pinned(0));
        assertEquals(List.of(2L), pinned(1));

        // Ordering one folder leaves the other's pins.
        TLRPC.TL_messages_reorderPinnedDialogs reorder = new TLRPC.TL_messages_reorderPinnedDialogs();
        reorder.order.add(dialogPeer(1));
        store.handle(reorder);
        assertEquals(List.of(2L), pinned(1));
    }

    @Test
    public void aChatMarkedUnreadStaysSoUntilRead() {
        mark(3, true);
        assertTrue(filled(3).unread_mark);
        mark(3, false);
        assertFalse(filled(3).unread_mark);
    }

    @Test
    public void readingAChatClearsItsUnreadMark() {
        mark(3, true);
        TLRPC.TL_messages_readHistory read = new TLRPC.TL_messages_readHistory();
        read.peer = inputPeer(3);
        // Left for the engine to answer.
        assertNull(store.handle(read));
        assertFalse(filled(3).unread_mark);
    }

    @Test
    public void aDeletedChatIsForgotten() {
        archive(1, 1);
        pin(1, true);
        TLRPC.TL_messages_deleteHistory delete = new TLRPC.TL_messages_deleteHistory();
        delete.peer = inputPeer(1);
        delete.just_clear = true;
        store.handle(delete);
        assertEquals(1, filled(1).folder_id);
        delete.just_clear = false;
        store.handle(delete);
        assertEquals(0, filled(1).folder_id);
        assertFalse(filled(1).pinned);
    }

    private void archive(long user, int folder) {
        TLRPC.TL_folders_editPeerFolders edit = new TLRPC.TL_folders_editPeerFolders();
        TLRPC.TL_inputFolderPeer peer = new TLRPC.TL_inputFolderPeer();
        peer.peer = inputPeer(user);
        peer.folder_id = folder;
        edit.folder_peers.add(peer);
        store.handle(edit);
    }

    private void pin(long user, boolean pin) {
        TLRPC.TL_messages_toggleDialogPin toggle = new TLRPC.TL_messages_toggleDialogPin();
        toggle.peer = dialogPeer(user);
        toggle.pinned = pin;
        store.handle(toggle);
    }

    private void mark(long user, boolean unread) {
        TLRPC.TL_messages_markDialogUnread mark = new TLRPC.TL_messages_markDialogUnread();
        mark.peer = dialogPeer(user);
        mark.unread = unread;
        store.handle(mark);
    }

    private static TLRPC.InputPeer inputPeer(long user) {
        TLRPC.TL_inputPeerUser peer = new TLRPC.TL_inputPeerUser();
        peer.user_id = user;
        return peer;
    }

    private static TLRPC.TL_inputDialogPeer dialogPeer(long user) {
        TLRPC.TL_inputDialogPeer peer = new TLRPC.TL_inputDialogPeer();
        peer.peer = inputPeer(user);
        return peer;
    }

    private static TLRPC.TL_dialog dialog(long user) {
        TLRPC.TL_dialog dialog = new TLRPC.TL_dialog();
        dialog.peer = new TLRPC.TL_peerUser();
        dialog.peer.user_id = user;
        return dialog;
    }

    private TLRPC.Dialog filled(long user) {
        return filled(store, user);
    }

    private static TLRPC.Dialog filled(ChatListStore store, long user) {
        TLRPC.TL_messages_dialogs answer = new TLRPC.TL_messages_dialogs();
        answer.dialogs.add(dialog(user));
        store.fill(answer);
        return answer.dialogs.get(0);
    }

    private List<Long> pinned(int folder) {
        ArrayList<TLRPC.Dialog> all = new ArrayList<>();
        all.add(dialog(1));
        all.add(dialog(2));
        ArrayList<Long> users = new ArrayList<>();
        for (TLRPC.Dialog dialog : store.pinned(all, folder)) {
            users.add(dialog.peer.user_id);
        }
        return users;
    }

    /** Settings in memory, with the few calls the store makes. */
    @SuppressWarnings("unchecked")
    private static SharedPreferences preferences(Map<String, Object> values) {
        Object[] editor = new Object[1];
        editor[0] = java.lang.reflect.Proxy.newProxyInstance(ChatListStoreTest.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class}, (proxy, method, args) -> {
                    if (method.getName().startsWith("put")) {
                        values.put((String) args[0], args[1] instanceof Set ? new java.util.HashSet<>((Set<String>) args[1]) : args[1]);
                        return proxy;
                    }
                    return null;
                });
        return (SharedPreferences) java.lang.reflect.Proxy.newProxyInstance(ChatListStoreTest.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> {
                    if (method.getName().equals("edit")) {
                        return editor[0];
                    }
                    Object value = values.get((String) args[0]);
                    return value != null ? value : args[1];
                });
    }
}
