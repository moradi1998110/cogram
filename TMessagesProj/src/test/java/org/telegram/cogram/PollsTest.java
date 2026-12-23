package org.telegram.cogram;

import static org.junit.Assert.assertArrayEquals;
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

public class PollsTest {

    /** Seconds. */
    private static final int NOW = 1_800_000_000;
    private static final long AUTHOR = 1;
    private static final long SELF = 2;
    private static final long OTHER = 3;
    private static final List<Integer> NONE = Collections.emptyList();

    @Test
    public void readsThePollItWrites() {
        Polls.Definition read = Polls.parse(
                Polls.pollBody(poll("Lunch?", "Pizza", "حساء"), NONE, null, " two\nlines ", NOW));
        assertNotNull(read);
        assertEquals("Lunch?", read.question);
        assertEquals(Arrays.asList("Pizza", "حساء"), read.answers);
        assertEquals("two\nlines", read.description);
        assertFalse(read.publicVoters || read.multiple || read.quiz || read.votesFinal || read.hideResults || read.shuffle);
        assertEquals(0, read.closeDate);
    }

    @Test
    public void keepsEachFlagApart() {
        for (int flag = 0; flag < 5; flag++) {
            TLRPC.TL_poll poll = poll("Q", "a", "b");
            poll.public_voters = flag == 0;
            poll.multiple_choice = flag == 1;
            poll.revoting_disabled = flag == 2;
            poll.hide_results_until_close = flag == 3;
            poll.shuffle_answers = flag == 4;
            Polls.Definition read = readBack(poll);
            assertEquals(flag == 0, read.publicVoters);
            assertEquals(flag == 1, read.multiple);
            assertEquals(flag == 2, read.votesFinal);
            assertEquals(flag == 3, read.hideResults);
            assertEquals(flag == 4, read.shuffle);
        }
    }

    @Test
    public void readsAQuiz() {
        TLRPC.TL_poll poll = poll("Q", "a", "b", "c");
        poll.quiz = true;
        String solution = "لأن] |ذلك\nصحيح";
        Polls.Definition read = Polls.parse(Polls.pollBody(poll, Collections.singletonList(2), solution, null, NOW));
        assertNotNull(read);
        assertTrue(read.quiz);
        assertEquals(Collections.singletonList(2), read.correct);
        assertEquals(solution, read.solution);

        assertNull("no right answer", Polls.pollBody(poll, NONE, null, null, NOW));
        assertNull("one it does not have", Polls.pollBody(poll, Collections.singletonList(3), null, null, NOW));
        assertNull("several where one is allowed", Polls.pollBody(poll, Arrays.asList(0, 1), null, null, NOW));
        poll.multiple_choice = true;
        assertNotNull(Polls.parse(Polls.pollBody(poll, Arrays.asList(0, 1), null, null, NOW)));
        assertNull("one twice", Polls.pollBody(poll, Arrays.asList(1, 1), null, null, NOW));
    }

    @Test
    public void takesTwoToTwelveAnswers() {
        assertNull(body(poll("Q", "a")));
        assertNotNull(readBack(poll("Q", "a", "b")));
        String[] answers = new String[12];
        Arrays.fill(answers, "a");
        assertEquals(12, readBack(poll("Q", answers)).answers.size());
        answers = new String[13];
        Arrays.fill(answers, "a");
        assertNull(body(poll("Q", answers)));
        assertNull("an empty question", body(poll(" \n ", "a", "b")));
        assertNull("an empty answer", body(poll("Q", "a", " ")));
    }

    @Test
    public void closesInTheFutureOnly() {
        TLRPC.TL_poll poll = poll("Q", "a", "b");
        poll.close_date = NOW;
        assertNull(body(poll));
        poll.close_date = NOW + 1;
        assertEquals(NOW + 1, readBack(poll).closeDate);
        poll.close_date = 0;
        poll.close_period = 60;
        assertEquals(NOW + 60, readBack(poll).closeDate);
        assertEquals(60, readBack(poll).closePeriod);
        assertNull("past what a date holds", Polls.pollBody(poll, NONE, null, null, Integer.MAX_VALUE - 10));
    }

    @Test
    public void textThatLooksLikeAMarkStaysText() {
        String mark = "[poll|q|2|0|0|0|]";
        Polls.Definition read = Polls.parse(Polls.pollBody(
                poll("a\n1. b\n" + mark, "x\n[poll:id|c]", "y"), NONE, null, mark, NOW));
        assertNotNull(read);
        assertEquals("a 1. b " + mark, read.question);
        assertEquals("x [poll:id|c]", read.answers.get(0));
        assertEquals(mark, read.description);
        assertFalse(read.quiz);
    }

