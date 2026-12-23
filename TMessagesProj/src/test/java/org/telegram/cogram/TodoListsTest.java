package org.telegram.cogram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.telegram.tgnet.TLRPC;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class TodoListsTest {

    @Test
    public void readsTheListItWrites() {
        for (boolean append : new boolean[]{false, true}) {
            for (boolean complete : new boolean[]{false, true}) {
                TLRPC.TodoList todo = list("Shopping", "Milk", "خبز");
                todo.others_can_append = append;
                todo.others_can_complete = complete;
                TLRPC.TodoList read = TodoLists.parseList(TodoLists.listBody(todo));
                assertNotNull(read);
                assertEquals("Shopping", read.title.text);
                assertEquals(append, read.others_can_append);
                assertEquals(complete, read.others_can_complete);
                assertEquals(2, read.list.size());
                assertEquals(1, read.list.get(0).id);
                assertEquals("Milk", read.list.get(0).title.text);
                assertEquals("خبز", read.list.get(1).title.text);
            }
        }
    }

    @Test
    public void aTitleWithLinesCannotPassForTasks() {
        TLRPC.TodoList read = TodoLists.parseList(TodoLists.listBody(list("a\n☐ b\n[todo|ac|9]", "c\r\n☐ d")));
        assertNotNull(read);
        assertEquals("a ☐ b [todo|ac|9]", read.title.text);
        assertEquals(1, read.list.size());
        assertEquals("c ☐ d", read.list.get(0).title.text);
        assertFalse(read.others_can_append);
    }

    @Test
    public void cutsLongTitles() {
        TLRPC.TodoList read = TodoLists.parseList(TodoLists.listBody(list(TestText.repeat("a", 2000), "task")));
        assertNotNull(read);
        assertEquals(1024, read.title.text.length());
    }

    @Test
    public void takesAHundredTasksAndNoMore() {
        String[] tasks = new String[100];
        Arrays.fill(tasks, "task");
        assertNotNull(TodoLists.parseList(TodoLists.listBody(list("full", tasks))));
        tasks = new String[101];
        Arrays.fill(tasks, "task");
        assertNull(TodoLists.parseList(TodoLists.listBody(list("too many", tasks))));
    }

    @Test
    public void refusesListsThatDoNotAddUp() {
        assertNotNull(TodoLists.parseList("📋 L\n☐ a\n☐ b\n[todo||1,2]"));
        assertNull(TodoLists.parseList(null));
        assertNull(TodoLists.parseList("L\n☐ a\n[todo||1]"));
        assertNull("an id twice", TodoLists.parseList("📋 L\n☐ a\n☐ b\n[todo||1,1]"));
        assertNull("more ids than tasks", TodoLists.parseList("📋 L\n☐ a\n[todo||1,2]"));
        assertNull("more tasks than ids", TodoLists.parseList("📋 L\n☐ a\n☐ b\n[todo||1]"));
        assertNull("a line that is no task", TodoLists.parseList("📋 L\na\n[todo||1]"));
        assertNull("no task", TodoLists.parseList("📋 L\n[todo||1]"));
        assertNull("an unknown flag", TodoLists.parseList("📋 L\n☐ a\n[todo|x|1]"));
        assertNull("an id too long", TodoLists.parseList("📋 L\n☐ a\n[todo||1234567890]"));
        assertNull("a line after the mark", TodoLists.parseList("📋 L\n☐ a\n[todo||1]\n"));
    }

    @Test
    public void readsTheChangesItWrites() {
        TLRPC.TodoList todo = list("L", "a", "b", "c");
        TodoLists.Change change = TodoLists.parseChange(
                TodoLists.doneBody("id-1", todo, Arrays.asList(1, 3), Collections.singletonList(2)));
        assertNotNull(change);
        assertEquals("id-1", change.list);
        assertEquals(Arrays.asList(1, 3), change.done);
        assertEquals(Collections.singletonList(2), change.undone);
        assertTrue(change.added.isEmpty());

        List<TLRPC.TodoItem> added = list("", "new\nline", "other").list;
        change = TodoLists.parseChange(TodoLists.addedBody("id-1", added));
        assertNotNull(change);
        assertEquals(2, change.added.size());
        assertEquals("new line", change.added.get(0).title.text);
        assertEquals(2, change.added.get(1).id);
        assertEquals("other", change.added.get(1).title.text);
    }

    @Test
    public void writesNoEmptyChange() {
        assertNull(TodoLists.addedBody("id", Collections.emptyList()));
        assertNull(TodoLists.doneBody("id", list("L", "a"), Collections.singletonList(7), Collections.emptyList()));
    }

    @Test
    public void refusesDamagedChanges() {
        assertNull(TodoLists.parseChange(null));
        assertNull(TodoLists.parseChange("hello"));
        assertNull(TodoLists.parseChange("✅ a\n[todo:id|1]"));
        assertNull(TodoLists.parseChange("✅ a\n[todo:|+1]"));
        assertNull(TodoLists.parseChange("✅ a\n[todo:id|+1]\n"));
        assertNull("an added task without its line", TodoLists.parseChange("➕ a\n[todo:id|a1,a2]"));
    }

    @Test
    public void othersChangeOnlyWhatTheListAllows() {
        TLRPC.TodoList todo = list("L", "a");
        TodoLists.Change done = TodoLists.parseChange("✅ a\n[todo:id|+1]");
        TodoLists.Change added = TodoLists.parseChange("➕ b\n[todo:id|a2]");
        assertTrue(TodoLists.allows(todo, done, true));
        assertTrue(TodoLists.allows(todo, added, true));
        assertFalse(TodoLists.allows(todo, done, false));
        assertFalse(TodoLists.allows(todo, added, false));
        todo.others_can_complete = true;
        assertTrue(TodoLists.allows(todo, done, false));
        assertFalse(TodoLists.allows(todo, added, false));
        todo.others_can_append = true;
        assertTrue(TodoLists.allows(todo, added, false));
    }

    @Test
    public void foldsAllowedChangesOnly() {
        TodoLists.State state = new TodoLists.State(list("L", "a", "b"));
        TLRPC.Peer by = new TLRPC.TL_peerUser();
        state.apply(TodoLists.parseChange("✅ a\n[todo:id|+1]"), false, by, 5);
        assertTrue("not allowed", state.media().completions.isEmpty());
        assertEquals(0, state.media().flags & 1);

        state.apply(TodoLists.parseChange("✅ a\n✅ ?\n[todo:id|+1,+9]"), true, by, 10);
        TLRPC.TL_messageMediaToDo media = state.media();
        assertEquals("a task that does not exist is ignored", 1, media.completions.size());
        assertEquals(1, media.completions.get(0).id);
        assertEquals(10, media.completions.get(0).date);
        assertEquals(1, media.flags & 1);

        state.apply(TodoLists.parseChange("⬜ a\n[todo:id|-1]"), true, by, 11);
        assertTrue(state.media().completions.isEmpty());

        state.apply(TodoLists.parseChange("➕ again\n➕ new\n[todo:id|a1,a3]"), true, by, 12);
        media = state.media();
        assertEquals("an id in use is not taken again", 3, media.todo.list.size());
        assertEquals("a", media.todo.list.get(0).title.text);
        assertEquals("new", media.todo.list.get(2).title.text);
    }

    private static TLRPC.TodoList list(String title, String... tasks) {
        TLRPC.TodoList todo = new TLRPC.TodoList();
        todo.title = TestText.telegram(title);
        for (int i = 0; i < tasks.length; i++) {
            TLRPC.TodoItem item = new TLRPC.TodoItem();
            item.id = i + 1;
            item.title = TestText.telegram(tasks[i]);
            todo.list.add(item);
        }
        return todo;
    }
}
