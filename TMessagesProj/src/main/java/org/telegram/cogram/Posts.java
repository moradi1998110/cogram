package org.telegram.cogram;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import eu.siacs.conversations.xml.Element;

/**
 * Posts, kept on the XMPP server with PubSub (XEP-0060): each person's posts are the items of the node
 * {@value #NODE} of their account (XEP-0163), as Atom entries (XEP-0277):
 * <pre>
 * &lt;entry xmlns='http://www.w3.org/2005/Atom'&gt;
 *   &lt;published&gt;2026-12-09T10:00:00Z&lt;/published&gt;  &lt;updated&gt;…&lt;/updated&gt;
 *   &lt;content type='text'&gt;the caption&lt;/content&gt;
 *   &lt;link rel='enclosure' href='aesgcm://…#key' type='image/jpeg' length='…'/&gt;   one per picture or video
 *   &lt;post xmlns='urn:phogram:posts:0' comments='0'&gt;
 *     &lt;media w='1080' h='1350' d='12000'/&gt;   the size of each enclosure, in order
 *     &lt;e t='b' o='0' l='4'/&gt;                  the caption's formatting (see Stories#entityOf)
 *   &lt;/post&gt;
 * &lt;/entry&gt;
 * </pre>
 * Any other client sees the text and the links. Everything read from an item comes from another person, so each
 * field is checked against strict limits and anything unknown is left out.
 */
final class Posts {

    static final String NODE = "urn:xmpp:microblog:0";
    static final String COMMENTS_PREFIX = NODE + ":comments/";
    static final String LIKES_PREFIX = "urn:phogram:likes:0/";
    static final String ATOM = "http://www.w3.org/2005/Atom";
    static final String NAMESPACE = "urn:phogram:posts:0";

    /**
     * The feed, shown as a broadcast channel whose posts carry their authors' names and pictures (Telegram's
     * signature profiles), and each person's own posts, a channel of theirs; ours is where we post. Their ids are far
     * from any person's (see XmppIdMap) and from the assistant's.
     */
    static final long FEED_ID = 9_000_000_001L;
    /** Telegram's discussion group of every posts channel, where each post's comments are its thread. */
    static final long DISCUSSION_ID = 9_000_000_002L;
    private static final long PERSONAL_BASE = 9_100_000_000L;
    private static final long PERSONAL_MAX = 999_999_999L;

    static final int MAX_MEDIA = 10;
    static final int MAX_COMMENT = 2048;
    static final int MAX_TEXT = 4096;
    static final int MAX_VIDEO_MS = 10 * 60 * 1000;
    static final long MAX_FILE_BYTES = 100L * 1024 * 1024;
    /** The backend's settings file, where the Posts settings page keeps its own choices too. */
    static final String SETTINGS = "cogram_xmpp";
    /** Whether our contacts are followed at once (on unless turned off in the Posts settings). */
    static final String AUTO_FOLLOW = "posts_auto_follow";
    private static final int MAX_ENTITIES = 100;
    private static final int MAX_URL = 2048;
    private static final int MAX_SIDE = 10000;
    // A picture's or video's preview: a small JPEG, shown blurred while the file comes.
    static final int MAX_THUMB_BYTES = 4096;
    // The kind Telegram is given the preview as, apart from the sizes of the file itself.
    static final String THUMB_TYPE = "c";
    // The feed's first page asked with this hash is fetched from the server now (pulled down), not from what is kept.
    static final long REFRESH = 0x50686f67L;
    // The same, asking the server only whether there is anything newer (see XmppPosts#catchUp).
    static final long CHECK = REFRESH + 1;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{8,64}");
    // An aesgcm link's key: a 12 or 16 byte nonce and a 32 byte key, in hex.
    private static final Pattern AESGCM_KEY = Pattern.compile("[0-9a-fA-F]{88}|[0-9a-fA-F]{96}");
    private static final String[] MIME_TYPES = {"image/jpeg", "image/png", "image/webp", "video/mp4"};