    @Test
    public void refusesPollsThatDoNotAddUp() {
        assertNotNull(Polls.parse("📊 Q\n1. a\n2. b\n[poll||2|0|0||]"));
        assertNull(Polls.parse(null));
        assertNull(Polls.parse("Q\n1. a\n2. b\n[poll||2|0|0||]"));
        assertNull("too few answers", Polls.parse("📊 Q\n1. a\n[poll||1|0|0||]"));
        assertNull("fewer than counted", Polls.parse("📊 Q\n1. a\n2. b\n[poll||3|0|0||]"));
        assertNull("numbered wrong", Polls.parse("📊 Q\n1. a\n3. b\n[poll||2|0|0||]"));
        assertNull("a right answer it does not have", Polls.parse("📊 Q\n1. a\n2. b\n[poll|q|2|0|0|2|]"));
        assertNull("a right answer twice", Polls.parse("📊 Q\n1. a\n2. b\n[poll|qm|2|0|0|1,1|]"));
        assertNull("a quiz without a right answer", Polls.parse("📊 Q\n1. a\n2. b\n[poll|q|2|0|0||]"));
        assertNull("a right answer without a quiz", Polls.parse("📊 Q\n1. a\n2. b\n[poll||2|0|0|1|]"));
        assertNull("half a byte", Polls.parse("📊 Q\n1. a\n2. b\n[poll|q|2|0|0|1|abc]"));
        assertNull("a date too late", Polls.parse("📊 Q\n1. a\n2. b\n[poll||2|2147483648|0||]"));
        assertNull("a line after the mark", Polls.parse("📊 Q\n1. a\n2. b\n[poll||2|0|0||]\n"));
    }

    @Test
    public void readsTheChangesItWrites() {
        Polls.Definition poll = definition("m");
        Polls.Change vote = Polls.parseChange(Polls.voteBody("id-1", poll, new int[]{0, 2}));
        assertNotNull(vote);
        assertEquals("id-1", vote.poll);
        assertEquals(Polls.Change.VOTE, vote.kind);
        assertArrayEquals(new int[]{0, 2}, vote.values);

        Polls.Change takenBack = Polls.parseChange(Polls.voteBody("id-1", poll, new int[0]));
        assertNotNull(takenBack);
        assertEquals(0, takenBack.values.length);

        Polls.Change close = Polls.parseChange(Polls.closeBody("id-1", poll));
        assertNotNull(close);
        assertEquals(Polls.Change.CLOSE, close.kind);

        Polls.Change tally = Polls.parseChange(Polls.tallyBody("id-1", poll, new int[]{3, 0, 1}, 4));
        assertNotNull(tally);
        assertEquals(Polls.Change.TALLY, tally.kind);
        assertArrayEquals(new int[]{3, 0, 1}, tally.values);
        assertEquals(4, tally.voters);
    }

    @Test
    public void refusesDamagedChanges() {
        assertNull(Polls.parseChange(null));
        assertNull(Polls.parseChange("hello"));
        assertNull(Polls.parseChange("[poll:id|v|x]"));
        assertNull(Polls.parseChange("[poll:id|v|0]\n"));
        assertNull(Polls.parseChange("[poll:|c]"));
        assertNull(Polls.parseChange("[poll:id|t|3|4]"));
        assertNull(Polls.parseChange("[poll:id|t|9999999999,1|4]"));
    }

    @Test
    public void allowsOnlyVotesThePollCanHave() {
        Polls.Definition one = definition("");
        assertTrue(one.allows(new int[]{2}));
        assertTrue(one.allows(new int[0]));
        assertFalse(one.allows(new int[]{0, 1}));
        assertFalse(one.allows(new int[]{3}));
        assertFalse(one.allows(new int[]{-1}));
        Polls.Definition several = definition("m");
        assertTrue(several.allows(new int[]{0, 1, 2}));
        assertFalse(several.allows(new int[]{1, 1}));

        assertArrayEquals(new int[]{1}, Polls.options(Collections.singletonList(new byte[]{'1'}), one));
        assertNull(Polls.options(Collections.singletonList(new byte[]{'3'}), one));
        assertNull(Polls.options(Collections.singletonList(new byte[]{'1', '1'}), one));
    }

    @Test
    public void theLatestVoteCountsWhateverOrderVotesArriveIn() {
        Polls.Record record = new Polls.Record();
        assertTrue(record.vote(SELF, 200, new int[]{1}));
        assertTrue(record.vote(SELF, 100, new int[]{0}));
        assertFalse(record.vote(SELF, 150, new int[]{2}));
        assertArrayEquals(new int[]{1}, results(record, definition("")).chosen);
        assertArrayEquals("a poll that keeps the first vote", new int[]{0}, results(record, definition("r")).chosen);
    }

