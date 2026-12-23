package org.telegram.cogram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class ChatQueuesTest {

    @Test
    public void keepsAChatsOrder() throws InterruptedException {
        ChatQueues queues = new ChatQueues();
        List<Integer> ran = Collections.synchronizedList(new ArrayList<>());
        List<Integer> expected = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        for (int i = 0; i < 500; i++) {
            int number = i;
            expected.add(number);
            queues.execute("chat", () -> ran.add(number));
        }
        queues.execute("chat", done::countDown);
        await(done);
        assertEquals(expected, ran);
    }

    @Test
    public void aWaitingChatDoesNotHoldBackOthers() throws InterruptedException {
        ChatQueues queues = new ChatQueues();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch other = new CountDownLatch(1);
        CountDownLatch waited = new CountDownLatch(1);
        queues.execute("waits", () -> awaitQuietly(release));
        queues.execute("waits", waited::countDown);
        queues.execute("other", other::countDown);
        await(other);
        assertEquals("the waiting chat's next message must wait too", 1, waited.getCount());
        release.countDown();
        await(waited);
    }

    @Test
    public void stopDropsWhatWaitsItsTurn() throws InterruptedException {
        ChatQueues queues = new ChatQueues();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        List<String> ran = Collections.synchronizedList(new ArrayList<>());
        queues.execute("chat", () -> {
            running.countDown();
            awaitQuietly(release);
            ran.add("running");
            finished.countDown();
        });
        queues.execute("chat", () -> ran.add("waiting"));
        await(running);
        queues.stop();
        release.countDown();
        await(finished);
        queues.execute("chat", () -> ran.add("late"));
        // Nothing tells that a dropped message was dropped; a moment is enough for a wrong one to run.
        Thread.sleep(200);
        assertEquals(Collections.singletonList("running"), ran);
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue("did not run in time", latch.await(10, TimeUnit.SECONDS));
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
