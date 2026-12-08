package org.telegram.cogram;

import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Telegram's polls over XMPP, which has no standard for them. As with {@link TodoLists}, a poll and
 * each vote on it are text messages any client can read, carried in the body so that OMEMO encrypts
 * them, and only the last line carries what Phogram reads back:
 * <pre>
 * 📊 Lunch?
 * 1. Pizza
 * 2. Soup
 * the poll's description, if any
 * [poll|FLAGS|2|CLOSE_DATE|CLOSE_PERIOD|CORRECT|SOLUTION]
 *     FLAGS: p voters shown, m several answers, q quiz, r votes final, h results hidden until closed,
 *     s answers shuffled; CORRECT: a quiz's right answers; SOLUTION: its explanation, as hex UTF-8
 *
 * 🗳️ Pizza
 * [poll:POLL_ID|v|0]       a vote, by the answers' places; none takes the vote back
 * 🏁 Lunch?
 * [poll:POLL_ID|c]         the poll closed by its author
 * 📊 Lunch? …
 * [poll:POLL_ID|t|3,1|4]   an anonymous poll's counts and voters, published by its author
 * </pre>
 * A poll is named by the id its sender gave its message. Votes, closings and counts are not shown as
 * messages in Phogram. No server enforces who may do what, so each client checks it: a closing or
 * count only counts from the poll's author, and a vote that is not allowed is ignored.
 */
final class Polls {

    static final int MAX_ANSWERS = 12;
    private static final String POLL = "📊 ";
    private static final String VOTED = "🗳️ ";
    private static final String CLOSED = "🏁 ";
    private static final int MAX_TEXT = 1024;
    private static final int MAX_SOLUTION = 1024;
    private static final int RECENT_VOTERS = 3;
    private static final Pattern POLL_MARK = Pattern.compile(
            "\\[poll\\|([pmqrhs]{0,6})\\|(\\d{1,2})\\|(\\d{1,10})\\|(\\d{1,9})\\|((?:\\d{1,2}(?:,\\d{1,2}){0,11})?)\\|([0-9a-f]{0,8192})\\]");
    private static final Pattern CHANGE_MARK = Pattern.compile(
            "\\[poll:([^|\\]\\s]{1,128})\\|(?:v\\|((?:\\d{1,2}(?:,\\d{1,2}){0,11})?)|(c)|t\\|(\\d{1,9}(?:,\\d{1,9}){1,11})\\|(\\d{1,9}))\\]");

    private Polls() {
    }

    /** A poll as its message states it. */
    static final class Definition {
        String question;
        final List<String> answers = new ArrayList<>();
        String description = "";
        boolean publicVoters;
        boolean multiple;
        boolean quiz;
        boolean votesFinal;
        boolean hideResults;
        boolean shuffle;
        int closeDate;
        int closePeriod;
        final List<Integer> correct = new ArrayList<>();
        String solution = "";

        /** Whether a voter could have chosen these answers: known ones, each once, several only when allowed. */
        boolean allows(int[] options) {
            if (options.length > (multiple ? answers.size() : 1)) {
                return false;
            }
            boolean[] seen = new boolean[answers.size()];
            for (int option : options) {
                if (option < 0 || option >= seen.length || seen[option]) {
                    return false;
                }
                seen[option] = true;
            }
            return true;
        }

        /** A quiz's answer, like a vote in a poll that keeps votes, is final once given. */
        boolean keepsFirstVote() {
            return votesFinal || quiz;
        }
    }

    /** A vote, closing or count, naming its poll. */
    static final class Change {
        static final int VOTE = 0;
        static final int CLOSE = 1;
        static final int TALLY = 2;

        final String poll;
        final int kind;
        /** The answers voted for, or the count of each answer. */
        final int[] values;
        final int voters;

        Change(String poll, int kind, int[] values, int voters) {
            this.poll = poll;
            this.kind = kind;
            this.values = values;
            this.voters = voters;
        }
    }