    @Test
    public void aVoteTakenBackDoesNotCount() {
        Polls.Record record = new Polls.Record();
        record.vote(OTHER, 100, new int[]{0});
        record.vote(OTHER, 200, new int[0]);
        assertEquals(0, results(record, definition("")).total);
        assertEquals("it stays where votes are final", 1, results(record, definition("r")).total);
    }

    @Test
    public void votesAfterClosingDoNotCount() {
        Polls.Record record = new Polls.Record();
        record.vote(OTHER, 100, new int[]{0});
        record.vote(OTHER, 300, new int[]{1});
        record.vote(SELF, 300, new int[]{1});
        assertTrue(record.close(AUTHOR, 250));
        assertFalse("a later closing changes nothing", record.close(AUTHOR, 260));
        Polls.Results results = results(record, definition(""));
        assertTrue(results.closed);
        assertArrayEquals(new int[]{1, 0, 0}, results.counts);
        assertNull(results.chosen);
    }

    @Test
    public void onlyTheAuthorCloses() {
        Polls.Record record = new Polls.Record();
        record.close(OTHER, 50);
        record.vote(SELF, 100, new int[]{0});
        Polls.Results results = results(record, definition(""));
        assertFalse(results.closed);
        assertEquals(1, results.total);
    }

    @Test
    public void closesByItsDate() {
        long closing = NOW * 1000L;
        Polls.Definition poll = definition("");
        poll.closeDate = NOW;
        Polls.Record record = new Polls.Record();
        record.vote(SELF, closing, new int[]{0});
        record.vote(OTHER, closing + 1, new int[]{0});
        assertFalse(record.results(poll, AUTHOR, SELF, closing - 1, false).closed);
        Polls.Results results = record.results(poll, AUTHOR, SELF, closing, false);
        assertTrue(results.closed);
        assertEquals(1, results.total);
    }

    @Test
    public void votesThePollDoesNotAllowDoNotCount() {
        Polls.Record record = new Polls.Record();
        record.vote(SELF, 100, new int[]{7});
        record.vote(OTHER, 100, new int[]{0, 1});
        assertEquals(0, results(record, definition("")).total);
    }

    @Test
    public void onlyTheAuthorsCountsAreTaken() {
        Polls.Definition poll = definition("");
        Polls.Record record = new Polls.Record();
        assertTrue(record.tally(OTHER, 500, new int[]{9, 9, 9}, 27));
        assertEquals(0, record.results(poll, AUTHOR, SELF, 1000, true).total);
        assertNull(record.publishedTally(AUTHOR));

        assertTrue(record.tally(AUTHOR, 400, new int[]{1, 2, 0}, 3));
        assertFalse("an older count", record.tally(AUTHOR, 300, new int[]{5, 5, 5}, 15));
        Polls.Results results = record.results(poll, AUTHOR, SELF, 1000, true);
        assertArrayEquals(new int[]{1, 2, 0}, results.counts);
        assertEquals(3, results.total);

        record.tally(AUTHOR, 600, new int[]{1, 2}, 3);
        assertEquals("a count of other answers", 0, record.results(poll, AUTHOR, SELF, 1000, true).total);
    }

    @Test
    public void ourFirstVoteShowsBeforeTheAuthorCountsIt() {
        Polls.Definition poll = definition("");
        Polls.Record record = new Polls.Record();
        record.tally(AUTHOR, 100, new int[]{1, 0, 0}, 1);
        record.vote(SELF, 200, new int[]{1});
        Polls.Results results = record.results(poll, AUTHOR, SELF, 1000, true);
        assertArrayEquals(new int[]{1, 1, 0}, results.counts);
        assertEquals(2, results.total);
        assertTrue("an anonymous poll names no voters", results.voters.isEmpty());

        record.tally(AUTHOR, 300, new int[]{1, 1, 0}, 2);
        assertEquals("not twice", 2, record.results(poll, AUTHOR, SELF, 1000, true).total);
    }

    @Test
    public void keepsItsRecordAsText() {
        Polls.Record record = new Polls.Record();
        record.vote(SELF, 100, new int[]{0, 2});
        record.vote(SELF, 200, new int[0]);
        record.vote(-OTHER, 150, new int[]{1});
        record.close(AUTHOR, 900);
        record.tally(AUTHOR, 800, new int[]{1, 1, 1}, 2);
        Polls.Record read = Polls.Record.decode(record.encode());
        assertEquals(record.encode(), read.encode());
        assertArrayEquals(new int[]{1, 1, 1, 2}, read.publishedTally(AUTHOR));
        assertEquals("", Polls.Record.decode(null).encode());
        assertEquals("", Polls.Record.decode("").encode());
    }

