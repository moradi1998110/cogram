package org.telegram.cogram;

import android.util.JsonReader;
import android.util.JsonToken;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stories;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Telegram's stories between contacts, carried by XMPP messages. A story is two messages to each
 * person allowed to see it, both encrypted with OMEMO: first a marker, then the story's file. The
 * marker is the whole body of a text message:
 * <pre>
 * [story:{"v":0,"id":"…","f":"…","p":86400,"a":"c","t":"p","w":1080,"h":1920,…}]
 *   id  the story's name, which its sender chose and which stays the same for every receiver
 *   f   the id the sender gave the file's message, which names the file that comes next
 *   p   seconds it stays up: 6, 12, 24 or 48 hours
 *   k   kept on the profile after that      n  the receiver may not save or share it
 *   a   audience: c contacts, f close friends, s selected people (only the kind, never the list)
 *   t   p photo or v video, with w and h its size and d a video's length in milliseconds
 *   c   caption, e its formatting, m the areas on the picture (links, places, reactions)
 *   r   how many times its owner edited it   s  when it was posted, in an edit's marker
 * </pre>
 * An edit is a new marker for the same story with a higher {@code r}, sent to everyone who has it; someone added
 * by the edit gets the marker and the file as with a new story. An edit that adds anyone is always a new revision: a
 * device that lost the story, its owner having left it out, takes it back only from a revision after the one it lost.
 * Someone who sees a story tells its owner with a hidden message {@code [story-seen:id]}, or
 * {@code [story-seen:id|emoji]} to react ({@code [story-seen:id|]} takes the reaction back). A reply is an
 * ordinary message whose first line is {@code [story-reply:id]}. Both go only with OMEMO, and only
 * someone the story reached knows its random id.
 * Only Phogram reads these, and it hides the markers and seen messages from the chat. Everything read from a marker
 * comes from another person's device, so each field is checked and anything unknown is left out.
 */
final class Stories {

    /** Announced by Phogram versions that show stories, so no other app gets them as messages. */
    static final String FEATURE = "urn:phogram:stories:0";

    static final int HOUR = 3600;
    private static final int[] PERIODS = {6 * HOUR, 12 * HOUR, 24 * HOUR, 48 * HOUR};
    static final int DEFAULT_PERIOD = 24 * HOUR;

    static final String AUDIENCE_CONTACTS = "c";
    static final String AUDIENCE_CLOSE_FRIENDS = "f";
    static final String AUDIENCE_SELECTED = "s";

    private static final String PREFIX = "[story:";
    private static final String SEEN_PREFIX = "[story-seen:";
    private static final String REPLY_PREFIX = "[story-reply:";
    private static final int MAX_REACTION = 16;
    private static final String SUFFIX = "]";
    private static final int MAX_BODY = 16 * 1024;
    // The marker nests no deeper than an entity or area object in its list.
    private static final int MAX_DEPTH = 3;
    private static final int MAX_CAPTION = 4096;
    private static final int MAX_ENTITIES = 100;
    private static final int MAX_AREAS = 10;
    private static final int MAX_URL = 2048;
    private static final int MAX_SIDE = 10000;
    private static final int MAX_DURATION_MS = 10 * 60 * 1000;
    private static final int MAX_REVISION = 1 << 20;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{8,64}");
    private static final Pattern FILE_ID = Pattern.compile("[\\x21-\\x7E]{1,128}");

    private Stories() {
    }

    /** What a marker says about its story. */
    static final class Story {
        String id;
        String file;
        int period = DEFAULT_PERIOD;
        boolean pinned;
        boolean noforwards;
        String audience = AUDIENCE_CONTACTS;
        boolean video;
        int width;
        int height;
        int durationMs;
        int revision;
        int start;
        String caption = "";
        final List<TLRPC.MessageEntity> entities = new ArrayList<>();
        final List<TL_stories.MediaArea> areas = new ArrayList<>();
    }

    /** A seen message: whose story, and the reaction it sets ('' for none), or null when it leaves the reaction. */
    static final class Seen {
        final String story;
        final String reaction;