    /**
     * The text of a new poll, or null when Telegram's poll cannot be one: a question and two or more
     * answers, a quiz with right answers it can have, and a closing time still to come.
     */
    static String pollBody(TLRPC.Poll poll, List<Integer> correct, String solution, String description, int now) {
        int count = poll.answers.size();
        String question = clean(poll.question);
        if (question.isEmpty() || count < 2 || count > MAX_ANSWERS) {
            return null;
        }
        StringBuilder body = new StringBuilder(POLL).append(question).append('\n');
        for (int i = 0; i < count; i++) {
            String answer = clean(poll.answers.get(i).text);
            if (answer.isEmpty()) {
                return null;
            }
            body.append(i + 1).append(". ").append(answer).append('\n');
        }
        String about = description == null ? "" : description.trim();
        if (!about.isEmpty()) {
            body.append(about.length() > MAX_TEXT ? about.substring(0, MAX_TEXT) : about).append('\n');
        }
        List<Integer> right = poll.quiz && correct != null ? correct : Collections.emptyList();
        if (poll.quiz && (right.isEmpty() || right.size() > 1 && !poll.multiple_choice) || new HashSet<>(right).size() != right.size()) {
            return null;
        }
        StringBuilder rightText = new StringBuilder();
        for (int index : right) {
            if (index < 0 || index >= count) {
                return null;
            }
            rightText.append(rightText.length() == 0 ? "" : ",").append(index);
        }
        int period = Math.max(0, poll.close_period);
        long closeDate = poll.close_date > 0 ? poll.close_date : period > 0 ? (long) now + period : 0;
        if (closeDate != 0 && (closeDate <= now || closeDate > Integer.MAX_VALUE)) {
            return null;
        }
        String explanation = poll.quiz && solution != null ? solution.trim() : "";
        if (explanation.length() > MAX_SOLUTION) {
            explanation = explanation.substring(0, MAX_SOLUTION);
        }
        return body.append("[poll|")
                .append(poll.public_voters ? "p" : "").append(poll.multiple_choice ? "m" : "").append(poll.quiz ? "q" : "")
                .append(poll.revoting_disabled ? "r" : "").append(poll.hide_results_until_close ? "h" : "").append(poll.shuffle_answers ? "s" : "")
                .append('|').append(count).append('|').append(closeDate).append('|').append(period)
                .append('|').append(rightText).append('|').append(hex(explanation)).append(']').toString();
    }

    /** The poll a message's text is, or null. */
    static Definition parse(String body) {
        if (body == null || !body.startsWith(POLL) || !body.contains("\n[poll|")) {
            return null;
        }
        String[] lines = body.split("\n", -1);
        Matcher mark = POLL_MARK.matcher(lines[lines.length - 1]);
        if (!mark.matches()) {
            return null;
        }
        int count = Integer.parseInt(mark.group(2));
        long closeDate = Long.parseLong(mark.group(3));
        if (count < 2 || count > MAX_ANSWERS || lines.length < count + 2 || closeDate > Integer.MAX_VALUE) {
            return null;
        }
        Definition poll = new Definition();
        poll.question = lines[0].substring(POLL.length());
        for (int i = 0; i < count; i++) {
            String prefix = (i + 1) + ". ";
            if (!lines[i + 1].startsWith(prefix)) {
                return null;
            }
            poll.answers.add(lines[i + 1].substring(prefix.length()));
        }
        StringBuilder about = new StringBuilder();
        for (int i = count + 1; i < lines.length - 1; i++) {
            about.append(about.length() == 0 ? "" : "\n").append(lines[i]);
        }
        poll.description = about.toString();
        String flags = mark.group(1);
        poll.publicVoters = flags.contains("p");
        poll.multiple = flags.contains("m");
        poll.quiz = flags.contains("q");
        poll.votesFinal = flags.contains("r");
        poll.hideResults = flags.contains("h");
        poll.shuffle = flags.contains("s");
        poll.closeDate = (int) closeDate;
        poll.closePeriod = Integer.parseInt(mark.group(4));
        if (!mark.group(5).isEmpty()) {
            for (String index : mark.group(5).split(",")) {
                int right = Integer.parseInt(index);
                if (right >= count || poll.correct.contains(right)) {
                    return null;
                }
                poll.correct.add(right);
            }
        }
        poll.solution = unhex(mark.group(6));
        if (poll.solution == null || poll.quiz == poll.correct.isEmpty() || poll.correct.size() > 1 && !poll.multiple
                || !poll.quiz && !poll.solution.isEmpty()) {
            return null;
        }
        return poll;
    }