    @Test
    public void oneDamagedEntryDoesNotLoseTheRest() {
        Polls.Record read = Polls.Record.decode("v,1,x,0,5,0;t,1;?;v,2,10,z,10,0;c,1,99;");
        assertEquals("c,1,99;", read.encode());
    }

    @Test
    public void showsCountsOnceVoted() {
        Polls.Definition poll = definition("");
        Polls.Record record = new Polls.Record();
        record.vote(OTHER, 100, new int[]{0});
        TLRPC.TL_messageMediaPoll media = Polls.media(poll, results(record, poll), 77, false);
        assertEquals(77, media.poll.id);
        assertEquals(3, media.poll.answers.size());
        assertTrue("we have not voted", media.results.results.isEmpty());

        record.vote(SELF, 200, new int[]{1});
        media = Polls.media(poll, results(record, poll), 77, false);
        assertEquals(2, media.results.total_voters);
        assertEquals(1, media.results.results.get(0).voters);
        assertFalse(media.results.results.get(0).chosen);
        assertTrue(media.results.results.get(1).chosen);
        assertTrue("an anonymous poll names no voters", media.results.recent_voters.isEmpty());
    }

    @Test
    public void hiddenResultsStayHiddenUntilClosed() {
        Polls.Definition poll = definition("hp");
        Polls.Record record = new Polls.Record();
        record.vote(SELF, 100, new int[]{0});
        TLRPC.TL_messageMediaPoll media = Polls.media(poll, results(record, poll), 77, false);
        assertEquals(0, media.results.results.get(0).voters);
        assertTrue(media.results.recent_voters.isEmpty());
        media = Polls.media(poll, results(record, poll), 77, true);
        assertEquals("but not from its author", 1, media.results.results.get(0).voters);
        record.close(AUTHOR, 200);
        media = Polls.media(poll, results(record, poll), 77, false);
        assertEquals(1, media.results.results.get(0).voters);
        assertEquals(1, media.results.recent_voters.size());
    }

    @Test
    public void givesVotersAPageAtATimeNewestFirst() {
        Polls.Definition poll = definition("p");
        Polls.Record record = new Polls.Record();
        for (int voter = 1; voter <= 5; voter++) {
            record.vote(voter, voter * 1000L, new int[]{voter == 5 ? 1 : 0});
        }
        Polls.Results results = results(record, poll);
        TLRPC.TL_messages_votesList page = Polls.votes(poll, results, new byte[]{'0'}, null, 3);
        assertEquals(4, page.count);
        assertEquals(3, page.votes.size());
        assertEquals(4, page.votes.get(0).peer.user_id);
        assertEquals(4, page.votes.get(0).date);
        assertEquals("3", page.next_offset);
        page = Polls.votes(poll, results, new byte[]{'0'}, page.next_offset, 3);
        assertEquals(1, page.votes.size());
        assertNull(page.next_offset);
        assertEquals(5, Polls.votes(poll, results, null, "not a number", 100).votes.size());
        assertEquals("past the end", 0, Polls.votes(poll, results, null, "99", 100).votes.size());
        assertEquals("not an answer", 0, Polls.votes(poll, results, new byte[]{'9'}, null, 100).count);
    }

    private static Polls.Results results(Polls.Record record, Polls.Definition poll) {
        return record.results(poll, AUTHOR, SELF, 1000, false);
    }

    /** A poll of three answers with these flags. */
    private static Polls.Definition definition(String flags) {
        Polls.Definition poll = Polls.parse("📊 Q\n1. a\n2. b\n3. c\n[poll|" + flags + "|3|0|0||]");
        assertNotNull(poll);
        return poll;
    }

    private static String body(TLRPC.TL_poll poll) {
        return Polls.pollBody(poll, NONE, null, null, NOW);
    }

    private static Polls.Definition readBack(TLRPC.TL_poll poll) {
        Polls.Definition read = Polls.parse(body(poll));
        assertNotNull(read);
        return read;
    }

    private static TLRPC.TL_poll poll(String question, String... answers) {
        TLRPC.TL_poll poll = new TLRPC.TL_poll();
        poll.question = TestText.telegram(question);
        for (String text : answers) {
            TLRPC.TL_pollAnswer answer = new TLRPC.TL_pollAnswer();
            answer.text = TestText.telegram(text);
            poll.answers.add(answer);
        }
        return poll;
    }
}