        Seen(String story, String reaction) {
            this.story = story;
            this.reaction = reaction;
        }
    }

    /** A reply to a story: the story it answers and its text. */
    static final class Reply {
        final String story;
        final String text;

        Reply(String story, String text) {
            this.story = story;
            this.text = text;
        }
    }

    static Seen parseSeen(String body) {
        if (body == null || !body.startsWith(SEEN_PREFIX) || !body.endsWith(SUFFIX) || body.length() > 128) {
            return null;
        }
        String content = body.substring(SEEN_PREFIX.length(), body.length() - SUFFIX.length());
        int bar = content.indexOf('|');
        String story = bar < 0 ? content : content.substring(0, bar);
        String reaction = bar < 0 ? null : content.substring(bar + 1);
        if (!ID.matcher(story).matches() || reaction != null && !isReaction(reaction) && !reaction.isEmpty()) {
            return null;
        }
        return new Seen(story, reaction);
    }

    static String seenBody(String story, String reaction) {
        return SEEN_PREFIX + story + (reaction == null ? "" : "|" + reaction) + SUFFIX;
    }

    /** A reaction a seen message may carry: one emoji, as Telegram sends it, with nothing that could break the format. */
    static boolean isReaction(String emoji) {
        if (emoji == null || emoji.isEmpty() || emoji.length() > MAX_REACTION) {
            return false;
        }
        for (int i = 0; i < emoji.length(); i++) {
            char c = emoji.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c) || c == '|' || c == '[' || c == ']') {
                return false;
            }
        }
        return true;
    }

    static Reply parseReply(String body) {
        int line = body == null || !body.startsWith(REPLY_PREFIX) ? -1 : body.indexOf('\n');
        if (line < 0 || line > 128 || body.charAt(line - 1) != ']') {
            return null;
        }
        String story = body.substring(REPLY_PREFIX.length(), line - 1);
        return ID.matcher(story).matches() ? new Reply(story, body.substring(line + 1)) : null;
    }

    static String replyLine(String story) {
        return REPLY_PREFIX + story + SUFFIX + "\n";
    }

    static boolean isMarker(String body) {
        return body != null && body.startsWith(PREFIX) && body.endsWith(SUFFIX);
    }

    /** The story a marker describes, or null for any other text or a marker that does not check out. */
    static Story parse(String body) {
        if (!isMarker(body) || body.length() > MAX_BODY || !isShallow(body)) {
            return null;
        }
        try {
            JSONObject json = new JSONObject(body.substring(PREFIX.length(), body.length() - SUFFIX.length()));
            if (json.optInt("v", -1) != 0) {
                return null;
            }
            Story story = new Story();
            story.id = json.optString("id", "");
            story.file = json.optString("f", "");
            if (!ID.matcher(story.id).matches() || !FILE_ID.matcher(story.file).matches()) {
                return null;
            }
            story.period = json.optInt("p", DEFAULT_PERIOD);
            if (!isPeriod(story.period)) {
                return null;
            }
            story.pinned = json.optBoolean("k", false);
            story.noforwards = json.optBoolean("n", false);
            story.audience = json.optString("a", AUDIENCE_CONTACTS);
            if (!AUDIENCE_CONTACTS.equals(story.audience) && !AUDIENCE_CLOSE_FRIENDS.equals(story.audience)
                    && !AUDIENCE_SELECTED.equals(story.audience)) {
                return null;
            }
            String type = json.optString("t", "");
            if (!"p".equals(type) && !"v".equals(type)) {
                return null;
            }
            story.video = "v".equals(type);
            story.width = json.optInt("w", 0);
            story.height = json.optInt("h", 0);
            if (story.width < 1 || story.width > MAX_SIDE || story.height < 1 || story.height > MAX_SIDE) {
                return null;
            }
            story.durationMs = story.video ? json.optInt("d", 0) : 0;
            if (story.durationMs < 0 || story.durationMs > MAX_DURATION_MS) {
                return null;
            }
            story.revision = json.optInt("r", 0);
            story.start = json.optInt("s", 0);
            if (story.revision < 0 || story.revision > MAX_REVISION || story.start < 0) {
                return null;
            }
            story.caption = json.optString("c", "");
            if (story.caption.length() > MAX_CAPTION) {
                return null;
            }
            JSONArray entities = json.optJSONArray("e");
            for (int i = 0; entities != null && i < entities.length() && i < MAX_ENTITIES; i++) {
                TLRPC.MessageEntity entity = entity(entities.optJSONObject(i), story.caption.length());
                if (entity != null) {
                    story.entities.add(entity);
                }
            }
            JSONArray areas = json.optJSONArray("m");
            for (int i = 0; areas != null && i < areas.length() && i < MAX_AREAS; i++) {
                TL_stories.MediaArea area = area(areas.optJSONObject(i));
                if (area != null) {
                    story.areas.add(area);
                }
            }
            return story;
        } catch (JSONException e) {
            return null;
        }
    }

    /**
     * Our new story as a marker describes it, or null when it is not one Phogram sends: anything but a picture or a
     * video, an audience left to Telegram's server (everyone, a chat's members), or more than the marker carries.
     */
    static Story of(TL_stories.TL_stories_sendStory request, String audience, boolean video, int width, int height, int durationMs) {
        Story story = new Story();
        story.id = newId();
        story.period = (request.flags & TLObject.FLAG_3) != 0 && isPeriod(request.period) ? request.period : DEFAULT_PERIOD;
        story.pinned = request.pinned;
        story.noforwards = request.noforwards;
        story.audience = audience;
        story.video = video;
        story.width = width;
        story.height = height;
        story.durationMs = video ? Math.max(0, durationMs) : 0;
        story.caption = request.caption == null ? "" : request.caption;
        if (story.caption.length() > MAX_CAPTION || width < 1 || width > MAX_SIDE || height < 1 || height > MAX_SIDE
                || story.durationMs > MAX_DURATION_MS) {
            return null;
        }
        story.entities.addAll(request.entities);
        story.areas.addAll(request.media_areas);
        return story;
    }

    /**
     * Our story as an edit leaves it: Telegram's new caption and formatting, and areas, where the request has them, and
     * the audience. Returns {@code before} itself when nothing changes, and null when the edit is more than a marker
     * carries. {@code date} is when the story was posted, which someone the edit adds gets with it.
     */
    static Story edited(Story before, TL_stories.TL_stories_editStory request, String audience, int date) {
        Story story = copy(before);
        story.audience = audience;
        boolean text = (request.flags & TLObject.FLAG_1) != 0;
        story.caption = text ? (request.caption == null ? "" : request.caption) : before.caption;
        if (story.caption.length() > MAX_CAPTION) {
            return null;
        }
        story.entities.addAll(text ? request.entities : before.entities);
        story.areas.addAll((request.flags & TLObject.FLAG_3) != 0 ? request.media_areas : before.areas);
        return revised(before, story, date);
    }

    /** Our story kept on our profile after it is over, or no longer; {@code before} itself when that does not change. */
    static Story pinned(Story before, boolean pinned, int date) {
        Story story = copy(before);
        story.pinned = pinned;
        story.entities.addAll(before.entities);
        story.areas.addAll(before.areas);
        return revised(before, story, date);
    }

    /**
     * Our story again as its next revision, changing nothing else: someone an edit adds may have had it before, and
     * their device takes back a story it lost only from a later revision.
     */
    static Story next(Story before, int date) {
        Story story = copy(before);
        story.entities.addAll(before.entities);
        story.areas.addAll(before.areas);
        story.revision = before.revision + 1;
        story.start = before.start > 0 ? before.start : date;
        return story;
    }

    /** A story like {@code before}, without its formatting and areas, which the caller adds. */
    private static Story copy(Story before) {
        Story story = new Story();
        story.id = before.id;
        story.file = before.file;
        story.period = before.period;
        story.pinned = before.pinned;
        story.noforwards = before.noforwards;
        story.audience = before.audience;
        story.video = before.video;
        story.width = before.width;
        story.height = before.height;
        story.durationMs = before.durationMs;
        story.revision = before.revision;
        story.start = before.start;
        story.caption = before.caption;
        return story;
    }

    /** {@code before} when {@code story} says the same, else {@code story} as the next revision. */
    private static Story revised(Story before, Story story, int date) {
        String unchanged = body(before, before.file);
        if (unchanged != null && unchanged.equals(body(story, before.file))) {
            return before;
        }
        story.revision = before.revision + 1;
        story.start = before.start > 0 ? before.start : date;
        return story;
    }

    /**
     * Whether {@code after} is an edit of {@code before} that Telegram allows: a later one, of the same picture or video
     * with the same life, so only the caption, its formatting, the areas, the audience and keeping it on the profile
     * change.
     */
    static boolean isEdit(Story before, Story after) {
        return after.revision > before.revision && after.period == before.period
                && after.noforwards == before.noforwards && after.video == before.video && after.width == before.width
                && after.height == before.height && after.durationMs == before.durationMs;
    }

    /** The marker for one copy of a story, naming the file message sent after it; null when it would not be read back. */
    static String body(Story story, String fileRef) {
        try {
            JSONObject json = new JSONObject();
            json.put("v", 0);
            json.put("id", story.id);
            json.put("f", fileRef);
            json.put("p", story.period);
            if (story.pinned) {
                json.put("k", true);
            }
            if (story.noforwards) {
                json.put("n", true);
            }
            json.put("a", story.audience);
            json.put("t", story.video ? "v" : "p");
            json.put("w", story.width);
            json.put("h", story.height);
            if (story.video) {
                json.put("d", story.durationMs);
            }
            if (story.revision > 0) {
                json.put("r", story.revision);
            }
            if (story.start > 0) {
                json.put("s", story.start);
            }
            if (!story.caption.isEmpty()) {
                json.put("c", story.caption);
            }
            JSONArray entities = new JSONArray();
            for (TLRPC.MessageEntity entity : story.entities) {
                JSONObject item = entityJson(entity);
                if (item != null && entities.length() < MAX_ENTITIES) {
                    entities.put(item);
                }
            }
            if (entities.length() > 0) {
                json.put("e", entities);
            }
            JSONArray areas = new JSONArray();
            for (TL_stories.MediaArea area : story.areas) {
                JSONObject item = areaJson(area);
                if (item != null && areas.length() < MAX_AREAS) {
                    areas.put(item);
                }
            }
            if (areas.length() > 0) {
                json.put("m", areas);
            }
            String body = PREFIX + json + SUFFIX;
            // What a receiver would refuse is not sent.
            return parse(body) != null ? body : null;
        } catch (JSONException e) {
            return null;
        }
    }

    /** A new story's or post's name: random, so nothing about the sender or the time can be read from it. */
    static String newId() {
        byte[] bytes = new byte[16];
        new java.security.SecureRandom().nextBytes(bytes);
        return android.util.Base64.encodeToString(bytes, android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
    }

    /**
     * Whether a marker is strict JSON that nests no deeper than its format allows. Checked before parsing, since a
     * body nested thousands deep would overflow the parser's stack and stop the app. This reader does not recurse,
     * and refuses what the parser would forgive (values without quotes, comments) and could hide brackets in.
     */
    private static boolean isShallow(String body) {
        int depth = 0;
        try (JsonReader reader = new JsonReader(new StringReader(body.substring(PREFIX.length(), body.length() - SUFFIX.length())))) {
            while (true) {
                switch (reader.peek()) {
                    case BEGIN_OBJECT:
                    case BEGIN_ARRAY:
                        if (++depth > MAX_DEPTH) {
                            return false;
                        }
                        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                            reader.beginObject();
                        } else {
                            reader.beginArray();
                        }
                        break;
                    case END_OBJECT:
                        reader.endObject();
                        depth--;
                        break;
                    case END_ARRAY:
                        reader.endArray();
                        depth--;
                        break;
                    case NAME:
                        reader.nextName();
                        break;
                    case END_DOCUMENT:
                        return true;
                    default:
                        // A string, a number, a boolean or null: no brackets to count.
                        reader.skipValue();
                }
            }
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    static boolean isPeriod(int seconds) {
        for (int period : PERIODS) {
            if (period == seconds) {
                return true;
            }
        }
        return false;
    }

    // Formatting: the kinds a story's caption can have in Telegram, by a short name each.

    private static TLRPC.MessageEntity entity(JSONObject json, int captionLength) {
        return json == null ? null
                : entityOf(json.optString("t", ""), json.optInt("o", -1), json.optInt("l", -1), json.optString("u", ""), captionLength);
    }

    /**
     * Telegram's formatting of a kind by its short name (b, i, u, s, c, p, sp, q, l, tu with a web link), over a part
     * of a text of {@code textLength}; null for any other kind or a part outside the text. Posts use it too.
     */
    static TLRPC.MessageEntity entityOf(String type, int offset, int length, String url, int textLength) {
        if (offset < 0 || length < 1 || offset > textLength || length > textLength - offset) {
            return null;
        }
        TLRPC.MessageEntity entity;
        switch (type) {
            case "b": entity = new TLRPC.TL_messageEntityBold(); break;
            case "i": entity = new TLRPC.TL_messageEntityItalic(); break;
            case "u": entity = new TLRPC.TL_messageEntityUnderline(); break;
            case "s": entity = new TLRPC.TL_messageEntityStrike(); break;
            case "c": entity = new TLRPC.TL_messageEntityCode(); break;
            case "p": entity = new TLRPC.TL_messageEntityPre(); break;
            case "sp": entity = new TLRPC.TL_messageEntitySpoiler(); break;
            case "q": entity = new TLRPC.TL_messageEntityBlockquote(); break;
            case "l": entity = new TLRPC.TL_messageEntityUrl(); break;
            case "tu": {
                String web = webUrl(url);
                if (web == null) {
                    return null;
                }
                TLRPC.TL_messageEntityTextUrl link = new TLRPC.TL_messageEntityTextUrl();
                link.url = web;
                entity = link;
                break;
            }
            default:
                return null;
        }
        if (entity instanceof TLRPC.TL_messageEntityPre) {
            ((TLRPC.TL_messageEntityPre) entity).language = "";
        }
        entity.offset = offset;
        entity.length = length;
        return entity;
    }

    private static JSONObject entityJson(TLRPC.MessageEntity entity) throws JSONException {
        String type = entityType(entity);
        if (type == null) {
            return null;
        }
        JSONObject json = new JSONObject();
        json.put("t", type);
        json.put("o", entity.offset);
        json.put("l", entity.length);
        if ("tu".equals(type)) {
            json.put("u", entity.url);
        }
        return json;
    }

    /** The short name of a formatting Phogram carries (see {@link #entityOf}), or null for any other or a bad link. */
    static String entityType(TLRPC.MessageEntity entity) {
        String type;
        if (entity instanceof TLRPC.TL_messageEntityBold) {
            type = "b";
        } else if (entity instanceof TLRPC.TL_messageEntityItalic) {
            type = "i";
        } else if (entity instanceof TLRPC.TL_messageEntityUnderline) {
            type = "u";
        } else if (entity instanceof TLRPC.TL_messageEntityStrike) {
            type = "s";
        } else if (entity instanceof TLRPC.TL_messageEntityCode) {
            type = "c";
        } else if (entity instanceof TLRPC.TL_messageEntityPre) {
            type = "p";
        } else if (entity instanceof TLRPC.TL_messageEntitySpoiler) {
            type = "sp";
        } else if (entity instanceof TLRPC.TL_messageEntityBlockquote) {
            type = "q";
        } else if (entity instanceof TLRPC.TL_messageEntityUrl) {
            type = "l";
        } else if (entity instanceof TLRPC.TL_messageEntityTextUrl) {
            type = webUrl(entity.url) != null ? "tu" : null;
        } else {
            type = null;
        }
        return type;
    }

    // Areas: a link, a place by its coordinates, or a reaction sticker, each at a spot on the picture
    // given in hundredths of its width and height.

    private static TL_stories.MediaArea area(JSONObject json) {
        if (json == null) {
            return null;
        }
        TL_stories.TL_mediaAreaCoordinates coordinates = new TL_stories.TL_mediaAreaCoordinates();
        coordinates.x = json.optDouble("x", Double.NaN);
        coordinates.y = json.optDouble("y", Double.NaN);
        coordinates.w = json.optDouble("w", Double.NaN);
        coordinates.h = json.optDouble("h", Double.NaN);
        coordinates.rotation = json.optDouble("r", 0);
        if (!inRange(coordinates.x, 0, 100) || !inRange(coordinates.y, 0, 100) || !inRange(coordinates.w, 0, 100)
                || !inRange(coordinates.h, 0, 100) || !inRange(coordinates.rotation, -360, 360)) {
            return null;
        }
        TL_stories.MediaArea area;
        switch (json.optString("t", "")) {
            case "url": {
                String url = webUrl(json.optString("u", ""));
                if (url == null) {
                    return null;
                }
                TL_stories.TL_mediaAreaUrl link = new TL_stories.TL_mediaAreaUrl();
                link.url = url;
                area = link;
                break;
            }
            case "geo": {
                double lat = json.optDouble("la", Double.NaN);
                double lon = json.optDouble("lo", Double.NaN);
                if (!inRange(lat, -90, 90) || !inRange(lon, -180, 180)) {
                    return null;
                }
                TLRPC.TL_geoPoint geo = new TLRPC.TL_geoPoint();
                geo.lat = lat;
                geo._long = lon;
                TL_stories.TL_mediaAreaGeoPoint place = new TL_stories.TL_mediaAreaGeoPoint();
                place.geo = geo;
                area = place;
                break;
            }
            case "rx": {
                String emoji = json.optString("e", "");
                if (emoji.isEmpty() || emoji.length() > 16) {
                    return null;
                }
                TLRPC.TL_reactionEmoji reaction = new TLRPC.TL_reactionEmoji();
                reaction.emoticon = emoji;
                TL_stories.TL_mediaAreaSuggestedReaction suggested = new TL_stories.TL_mediaAreaSuggestedReaction();
                suggested.reaction = reaction;
                suggested.dark = json.optBoolean("dk", false);
                suggested.flipped = json.optBoolean("fl", false);
                area = suggested;
                break;
            }
            default:
                return null;
        }
        area.coordinates = coordinates;
        return area;
    }

    private static JSONObject areaJson(TL_stories.MediaArea area) throws JSONException {
        if (area == null || area.coordinates == null) {
            return null;
        }
        JSONObject json = new JSONObject();
        if (area instanceof TL_stories.TL_mediaAreaUrl) {
            String url = webUrl(((TL_stories.TL_mediaAreaUrl) area).url);
            if (url == null) {
                return null;
            }
            json.put("t", "url");
            json.put("u", url);
        } else if (area instanceof TL_stories.TL_mediaAreaGeoPoint && ((TL_stories.TL_mediaAreaGeoPoint) area).geo instanceof TLRPC.TL_geoPoint) {
            TLRPC.GeoPoint geo = ((TL_stories.TL_mediaAreaGeoPoint) area).geo;
            json.put("t", "geo");
            json.put("la", geo.lat);
            json.put("lo", geo._long);
        } else if (area instanceof TL_stories.TL_mediaAreaSuggestedReaction && area.reaction instanceof TLRPC.TL_reactionEmoji) {
            json.put("t", "rx");
            json.put("e", ((TLRPC.TL_reactionEmoji) area.reaction).emoticon);
            if (area.dark) {
                json.put("dk", true);
            }
            if (area.flipped) {
                json.put("fl", true);
            }
        } else {
            return null;
        }
        json.put("x", area.coordinates.x);
        json.put("y", area.coordinates.y);
        json.put("w", area.coordinates.w);
        json.put("h", area.coordinates.h);
        if (area.coordinates.rotation != 0) {
            json.put("r", area.coordinates.rotation);
        }
        return json;
    }

    private static boolean inRange(double value, double min, double max) {
        return !Double.isNaN(value) && value >= min && value <= max;
    }

    /** A link a story may carry: http or https only, so no other app is opened by a scheme it handles. */
    static String webUrl(String url) {
        if (url == null || url.isEmpty() || url.length() > MAX_URL) {
            return null;
        }
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("https://") || lower.startsWith("http://") ? url : null;
    }

    private static final int MAX_PEOPLE = 10000;

    /**
     * Who Telegram's privacy named for one of our stories, kept on this device only: the people chosen, and those left
     * out of our contacts. Null when it names no one.
     */
    static String people(java.util.Collection<Long> chosen, java.util.Collection<Long> excluded) {
        if (chosen.isEmpty() && excluded.isEmpty()) {
            return null;
        }
        try {
            JSONObject json = new JSONObject();
            json.put("u", new JSONArray(chosen));
            json.put("x", new JSONArray(excluded));
            return json.toString();
        } catch (JSONException e) {
            return null;
        }
    }

    /** The people of one list kept by {@link #people}, or none when it does not read. */
    private static ArrayList<Long> peopleOf(String people, String list) {
        ArrayList<Long> ids = new ArrayList<>();
        try {
            JSONArray array = people == null ? null : new JSONObject(people).optJSONArray(list);
            for (int i = 0; array != null && i < array.length() && i < MAX_PEOPLE; i++) {
                long id = array.optLong(i, 0);
                if (id > 0) {
                    ids.add(id);
                }
            }
        } catch (JSONException e) {
            ids.clear();
        }
        return ids;
    }

    /**
     * The privacy Telegram shows on a story: who it was for, by kind, and on our own, from {@code people}, who was
     * chosen or left out, so Telegram's privacy screen shows them again.
     */
    static List<TLRPC.PrivacyRule> privacyOf(Story story, String people) {
        ArrayList<TLRPC.PrivacyRule> rules = new ArrayList<>();
        if (AUDIENCE_CLOSE_FRIENDS.equals(story.audience)) {
            rules.add(new TLRPC.TL_privacyValueAllowCloseFriends());
        } else if (AUDIENCE_SELECTED.equals(story.audience)) {
            TLRPC.TL_privacyValueAllowUsers allowed = new TLRPC.TL_privacyValueAllowUsers();
            allowed.users.addAll(peopleOf(people, "u"));
            rules.add(allowed);
        } else {
            rules.add(new TLRPC.TL_privacyValueAllowContacts());
            ArrayList<Long> excluded = peopleOf(people, "x");
            if (!excluded.isEmpty()) {
                TLRPC.TL_privacyValueDisallowUsers disallowed = new TLRPC.TL_privacyValueDisallowUsers();
                disallowed.users.addAll(excluded);
                rules.add(disallowed);
            }
        }
        return rules;
    }

    /**
     * Telegram's story, without its media, which the caller adds from the file. {@code people} is what
     * {@link #people} kept for one of our own stories, or null.
     */
    static TL_stories.TL_storyItem toTl(Story story, int id, int date, long ownerId, boolean out, String people) {
        TL_stories.TL_storyItem item = new TL_stories.TL_storyItem();
        item.id = id;
        item.date = date;
        item.expire_date = date + story.period;
        item.pinned = story.pinned;
        item.noforwards = story.noforwards;
        item.close_friends = AUDIENCE_CLOSE_FRIENDS.equals(story.audience);
        item.contacts = AUDIENCE_CONTACTS.equals(story.audience);
        item.selected_contacts = AUDIENCE_SELECTED.equals(story.audience);
        item.out = out;
        item.caption = story.caption;
        item.entities.addAll(story.entities);
        item.media_areas.addAll(story.areas);
        item.privacy.addAll(privacyOf(story, out ? people : null));
        TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
        from.user_id = ownerId;
        item.from_id = from;
        item.dialogId = ownerId;
        // Caption, formatting, privacy, areas and sender, as Telegram's own parser would mark them.
        item.flags = TLObject.FLAG_0 | TLObject.FLAG_1 | TLObject.FLAG_2 | TLObject.FLAG_14 | TLObject.FLAG_18;
        return item;
    }
}