    /** The vote, closing or count a message's text is, or null. */
    static Change parseChange(String body) {
        if (body == null || !body.contains("[poll:")) {
            return null;
        }
        Matcher mark = CHANGE_MARK.matcher(body.substring(body.lastIndexOf('\n') + 1));
        if (!mark.matches()) {
            return null;
        }
        if (mark.group(3) != null) {
            return new Change(mark.group(1), Change.CLOSE, new int[0], 0);
        }
        if (mark.group(4) != null) {
            return new Change(mark.group(1), Change.TALLY, numbers(mark.group(4)), Integer.parseInt(mark.group(5)));
        }
        return new Change(mark.group(1), Change.VOTE, numbers(mark.group(2)), 0);
    }

    static String voteBody(String pollId, Definition poll, int[] options) {
        StringBuilder body = new StringBuilder(VOTED);
        for (int i = 0; i < options.length; i++) {
            body.append(i == 0 ? "" : ", ").append(poll.answers.get(options[i]));
        }
        if (options.length == 0) {
            body.append('—');
        }
        return body.append("\n[poll:").append(pollId).append("|v|").append(joined(options, ',')).append(']').toString();
    }

    static String closeBody(String pollId, Definition poll) {
        return CLOSED + poll.question + "\n[poll:" + pollId + "|c]";
    }

    static String tallyBody(String pollId, Definition poll, int[] counts, int voters) {
        StringBuilder body = new StringBuilder(POLL).append(poll.question).append('\n');
        for (int i = 0; i < counts.length; i++) {
            body.append(i + 1).append(". ").append(poll.answers.get(i)).append(" — ").append(counts[i]).append('\n');
        }
        return body.append("[poll:").append(pollId).append("|t|").append(joined(counts, ',')).append('|').append(voters).append(']').toString();
    }

    /** The answers Telegram names by their option bytes, or null when one is not the poll's. */
    static int[] options(List<byte[]> chosen, Definition poll) {
        int[] options = new int[chosen.size()];
        for (int i = 0; i < options.length; i++) {
            options[i] = index(chosen.get(i), poll.answers.size());
            if (options[i] < 0) {
                return null;
            }
        }
        return poll.allows(options) ? options : null;
    }

    /** One voter's earliest vote that chose something, and latest vote, or a poll's count. */
    static final class Ballot {
        final long time;
        final int[] values;

        Ballot(long time, int[] values) {
            this.time = time;
            this.values = values;
        }
    }

    /**
     * What is known of a poll's votes, closings and counts, whoever sent them. It is kept as messages
     * arrive, since the engine holds only a chat's latest messages in memory, and may come before the
     * poll itself does; what of it counts is decided when the poll is shown.
     */
    static final class Record {
        private final Map<Long, Ballot> first = new HashMap<>();
        private final Map<Long, Ballot> last = new HashMap<>();
        private final Map<Long, Long> closes = new HashMap<>();
        private final Map<Long, Ballot> tallies = new HashMap<>();

        boolean vote(long voter, long time, int[] options) {
            boolean changed = false;
            Ballot ballot = new Ballot(time, options);
            Ballot earliest = first.get(voter);
            if (options.length > 0 && (earliest == null || time < earliest.time)) {
                first.put(voter, ballot);
                changed = true;
            }
            Ballot latest = last.get(voter);
            if (latest == null || time > latest.time) {
                last.put(voter, ballot);
                changed = true;
            }
            return changed;
        }

        boolean close(long author, long time) {
            Long known = closes.get(author);
            if (known != null && known <= time) {
                return false;
            }
            closes.put(author, time);
            return true;
        }

        boolean tally(long author, long time, int[] counts, int voters) {
            Ballot known = tallies.get(author);
            if (known != null && known.time >= time) {
                return false;
            }
            int[] values = new int[counts.length + 1];
            System.arraycopy(counts, 0, values, 0, counts.length);
            values[counts.length] = voters;
            tallies.put(author, new Ballot(time, values));
            return true;
        }