    private Posts() {
    }

    /** One picture or video of a post: where it is, and what the post says of it. */
    static final class Media {
        String url;
        String mime;
        long size;
        int width;
        int height;
        int durationMs;
        // A small JPEG of it, or null.
        byte[] thumb;

        boolean isVideo() {
            return mime.startsWith("video/");
        }
    }

    /** A post as an item says it. Whose it is comes from the node it is in, never from the item. */
    static final class Post {
        String id;
        int published;
        int updated;
        String text = "";
        boolean comments = true;
        final List<TLRPC.MessageEntity> entities = new ArrayList<>();
        final List<Media> media = new ArrayList<>();
    }

    /** The channel of a person's own posts. */
    static long channelOf(long peerId) {
        return PERSONAL_BASE + peerId;
    }

    /** Whose posts a channel holds: 0 for the feed, a peer id for a person's own, or -1 for any other channel. */
    static long ownerOf(long channelId) {
        if (channelId == FEED_ID) {
            return 0;
        }
        long peer = channelId - PERSONAL_BASE;
        return peer > 0 && peer <= PERSONAL_MAX ? peer : -1;
    }

    /**
     * A posts channel as Telegram is given it: the feed, or a person's own, which only its owner posts in (ours shows
     * Telegram's composer).
     */
    static TLRPC.TL_channel chat(long channelId, String title, boolean ours) {
        TLRPC.TL_channel chat = new TLRPC.TL_channel();
        chat.id = channelId;
        chat.access_hash = channelId;
        chat.title = title;
        chat.broadcast = true;
        chat.signatures = true;
        chat.signature_profiles = true;
        chat.creator = ours;
        chat.photo = new TLRPC.TL_chatPhotoEmpty();
        return chat;
    }