        /** The count its author last published, as answers' counts followed by the voters, or null. */
        int[] publishedTally(long author) {
            Ballot tally = tallies.get(author);
            return tally == null ? null : tally.values;
        }

        /** The votes that count, as of now: none after the poll closed, nor any it does not allow. */
        Results results(Definition poll, long author, long self, long nowMs, boolean tallied) {
            Long closedAt = closes.get(author);
            long limit = closedAt != null ? closedAt : Long.MAX_VALUE;
            if (poll.closeDate != 0) {
                limit = Math.min(limit, poll.closeDate * 1000L);
            }
            Results results = new Results(poll.answers.size());
            results.closed = closedAt != null || poll.closeDate != 0 && nowMs >= poll.closeDate * 1000L;
            Set<Long> voters = new HashSet<>(first.keySet());
            voters.addAll(last.keySet());
            for (long voter : voters) {
                Ballot ballot = effective(poll, voter, limit);
                if (ballot == null) {
                    continue;
                }
                if (voter == self) {
                    results.chosen = ballot.values;
                }
                results.voters.add(new Voter(voter, ballot));
                results.total++;
                for (int option : ballot.values) {
                    results.counts[option]++;
                }
            }
            Collections.sort(results.voters, (a, b) -> Long.compare(b.ballot.time, a.ballot.time));
            if (tallied) {
                // Only the author learns who voted for what; everyone else sees the counts they publish.
                Ballot tally = tallies.get(author);
                results.counts = new int[poll.answers.size()];
                results.total = 0;
                if (tally != null && tally.values.length == results.counts.length + 1) {
                    System.arraycopy(tally.values, 0, results.counts, 0, results.counts.length);
                    results.total = tally.values[results.counts.length];
                }
                Ballot own = effective(poll, self, limit);
                Ballot earliest = first.get(self);
                Ballot latest = last.get(self);
                if (own != null && (tally == null || own.time > tally.time) && earliest != null && latest != null
                        && earliest.time == latest.time) {
                    // A first vote the author has not counted yet, which Telegram expects to see counted.
                    for (int option : own.values) {
                        results.counts[option]++;
                    }
                    results.total++;
                }
                results.voters.clear();
            }
            return results;
        }

        private Ballot effective(Definition poll, long voter, long limit) {
            Ballot earliest = first.get(voter);
            Ballot ballot = poll.keepsFirstVote() ? earliest : last.get(voter);
            if (ballot != null && ballot.time > limit) {
                ballot = earliest != null && earliest.time <= limit ? earliest : null;
            }
            return ballot == null || ballot.values.length == 0 || !poll.allows(ballot.values) ? null : ballot;
        }

        String encode() {
            StringBuilder out = new StringBuilder();
            Set<Long> voters = new HashSet<>(first.keySet());
            voters.addAll(last.keySet());
            for (long voter : voters) {
                Ballot earliest = first.get(voter);
                Ballot latest = last.get(voter);
                out.append("v,").append(voter)
                        .append(',').append(earliest == null ? -1 : earliest.time).append(',').append(earliest == null ? "" : joined(earliest.values, '.'))
                        .append(',').append(latest == null ? -1 : latest.time).append(',').append(latest == null ? "" : joined(latest.values, '.'))
                        .append(';');
            }
            for (Map.Entry<Long, Long> close : closes.entrySet()) {
                out.append("c,").append(close.getKey()).append(',').append(close.getValue()).append(';');
            }
            for (Map.Entry<Long, Ballot> tally : tallies.entrySet()) {
                out.append("t,").append(tally.getKey()).append(',').append(tally.getValue().time)
                        .append(',').append(joined(tally.getValue().values, '.')).append(';');
            }
            return out.toString();
        }

        static Record decode(String text) {
            Record record = new Record();
            if (text == null) {
                return record;
            }
            for (String entry : text.split(";")) {
                String[] field = entry.split(",", -1);
                try {
                    if (field.length == 6 && field[0].equals("v")) {
                        long voter = Long.parseLong(field[1]);
                        long firstTime = Long.parseLong(field[2]);
                        long lastTime = Long.parseLong(field[4]);
                        if (firstTime >= 0) {
                            record.first.put(voter, new Ballot(firstTime, dotted(field[3])));
                        }
                        if (lastTime >= 0) {
                            record.last.put(voter, new Ballot(lastTime, dotted(field[5])));
                        }
                    } else if (field.length == 3 && field[0].equals("c")) {
                        record.closes.put(Long.parseLong(field[1]), Long.parseLong(field[2]));
                    } else if (field.length == 4 && field[0].equals("t")) {
                        record.tallies.put(Long.parseLong(field[1]), new Ballot(Long.parseLong(field[2]), dotted(field[3])));
                    }
                } catch (NumberFormatException ignored) {
                    // Written by this class, so never expected; one bad entry is not worth the rest.
                }
            }
            return record;
        }
    }

    static final class Voter {
        final long id;
        final Ballot ballot;

        Voter(long id, Ballot ballot) {
            this.id = id;
            this.ballot = ballot;
        }
    }

    /** A poll's state as of now: whether it is closed, its counts, our own vote and its voters, newest first. */
    static final class Results {
        boolean closed;
        int[] counts;
        int total;
        int[] chosen;
        final List<Voter> voters = new ArrayList<>();

        Results(int answers) {
            counts = new int[answers];
        }
    }

    /**
     * The poll as Telegram's server would show it to us: the counts once we voted or it closed, which
     * a poll hiding them gives only once closed, and a quiz's right answers and explanation with them.
     */
    static TLRPC.TL_messageMediaPoll media(Definition poll, Results results, long pollId, boolean creator) {
        TLRPC.TL_poll tl = new TLRPC.TL_poll();
        tl.id = pollId;
        tl.closed = results.closed;
        tl.public_voters = poll.publicVoters;
        tl.multiple_choice = poll.multiple;
        tl.quiz = poll.quiz;
        tl.revoting_disabled = poll.votesFinal;
        tl.hide_results_until_close = poll.hideResults;
        tl.shuffle_answers = poll.shuffle;
        tl.creator = creator;
        tl.question = text(poll.question);
        for (int i = 0; i < poll.answers.size(); i++) {
            TLRPC.TL_pollAnswer answer = new TLRPC.TL_pollAnswer();
            answer.text = text(poll.answers.get(i));
            answer.option = option(i);
            tl.answers.add(answer);
        }
        if (poll.closePeriod > 0) {
            tl.close_period = poll.closePeriod;
            tl.flags |= TLObject.FLAG_4;
        }
        if (poll.closeDate > 0) {
            tl.close_date = poll.closeDate;
            tl.flags |= TLObject.FLAG_5;
        }
        TLRPC.TL_pollResults out = new TLRPC.TL_pollResults();
        out.flags = TLObject.FLAG_1 | TLObject.FLAG_2;
        out.total_voters = results.total;
        if (results.chosen != null || results.closed) {
            // As on Telegram, a poll's author sees the counts it hides from the others until it closes.
            boolean counted = results.closed || !poll.hideResults || creator;
            for (int i = 0; i < poll.answers.size(); i++) {
                TLRPC.TL_pollAnswerVoters answer = new TLRPC.TL_pollAnswerVoters();
                answer.option = option(i);
                answer.chosen = results.chosen != null && contains(results.chosen, i);
                answer.correct = poll.quiz && poll.correct.contains(i);
                if (counted) {
                    answer.voters = results.counts[i];
                    answer.recent_voters = new ArrayList<>();
                    answer.flags |= TLObject.FLAG_2;
                }
                out.results.add(answer);
            }
            if (poll.quiz && !poll.solution.isEmpty()) {
                out.solution = poll.solution;
                out.solution_entities = new ArrayList<>();
                out.flags |= TLObject.FLAG_4;
            }
            if (poll.publicVoters && counted && !results.voters.isEmpty()) {
                for (int i = 0; i < results.voters.size() && i < RECENT_VOTERS; i++) {
                    out.recent_voters.add(peer(results.voters.get(i).id));
                }
                out.flags |= TLObject.FLAG_3;
            }
        }
        TLRPC.TL_messageMediaPoll media = new TLRPC.TL_messageMediaPoll();
        media.poll = tl;
        media.results = out;
        return media;
    }