    static TLRPC.TL_channel feedChat() {
        return chat(FEED_ID, org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.PhogramPostsTab), false);
    }

    /** The discussion group the comments of every post are threads of. */
    static TLRPC.TL_channel discussionChat() {
        TLRPC.TL_channel chat = new TLRPC.TL_channel();
        chat.id = DISCUSSION_ID;
        chat.access_hash = DISCUSSION_ID;
        chat.title = org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.PhogramComments);
        chat.megagroup = true;
        chat.photo = new TLRPC.TL_chatPhotoEmpty();
        // Anyone may write a comment, which is text; Telegram takes a group without these rights as closed to them.
        TLRPC.TL_chatBannedRights rights = new TLRPC.TL_chatBannedRights();
        rights.send_media = rights.send_stickers = rights.send_gifs = rights.send_games = rights.send_inline = true;
        rights.send_polls = rights.send_photos = rights.send_videos = rights.send_roundvideos = rights.send_audios = true;
        rights.send_voices = rights.send_docs = rights.change_info = rights.invite_users = rights.pin_messages = true;
        rights.manage_topics = true;
        chat.default_banned_rights = rights;
        chat.flags |= TLObject.FLAG_18;
        return chat;
    }

    /** A comment as its item says it: the text and when it was written. Who wrote it comes from the server. */
    static final class Comment {
        String id;
        int published;
        String text;
    }

    /** The item for a comment of ours: an Atom entry with its text and time, as XEP-0277 writes comments. */
    static Element commentEntry(String text, int published) {
        Element entry = new Element("entry", ATOM);
        entry.addChild("published", ATOM).setContent(Instant.ofEpochSecond(published).toString());
        Element content = entry.addChild("content", ATOM);
        content.setAttribute("type", "text");
        content.setContent(text);
        return entry;
    }

    /** The comment an item holds, or null when it is no comment Phogram shows: no text, too long a text, no time. */
    static Comment parseComment(String itemId, Element entry, int now) {
        if (!isId(itemId) || entry == null || !"entry".equals(entry.getName()) || !ATOM.equals(entry.getNamespace())) {
            return null;
        }
        Comment comment = new Comment();
        comment.id = itemId;
        comment.published = Math.min(time(content(entry, "published", ATOM)), now);
        String text = content(entry, "content", ATOM);
        comment.text = text == null ? "" : text.trim();
        return comment.published > 0 && !comment.text.isEmpty() && comment.text.length() <= MAX_COMMENT ? comment : null;
    }

    /** A file Telegram uploaded for a post of ours, before it goes to the server. */
    static final class Upload {
        final java.io.File file;
        final String mime;
        final boolean photo;
        final List<TLRPC.DocumentAttribute> attributes;
        final long randomId;

        Upload(java.io.File file, String mime, boolean photo, List<TLRPC.DocumentAttribute> attributes, long randomId) {
            this.file = file;
            this.mime = mime;
            this.photo = photo;
            this.attributes = attributes;
            this.randomId = randomId;
        }
    }

    static boolean isId(String id) {
        return id != null && ID.matcher(id).matches();
    }

    /** The post an item holds, or null when it is not one Phogram shows: no media, or anything outside the limits. */
    static Post parse(String itemId, Element entry, int now) {
        if (!isId(itemId) || entry == null || !"entry".equals(entry.getName()) || !ATOM.equals(entry.getNamespace())) {
            return null;
        }
        Post post = new Post();
        post.id = itemId;
        // A time set by the sender is never later than now, so a post cannot stay on top.
        post.published = Math.min(time(content(entry, "published", ATOM)), now);
        post.updated = Math.max(post.published, Math.min(time(content(entry, "updated", ATOM)), now));
        if (post.published <= 0) {
            return null;
        }
        String text = content(entry, "content", ATOM);
        post.text = text == null ? "" : text;
        if (post.text.length() > MAX_TEXT) {
            return null;
        }
        Element extra = entry.findChild("post", NAMESPACE);
        post.comments = extra == null || !"0".equals(extra.getAttribute("comments"));
        List<Element> sizes = new ArrayList<>();
        for (Element child : extra == null ? new ArrayList<Element>() : extra.getChildren()) {
            if ("media".equals(child.getName()) && sizes.size() < MAX_MEDIA) {
                sizes.add(child);
            } else if ("e".equals(child.getName()) && post.entities.size() < MAX_ENTITIES) {
                TLRPC.MessageEntity entity = Stories.entityOf(child.getAttribute("t") == null ? "" : child.getAttribute("t"),
                        number(child.getAttribute("o")), number(child.getAttribute("l")), child.getAttribute("u"), post.text.length());
                if (entity != null) {
                    post.entities.add(entity);
                }
            }
        }
        for (Element child : entry.getChildren()) {
            if (!"link".equals(child.getName()) || !"enclosure".equals(child.getAttribute("rel"))) {
                continue;
            }
            int index = post.media.size();
            Media media = media(child, index < sizes.size() ? sizes.get(index) : null);
            // A post is its pictures and videos as a whole: one that does not check out is not shown in part.
            if (media == null || index >= MAX_MEDIA) {
                return null;
            }
            post.media.add(media);
        }
        return post.media.isEmpty() && post.text.trim().isEmpty() ? null : post;
    }

    /** A preview from its text: a small JPEG, or null for anything else, which leaves the post without it. */
    private static byte[] thumb(String base64) {
        if (base64 == null || base64.isEmpty() || base64.length() > MAX_THUMB_BYTES * 4 / 3 + 4) {
            return null;
        }
        try {
            byte[] bytes = android.util.Base64.decode(base64, android.util.Base64.NO_WRAP);
            boolean jpeg = bytes.length > 3 && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xD8 && bytes[2] == (byte) 0xFF;
            return jpeg && bytes.length <= MAX_THUMB_BYTES ? bytes : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Media media(Element link, Element size) {
        Media media = new Media();
        media.url = link.getAttribute("href");
        media.mime = link.getAttribute("type") == null ? "" : link.getAttribute("type").toLowerCase(Locale.ROOT);
        media.size = longNumber(link.getAttribute("length"));
        if (!isMediaUrl(media.url) || !isMediaType(media.mime) || media.size < 0 || media.size > MAX_FILE_BYTES || size == null) {
            return null;
        }
        media.width = number(size.getAttribute("w"));
        media.height = number(size.getAttribute("h"));
        media.durationMs = media.isVideo() ? number(size.getAttribute("d")) : 0;
        media.thumb = thumb(size.getAttribute("t"));
        if (media.width < 1 || media.width > MAX_SIDE || media.height < 1 || media.height > MAX_SIDE
                || media.durationMs < 0 || media.durationMs > MAX_VIDEO_MS) {
            return null;
        }
        return media;
    }

    /** The item for a post of ours, or null when a receiver would not read it back. */
    static Element entry(Post post) {
        Element entry = new Element("entry", ATOM);
        entry.addChild("published", ATOM).setContent(Instant.ofEpochSecond(post.published).toString());
        entry.addChild("updated", ATOM).setContent(Instant.ofEpochSecond(Math.max(post.updated, post.published)).toString());
        Element content = entry.addChild("content", ATOM);
        content.setAttribute("type", "text");
        content.setContent(post.text);
        Element extra = new Element("post", NAMESPACE);
        if (!post.comments) {
            extra.setAttribute("comments", "0");
        }
        for (Media media : post.media) {
            Element link = entry.addChild("link", ATOM);
            link.setAttribute("rel", "enclosure");
            link.setAttribute("href", media.url);
            link.setAttribute("type", media.mime);
            link.setAttribute("length", media.size);
            Element size = extra.addChild("media");
            size.setAttribute("w", media.width);
            size.setAttribute("h", media.height);
            if (media.isVideo()) {
                size.setAttribute("d", media.durationMs);
            }
            if (media.thumb != null) {
                size.setAttribute("t", android.util.Base64.encodeToString(media.thumb, android.util.Base64.NO_WRAP));
            }
        }
        for (TLRPC.MessageEntity entity : post.entities) {
            String type = Stories.entityType(entity);
            if (type == null || extra.getChildren().size() >= MAX_MEDIA + MAX_ENTITIES) {
                continue;
            }
            Element e = extra.addChild("e");
            e.setAttribute("t", type);
            e.setAttribute("o", entity.offset);
            e.setAttribute("l", entity.length);
            if ("tu".equals(type)) {
                e.setAttribute("u", entity.url);
            }
        }
        entry.addChild(extra);
        return parse(post.id, entry, Math.max(post.updated, post.published)) != null ? entry : null;
    }

    /** A post as this device keeps it (see XmppIdMap), from one {@link #parse} accepted. */
    static String json(Post post) {
        try {
            JSONObject json = new JSONObject();
            json.put("id", post.id);
            json.put("p", post.published);
            json.put("u", post.updated);
            json.put("t", post.text);
            json.put("c", post.comments);
            JSONArray media = new JSONArray();
            for (Media item : post.media) {
                media.put(new JSONObject().put("url", item.url).put("m", item.mime).put("s", item.size)
                        .put("w", item.width).put("h", item.height).put("d", item.durationMs)
                        .put("t", item.thumb == null ? "" : android.util.Base64.encodeToString(item.thumb, android.util.Base64.NO_WRAP)));
            }
            json.put("m", media);
            JSONArray entities = new JSONArray();
            for (TLRPC.MessageEntity entity : post.entities) {
                String type = Stories.entityType(entity);
                if (type != null) {
                    entities.put(new JSONObject().put("t", type).put("o", entity.offset).put("l", entity.length)
                            .put("u", "tu".equals(type) ? entity.url : ""));
                }
            }
            json.put("e", entities);
            return json.toString();
        } catch (JSONException e) {
            return null;
        }
    }

    /** A post kept by {@link #json}, checked again as when it was read, or null. */
    static Post fromJson(String text) {
        try {
            JSONObject json = new JSONObject(text);
            Post post = new Post();
            post.id = json.optString("id", "");
            post.published = json.optInt("p", 0);
            post.updated = json.optInt("u", post.published);
            post.text = json.optString("t", "");
            post.comments = json.optBoolean("c", true);
            JSONArray media = json.optJSONArray("m");
            for (int i = 0; media != null && i < media.length() && i < MAX_MEDIA; i++) {
                JSONObject item = media.getJSONObject(i);
                Media one = new Media();
                one.url = item.optString("url", "");
                one.mime = item.optString("m", "");
                one.size = item.optLong("s", -1);
                one.width = item.optInt("w", 0);
                one.height = item.optInt("h", 0);
                one.durationMs = item.optInt("d", 0);
                one.thumb = thumb(item.optString("t", ""));
                post.media.add(one);
            }
            JSONArray entities = json.optJSONArray("e");
            for (int i = 0; entities != null && i < entities.length() && i < MAX_ENTITIES; i++) {
                JSONObject item = entities.getJSONObject(i);
                TLRPC.MessageEntity entity = Stories.entityOf(item.optString("t", ""), item.optInt("o", -1), item.optInt("l", -1),
                        item.optString("u", ""), post.text.length());
                if (entity != null) {
                    post.entities.add(entity);
                }
            }
            return isValid(post) ? post : null;
        } catch (JSONException e) {
            return null;
        }
    }

    /** Whether a post keeps every limit {@link #parse} sets. */
    private static boolean isValid(Post post) {
        if (!isId(post.id) || post.published <= 0 || post.text.length() > MAX_TEXT || post.media.isEmpty() && post.text.trim().isEmpty()
                || post.media.size() > MAX_MEDIA) {
            return false;
        }
        for (Media media : post.media) {
            if (!isMediaUrl(media.url) || !isMediaType(media.mime) || media.size < 0 || media.size > MAX_FILE_BYTES
                    || media.width < 1 || media.width > MAX_SIDE || media.height < 1 || media.height > MAX_SIDE
                    || media.durationMs < 0 || media.durationMs > (media.isVideo() ? MAX_VIDEO_MS : 0)) {
                return false;
            }
        }
        return true;
    }

    /** The text of a child element in this namespace, or null when there is none. */
    static String content(Element parent, String name, String namespace) {
        Element child = parent.findChild(name, namespace);
        return child == null ? null : child.getContent();
    }

    /** A link a post's media may have: to a file uploaded encrypted (aesgcm, with its key), or over https. */
    static boolean isMediaUrl(String url) {
        if (url == null || url.isEmpty() || url.length() > MAX_URL) {
            return false;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.startsWith("aesgcm://")) {
            int hash = url.indexOf('#');
            return hash > 0 && AESGCM_KEY.matcher(url.substring(hash + 1)).matches();
        }
        return lower.startsWith("https://");
    }

    static boolean isMediaType(String mime) {
        for (String allowed : MIME_TYPES) {
            if (allowed.equals(mime)) {
                return true;
            }
        }
        return false;
    }

    /** Seconds since 1970 of an Atom time, or 0 when there is none or it does not read. */
    private static int time(String text) {
        if (text == null || text.length() > 40) {
            return 0;
        }
        try {
            long seconds = Instant.parse(text.trim()).getEpochSecond();
            return seconds > 0 && seconds < Integer.MAX_VALUE ? (int) seconds : 0;
        } catch (DateTimeParseException e) {
            return 0;
        }
    }

    private static int number(String text) {
        long value = longNumber(text);
        return value < 0 || value > Integer.MAX_VALUE ? -1 : (int) value;
    }

    private static long longNumber(String text) {
        if (text == null || text.isEmpty() || text.length() > 12) {
            return -1;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