    /** Who voted, newest first, for one answer or for any, a page at a time as Telegram asks. */
    static TLRPC.TL_messages_votesList votes(Definition poll, Results results, byte[] option, String offset, int limit) {
        TLRPC.TL_messages_votesList list = new TLRPC.TL_messages_votesList();
        int only = option == null ? -1 : index(option, poll.answers.size());
        if (option != null && only < 0) {
            return list;
        }
        ArrayList<Voter> matching = new ArrayList<>();
        for (Voter voter : results.voters) {
            if (only < 0 || contains(voter.ballot.values, only)) {
                matching.add(voter);
            }
        }
        int start = 0;
        try {
            start = offset == null ? 0 : Math.max(0, Integer.parseInt(offset));
        } catch (NumberFormatException ignored) {
            // Telegram only sends back the offsets given here.
        }
        int end = Math.min(matching.size(), start + Math.max(1, limit));
        for (int i = start; i < end; i++) {
            Voter voter = matching.get(i);
            TLRPC.MessagePeerVote vote;
            if (only >= 0 || voter.ballot.values.length == 1) {
                TLRPC.TL_messagePeerVote single = new TLRPC.TL_messagePeerVote();
                single.option = option(only >= 0 ? only : voter.ballot.values[0]);
                vote = single;
            } else {
                TLRPC.TL_messagePeerVoteMultiple several = new TLRPC.TL_messagePeerVoteMultiple();
                for (int value : voter.ballot.values) {
                    several.options.add(option(value));
                }
                vote = several;
            }
            vote.peer = peer(voter.id);
            vote.date = (int) (voter.ballot.time / 1000);
            list.votes.add(vote);
        }
        list.count = matching.size();
        if (end < matching.size()) {
            list.next_offset = String.valueOf(end);
            list.flags |= TLObject.FLAG_0;
        }
        return list;
    }

    /** Telegram names answers by one byte, as its own poll screen does: '0' for the first. */
    private static byte[] option(int index) {
        return new byte[]{(byte) ('0' + index)};
    }

    private static int index(byte[] option, int count) {
        int index = option != null && option.length == 1 ? option[0] - '0' : -1;
        return index >= 0 && index < count ? index : -1;
    }

    private static TLRPC.Peer peer(long userId) {
        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
        peer.user_id = userId;
        return peer;
    }

    private static boolean contains(int[] values, int value) {
        for (int candidate : values) {
            if (candidate == value) {
                return true;
            }
        }
        return false;
    }

    private static int[] numbers(String text) {
        if (text.isEmpty()) {
            return new int[0];
        }
        String[] parts = text.split(",");
        int[] values = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            values[i] = Integer.parseInt(parts[i]);
        }
        return values;
    }

    private static int[] dotted(String text) {
        return numbers(text.replace('.', ','));
    }

    private static String joined(int[] values, char separator) {
        StringBuilder text = new StringBuilder();
        for (int value : values) {
            text.append(text.length() == 0 ? "" : String.valueOf(separator)).append(value);
        }
        return text.toString();
    }

    private static TLRPC.TL_textWithEntities text(String value) {
        TLRPC.TL_textWithEntities text = new TLRPC.TL_textWithEntities();
        text.text = value;
        return text;
    }

    /** One line, so that a question or answer can never pass for another line of the poll. */
    private static String clean(TLRPC.TL_textWithEntities text) {
        String value = text == null || text.text == null ? "" : text.text.replaceAll("\\s+", " ").trim();
        return value.length() > MAX_TEXT ? value.substring(0, MAX_TEXT) : value;
    }

    private static String hex(String text) {
        StringBuilder out = new StringBuilder();
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            out.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return out.toString();
    }

    private static String unhex(String hex) {
        if (hex.length() % 2 != 0) {
            return null;
        }
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
