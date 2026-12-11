package org.telegram.cogram;

import org.telegram.messenger.FileLog;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Contact;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.manager.DiscoManager;
import im.conversations.android.xmpp.model.disco.info.InfoQuery;
import im.conversations.android.xmpp.IqErrorException;
import im.conversations.android.xmpp.model.stanza.Iq;
import im.conversations.android.xmpp.model.stanza.Message;

/**
 * Posts on the XMPP server (see {@link Posts}): publishes and deletes ours, follows people by subscribing to their
 * posts node (not to their presence, so a follower never sees them online), fetches the posts of those we follow and
 * keeps every post read in {@link XmppIdMap}. The server pushes new posts of the people we follow as events.
 * Every request waits for the server's answer, so it is called off the engine's and the UI's threads.
 */
final class XmppPosts {

    /** What the backend knows that posts need. */
    interface Host {
        /** The signed-in account, or null while there is none. */
        Account account();

        long selfId();

        /** The peer id of a person by their bare address, made on first use. */
        long peerId(String bareJid);

        /** A person's bare address by their peer id, or null. */
        String jid(long peerId);

        int now();

        /** Posts were read or deleted here; the gateway tells Telegram. */
        void postsChanged();
    }

    static final String PUBSUB = "http://jabber.org/protocol/pubsub";
    private static final String PUBSUB_EVENT = PUBSUB + "#event";
    private static final String PUBSUB_OWNER = PUBSUB + "#owner";
    private static final String PUBSUB_ERRORS = PUBSUB + "#errors";
    private static final String DATA = "jabber:x:data";
    private static final String RSM = "http://jabber.org/protocol/rsm";
    /** Our own list of the people we follow, which only we can read, so our other devices know it too. */
    static final String FOLLOWING_NODE = "urn:phogram:following:0";
    private static final long TIMEOUT_SECONDS = 20;
    static final int PAGE = 20;
    private static final int MAX_FOLLOWING = 5000;
    private static final int MAX_COMMENTS = 1000;

    private final XmppIdMap ids;
    private final Host host;
    /** Posts the server pushed, new or changed, and those it said were deleted, until the next sync takes them. */
    final ConcurrentLinkedQueue<XmppIdMap.PostRow> arrived = new ConcurrentLinkedQueue<>();
    final ConcurrentLinkedQueue<XmppIdMap.PostRow> deleted = new ConcurrentLinkedQueue<>();
    // Comments new here, and the ids of those deleted, since the backend last told Telegram.
    final ConcurrentLinkedQueue<XmppIdMap.CommentRow> commentsArrived = new ConcurrentLinkedQueue<>();
    final ConcurrentLinkedQueue<Integer> commentsGone = new ConcurrentLinkedQueue<>();
    // Where each person's older posts go on from on the server; "" once all are read.
    private final Map<Long, String> older = new java.util.concurrent.ConcurrentHashMap<>();

    XmppPosts(XmppIdMap ids, Host host) {
        this.ids = ids;
        this.host = host;
    }

    // Events the server pushes (see PubSubManager.appEvents).

    /**
     * Reads a PubSub event: a post of someone we follow, or of ours from another of our devices, and changes to our
     * list of people we follow. Any other node, and anyone we do not follow, is left alone.
     */
    void onEvent(Account account, Message message) {
        // Called on the engine's thread, so it takes no lock of the backend: the account is known by its address.
        Jid from = message.getFrom();
        Element event = message.findChild("event", PUBSUB_EVENT);
        Element items = event == null ? null : event.findChild("items", PUBSUB_EVENT);
        Element subscription = event == null ? null : event.findChild("subscription", PUBSUB_EVENT);
        if (account == null || from == null || !from.isBareJid() || items == null && subscription == null
                || host.peerId(account.getJid().asBareJid().toString()) != host.selfId()) {
            return;
        }
        if (items == null) {
            onSubscription(from, subscription);
            return;
        }
        String node = items.getAttribute("node");
        boolean self = from.equals(account.getJid().asBareJid());
        boolean changed;
        if (node != null && node.startsWith(Posts.COMMENTS_PREFIX)) {
            // Only from the server's own PubSub service, where comments are.
            if (!from.equals(pubsubService())) {
                FileLog.d("cogram: comments event ignored: not from the pubsub service");
                return;
            }
            changed = readComments(node.substring(Posts.COMMENTS_PREFIX.length()), items);
            FileLog.d("cogram: comments event, " + items.getChildren().size() + " items, taken: " + changed);
        } else if (Posts.NODE.equals(node)) {
            long owner = host.peerId(from.toString());
            Boolean requested = ids.follows().get(owner);
            if (!self && (requested == null || requested)) {
                FileLog.d("cogram: posts event ignored: not followed");
                return;
            }
            changed = readItems(self ? host.selfId() : owner, items, PUBSUB_EVENT);
            FileLog.d("cogram: posts event, " + items.getChildren().size() + " items, taken: " + changed);
        } else if (FOLLOWING_NODE.equals(node) && self) {
            changed = readFollowing(items, PUBSUB_EVENT, false);
        } else {
            return;
        }
        if (changed) {
            host.postsChanged();
        }
    }

    /** A private account's owner agreed to our request to follow, or ended our following. */
    private void onSubscription(Jid from, Element subscription) {
        if (!Posts.NODE.equals(subscription.getAttribute("node"))) {
            return;
        }
        long owner = host.peerId(from.toString());
        if (!ids.follows().containsKey(owner)) {
            return;
        }
        String state = subscription.getAttribute("subscription");
        if ("subscribed".equals(state)) {
            ids.putFollow(owner, false);
        } else if ("none".equals(state)) {
            ids.deleteFollow(owner);
        } else {
            return;
        }
        host.postsChanged();
    }

    /**
     * Keeps the posts an items element carries and forgets those it retracts. Returns whether any changed. Those an
     * event pushed wait in {@link #arrived} and {@link #deleted}, for Telegram to see them in a feed already open.
     */
    private boolean readItems(long owner, Element items, String namespace) {
        boolean live = namespace.equals(PUBSUB_EVENT);
        boolean changed = false;
        int now = host.now();
        int read = 0;
        for (Element child : items.getChildren()) {
            // A server that pages nothing could send a whole node at once; only a page's worth is read.
            if (++read > PAGE * 2) {
                break;
            }
            if ("item".equals(child.getName())) {
                Posts.Post post = Posts.parse(child.getAttribute("id"), child.findChild("entry", Posts.ATOM), now);
                String body = post == null ? null : Posts.json(post);
                XmppIdMap.PostRow row = body == null ? null : ids.putPost(owner, post.id, post.published, post.updated, body);
                if (row != null && live) {
                    arrived.add(row);
                }
                changed |= row != null;
            } else if ("retract".equals(child.getName()) && live) {
                String item = child.getAttribute("id");
                XmppIdMap.PostRow row = Posts.isId(item) ? ids.post(owner, item) : null;
                if (row != null && ids.deletePost(owner, item) != 0) {
                    deleted.add(row);
                    changed = true;
                }
            }
        }
        return changed;
    }

    /**
     * Takes our list of followed people from its node: all of it ({@code whole}, from a fetch, which replaces the
     * list here), or what an event adds and retracts.
     */
    private boolean readFollowing(Element items, String namespace, boolean whole) {
        Map<Long, Boolean> known = ids.follows();
        List<Long> listed = new ArrayList<>();
        for (Element child : items.getChildren()) {
            Jid jid = Jid.ofOrInvalid(child.getAttribute("id"));
            if (jid instanceof Jid.Invalid || !jid.isBareJid() || listed.size() >= MAX_FOLLOWING) {
                continue;
            }
            long peer = host.peerId(jid.toString());
            if ("item".equals(child.getName())) {
                listed.add(peer);
                Element follow = child.findChild("follow", FOLLOWING_NODE);
                if (!known.containsKey(peer)) {
                    ids.putFollow(peer, follow != null && "requested".equals(Posts.content(follow, "state", FOLLOWING_NODE)));
                }
            } else if ("retract".equals(child.getName()) && namespace.equals(PUBSUB_EVENT)) {
                ids.deleteFollow(peer);
            }
        }
        if (whole) {
            for (long peer : known.keySet()) {
                if (!listed.contains(peer)) {
                    ids.deleteFollow(peer);
                }
            }
        }
        return true;
    }

    // Requests.

    /**
     * Fetches a person's posts, newest first, {@link #PAGE} at a time: the newest with no {@code before}, else those
     * older than the page that answered with it. Keeps them, and returns the paging mark for the next older page, or
     * null when there is none or the request failed.
     */
    String fetch(long owner, String before) {
        String jid = owner == host.selfId() ? self() : host.jid(owner);
        if (jid == null) {
            return null;
        }
        Iq request = new Iq(Iq.Type.GET);
        request.setTo(Jid.of(jid));
        Element pubsub = request.addChild("pubsub", PUBSUB);
        pubsub.addChild("items").setAttribute("node", Posts.NODE);
        Element set = pubsub.addChild("set", RSM);
        set.addChild("max").setContent(String.valueOf(PAGE));
        if (before != null) {
            set.addChild("before").setContent(before);
        } else {
            set.addChild("before");
        }
        Iq response = send(request);
        Element answer = response == null ? null : response.findChild("pubsub", PUBSUB);
        Element items = answer == null ? null : answer.findChild("items", PUBSUB);
        if (items == null) {
            return null;
        }
        if (readItems(owner, items, PUBSUB)) {
            host.postsChanged();
        }
        Element page = answer.findChild("set", RSM);
        String first = page == null ? null : Posts.content(page, "first", RSM);
        String next = items.getChildren().size() < PAGE || first == null || first.length() > 256 ? null : first;
        // A newest page sets where older ones start only the first time; an older page moves it on.
        if (before == null) {
            older.putIfAbsent(owner, next == null ? "" : next);
        } else {
            older.put(owner, next == null ? "" : next);
        }
        return next;
    }

    /**
     * Fetches a page of someone's posts older than those read so far, as the feed or their channel is scrolled
     * down. Returns false once all their posts are read (no request then).
     */
    boolean fetchOlder(long owner) {
        String cursor = older.get(owner);
        if ("".equals(cursor)) {
            return false;
        }
        fetch(owner, cursor);
        return true;
    }

    /**
     * Publishes or updates a post of ours. A new post with comments first gets its comments node, which we own, so
     * we can delete any comment on it; without one it goes without comments. Returns whether the server took it.
     */
    boolean publish(Posts.Post post) {
        String jid = self();
        if (jid == null) {
            return false;
        }
        if (post.comments && ids.post(host.selfId(), post.id) == null) {
            post.comments = createCommentsNode(post.id);
        }
        Element entry = Posts.entry(post);
        if (entry == null) {
            return false;
        }
        Iq request = new Iq(Iq.Type.SET);
        Element pubsub = request.addChild("pubsub", PUBSUB);
        Element publish = pubsub.addChild("publish");
        publish.setAttribute("node", Posts.NODE);
        publish.addChild("item").setAttribute("id", post.id).addChild(entry);
        // Readable by the server's users (it talks to no other server), or by the followers we approved for a private
        // account; kept, not just the latest.
        String access = accessModel();
        nodeForm(pubsub.addChild("publish-options"), PUBSUB + "#publish-options", access);
        if (sendWithConfiguration(request, Posts.NODE, access) == null) {
            return false;
        }
        String body = Posts.json(post);
        if (body != null && ids.putPost(host.selfId(), post.id, post.published, post.updated, body) != null) {
            host.postsChanged();
        }
        return true;
    }

    /** Deletes a post of ours, for everyone who has it. Returns whether the server took it. */
    boolean delete(String item) {
        if (!Posts.isId(item) || self() == null) {
            return false;
        }
        Iq request = new Iq(Iq.Type.SET);
        Element retract = request.addChild("pubsub", PUBSUB).addChild("retract");
        retract.setAttribute("node", Posts.NODE);
        retract.setAttribute("notify", "true");
        retract.addChild("item").setAttribute("id", item);
        if (send(request) == null) {
            return false;
        }
        if (ids.deletePost(host.selfId(), item) != 0) {
            host.postsChanged();
        }
        return true;
    }

    /**
     * Follows someone: subscribes to their posts node, and adds them to our list for our other devices. Returns
     * whether it is done; a private account's owner has to agree first, which keeps it as requested.
     */
    boolean follow(long peer) {
        String jid = host.jid(peer);
        String self = self();
        if (jid == null || self == null || peer == host.selfId()) {
            return false;
        }
        Iq request = new Iq(Iq.Type.SET);
        request.setTo(Jid.of(jid));
        Element subscribe = request.addChild("pubsub", PUBSUB).addChild("subscribe");
        subscribe.setAttribute("node", Posts.NODE);
        subscribe.setAttribute("jid", self);
        Iq response = send(request);
        Element answer = response == null ? null : response.findChild("pubsub", PUBSUB);
        Element subscription = answer == null ? null : answer.findChild("subscription", PUBSUB);
        if (subscription == null) {
            return false;
        }
        boolean requested = "pending".equals(subscription.getAttribute("subscription"));
        ids.putFollow(peer, requested);
        putFollowing(jid, requested);
        host.postsChanged();
        if (!requested) {
            fetch(peer, null);
        }
        return true;
    }

    /** Stops following someone, or takes back a request to. Their posts stay here only as far as Telegram shows them. */
    boolean unfollow(long peer) {
        String jid = host.jid(peer);
        String self = self();
        if (jid == null || self == null) {
            return false;
        }
        Iq request = new Iq(Iq.Type.SET);
        request.setTo(Jid.of(jid));
        Element unsubscribe = request.addChild("pubsub", PUBSUB).addChild("unsubscribe");
        unsubscribe.setAttribute("node", Posts.NODE);
        unsubscribe.setAttribute("jid", self);
        send(request);
        ids.deleteFollow(peer);
        Iq retract = new Iq(Iq.Type.SET);
        Element item = retract.addChild("pubsub", PUBSUB).addChild("retract");
        item.setAttribute("node", FOLLOWING_NODE);
        item.setAttribute("notify", "true");
        item.addChild("item").setAttribute("id", jid);
        send(retract);
        host.postsChanged();
        return true;
    }

    /** Reads our list of followed people from its node, which our other devices may have changed. */
    void syncFollowing() {
        String jid = self();
        if (jid == null) {
            return;
        }
        Iq request = new Iq(Iq.Type.GET);
        request.setTo(Jid.of(jid));
        request.addChild("pubsub", PUBSUB).addChild("items").setAttribute("node", FOLLOWING_NODE);
        Iq response = send(request);
        Element answer = response == null ? null : response.findChild("pubsub", PUBSUB);
        Element items = answer == null ? null : answer.findChild("items", PUBSUB);
        if (items != null && readFollowing(items, PUBSUB, true)) {
            host.postsChanged();
        }
    }

    /** Fetches the newest posts of everyone we follow, one person at a time, after a sign-in or a long time away. */
    void catchUp() {
        for (Map.Entry<Long, Boolean> follow : ids.follows().entrySet()) {
            if (!follow.getValue() && host.account() != null) {
                fetch(follow.getKey(), null);
            }
        }
        fetch(host.selfId(), null);
    }

    // Comments: each post's comments are the items of a node of the server's PubSub service, which the post's author
    // made and owns. Anyone who reads the post may comment; the server names who wrote each item ("publisher"), and a
    // comment is shown only with that name, so no one can write as another.

    /** The server's PubSub service, where comments are, or null when it has none. */
    private Jid pubsubService() {
        Account account = host.account();
        DiscoManager disco = account == null ? null : account.getXmppConnection().getManager(DiscoManager.class);
        if (disco == null) {
            return null;
        }
        for (Map.Entry<Jid, InfoQuery> item : disco.findDiscoItemsByFeature(PUBSUB).entrySet()) {
            if (item.getValue().hasIdentityWithCategoryAndType("pubsub", "service")) {
                return item.getKey();
            }
        }
        return null;
    }

    /** Makes the comments node of a new post of ours. Returns whether it is there. */
    private boolean createCommentsNode(String post) {
        Jid service = pubsubService();
        if (service == null) {
            return false;
        }
        Iq request = new Iq(Iq.Type.SET);
        request.setTo(service);
        Element pubsub = request.addChild("pubsub", PUBSUB);
        pubsub.addChild("create").setAttribute("node", Posts.COMMENTS_PREFIX + post);
        Element form = pubsub.addChild("configure").addChild("x", DATA);
        form.setAttribute("type", "submit");
        Element type = form.addChild("field");
        type.setAttribute("var", "FORM_TYPE");
        type.setAttribute("type", "hidden");
        type.addChild("value").setContent(PUBSUB + "#node_config");
        // Read and written by the server's users; each item names its writer.
        field(form, "pubsub#access_model", "open");
        field(form, "pubsub#publish_model", "open");
        field(form, "pubsub#itemreply", "publisher");
        field(form, "pubsub#persist_items", "true");
        field(form, "pubsub#max_items", String.valueOf(MAX_COMMENTS));
        field(form, "pubsub#notify_retract", "true");
        return send(request) != null;
    }

    /**
     * Fetches a post's comments and keeps them, forgetting those deleted since. Only items the server says who wrote
     * are taken. Returns whether the request succeeded.
     */
    boolean fetchComments(long owner, String post) {
        Jid service = pubsubService();
        if (service == null || !Posts.isId(post)) {
            return false;
        }
        Iq request = new Iq(Iq.Type.GET);
        request.setTo(service);
        Element items = request.addChild("pubsub", PUBSUB).addChild("items");
        items.setAttribute("node", Posts.COMMENTS_PREFIX + post);
        items.setAttribute("max_items", MAX_COMMENTS);
        Iq response = send(request);
        Element answer = response == null ? null : response.findChild("pubsub", PUBSUB);
        Element found = answer == null ? null : answer.findChild("items", PUBSUB);
        if (found == null) {
            return false;
        }
        int now = host.now();
        List<String> kept = new ArrayList<>();
        for (Element item : found.getChildren()) {
            Jid publisher = Jid.ofOrInvalid(item.getAttribute("publisher"));
            Posts.Comment comment = "item".equals(item.getName())
                    ? Posts.parseComment(item.getAttribute("id"), item.findChild("entry", Posts.ATOM), now) : null;
            if (comment == null || publisher instanceof Jid.Invalid || kept.size() >= MAX_COMMENTS) {
                continue;
            }
            kept.add(comment.id);
            ids.putComment(owner, post, comment.id, host.peerId(publisher.asBareJid().toString()), comment.published, comment.text);
        }
        ids.keepComments(owner, post, kept);
        return true;
    }

    /**
     * Subscribes us to a post's comments, or no longer, so the server sends each comment written or deleted as an
     * event (see onEvent). Returns whether the server took it.
     */
    boolean watchComments(String post, boolean watch) {
        Jid service = pubsubService();
        String self = self();
        if (service == null || self == null || !Posts.isId(post)) {
            return false;
        }
        Iq request = new Iq(Iq.Type.SET);
        request.setTo(service);
        Element change = request.addChild("pubsub", PUBSUB).addChild(watch ? "subscribe" : "unsubscribe");
        change.setAttribute("node", Posts.COMMENTS_PREFIX + post);
        change.setAttribute("jid", self);
        return send(request) != null;
    }

    /**
     * Takes comments the server sent: those written, only with the writer the server names, and those deleted, of a
     * post kept here. Returns whether any changed.
     */
    private boolean readComments(String post, Element items) {
        XmppIdMap.PostRow row = Posts.isId(post) ? ids.postByItem(post) : null;
        if (row == null) {
            return false;
        }
        boolean changed = false;
        int now = host.now();
        int read = 0;
        for (Element child : items.getChildren()) {
            if (++read > PAGE * 2) {
                break;
            }
            String id = child.getAttribute("id");
            if ("item".equals(child.getName())) {
                Jid publisher = Jid.ofOrInvalid(child.getAttribute("publisher"));
                Posts.Comment comment = Posts.parseComment(id, child.findChild("entry", Posts.ATOM), now);
                if (comment == null || publisher instanceof Jid.Invalid || ids.comment(row.owner, post, comment.id) != null) {
                    if (publisher instanceof Jid.Invalid) {
                        // The server names no writer (ejabberd: mod_pubsub's item_publisher), so none is trusted.
                        FileLog.d("cogram: comment without its publisher left out");
                    }
                    continue;
                }
                XmppIdMap.CommentRow kept = ids.putComment(row.owner, post, comment.id,
                        host.peerId(publisher.asBareJid().toString()), comment.published, comment.text);
                if (kept != null) {
                    commentsArrived.add(kept);
                    changed = true;
                }
            } else if ("retract".equals(child.getName()) && id != null) {
                XmppIdMap.CommentRow gone = ids.comment(row.owner, post, id);
                if (gone != null) {
                    ids.deleteComment(gone.id);
                    commentsGone.add(gone.id);
                    changed = true;
                }
            }
        }
        return changed;
    }

    /** Writes a comment of ours on a post. Returns it as kept here, or null when the server did not take it. */
    XmppIdMap.CommentRow comment(long owner, String post, String text) {
        Jid service = pubsubService();
        String trimmed = text == null ? "" : text.trim();
        if (service == null || !Posts.isId(post) || trimmed.isEmpty() || trimmed.length() > Posts.MAX_COMMENT) {
            return null;
        }
        String id = Stories.newId();
        int now = host.now();
        Iq request = new Iq(Iq.Type.SET);
        request.setTo(service);
        Element publish = request.addChild("pubsub", PUBSUB).addChild("publish");
        publish.setAttribute("node", Posts.COMMENTS_PREFIX + post);
        publish.addChild("item").setAttribute("id", id).addChild(Posts.commentEntry(trimmed, now));
        return send(request) == null ? null : ids.putComment(owner, post, id, host.selfId(), now, trimmed);
    }

    /** Deletes a comment: one of ours, or any on a post of ours. Returns whether the server took it. */
    boolean deleteComment(XmppIdMap.CommentRow comment) {
        Jid service = pubsubService();
        if (service == null) {
            return false;
        }
        Iq request = new Iq(Iq.Type.SET);
        request.setTo(service);
        Element retract = request.addChild("pubsub", PUBSUB).addChild("retract");
        retract.setAttribute("node", Posts.COMMENTS_PREFIX + comment.item);
        retract.setAttribute("notify", "true");
        retract.addChild("item").setAttribute("id", comment.comment);
        if (send(request) == null) {
            return false;
        }
        ids.deleteComment(comment.id);
        return true;
    }

    // A private account: our posts node lets in only the followers we approved (the "authorize" access model), whose
    // requests wait on the server for our answer.

    /** Whether our account is private, which the backend keeps (see setPrivate). */
    volatile boolean privateAccount;

    private String accessModel() {
        return privateAccount ? "authorize" : "open";
    }

    /** Makes our account private or public: who may read our posts node. Returns whether the server took it. */
    boolean setPrivate(boolean enabled) {
        String jid = self();
        if (jid == null) {
            return false;
        }
        Iq configure = new Iq(Iq.Type.SET);
        configure.setTo(Jid.of(jid));
        Element owner = configure.addChild("pubsub", PUBSUB_OWNER).addChild("configure");
        owner.setAttribute("node", Posts.NODE);
        nodeForm(owner, PUBSUB + "#node_config", enabled ? "authorize" : "open");
        if (send(configure) == null) {
            return false;
        }
        privateAccount = enabled;
        return true;
    }

    /**
     * The people subscribed to our posts: our followers ({@code pending} false) or those asking to follow our private
     * account (true), by peer id. Null when the server did not answer.
     */
    List<Long> followers(boolean pending) {
        String jid = self();
        if (jid == null) {
            return null;
        }
        Iq request = new Iq(Iq.Type.GET);
        request.setTo(Jid.of(jid));
        request.addChild("pubsub", PUBSUB_OWNER).addChild("subscriptions").setAttribute("node", Posts.NODE);
        Iq response = send(request);
        Element answer = response == null ? null : response.findChild("pubsub", PUBSUB_OWNER);
        Element subscriptions = answer == null ? null : answer.findChild("subscriptions", PUBSUB_OWNER);
        if (subscriptions == null) {
            return null;
        }
        List<Long> people = new ArrayList<>();
        for (Element subscription : subscriptions.getChildren()) {
            Jid follower = Jid.ofOrInvalid(subscription.getAttribute("jid"));
            String state = subscription.getAttribute("subscription");
            if (follower instanceof Jid.Invalid || people.size() >= MAX_FOLLOWING
                    || !(pending ? "pending" : "subscribed").equals(state)) {
                continue;
            }
            long peer = host.peerId(follower.asBareJid().toString());
            if (peer != host.selfId() && !people.contains(peer)) {
                people.add(peer);
            }
        }
        return people;
    }

    /** Stops someone following us; following again asks first while our account is private. */
    boolean removeFollower(long peer) {
        return setSubscription(peer, "none");
    }

    // Contacts: people who added each other (a mutual presence subscription, which the server confirmed) follow each
    // other's posts at once, and their requests to follow a private account are approved.

    // Asked once a run: someone with no posts yet answers no, and is asked again on the next start.
    private final java.util.Set<Long> contactsAsked = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Follows our contacts we do not follow yet, but for those we stopped following (by address). */
    void followContacts(java.util.Set<String> unfollowed) {
        Account account = host.account();
        if (account == null) {
            return;
        }
        for (Contact contact : account.getRoster().getContacts()) {
            String jid = contact.getAddress().asBareJid().toString();
            if (!contact.mutualPresenceSubscription() || contact.isSelf() || unfollowed.contains(jid)) {
                continue;
            }
            long peer = host.peerId(jid);
            if (!ids.follows().containsKey(peer) && contactsAsked.add(peer)) {
                follow(peer);
            }
        }
    }

    /** Approves the requests of our contacts to follow our private account, or of everyone (all). */
    void approveRequests(boolean all) {
        List<Long> pending = followers(true);
        Account account = host.account();
        if (pending == null || account == null) {
            return;
        }
        for (long peer : pending) {
            String jid = host.jid(peer);
            Contact contact = jid == null ? null : account.getRoster().getContactFromContactList(Jid.ofOrInvalid(jid));
            if (all || contact != null && contact.mutualPresenceSubscription()) {
                answerRequest(peer, true);
            }
        }
    }

    /** Answers a request to follow our private account. Returns whether the server took it. */
    boolean answerRequest(long peer, boolean approved) {
        return setSubscription(peer, approved ? "subscribed" : "none");
    }

    /** Keeps someone off our posts (blocked: outcast, and no longer subscribed), or lets them back. */
    boolean setBlocked(long peer, boolean blocked) {
        String jid = self();
        String other = host.jid(peer);
        if (jid == null || other == null) {
            return false;
        }
        if (blocked) {
            setSubscription(peer, "none");
        }
        Iq request = new Iq(Iq.Type.SET);
        request.setTo(Jid.of(jid));
        Element affiliations = request.addChild("pubsub", PUBSUB_OWNER).addChild("affiliations");
        affiliations.setAttribute("node", Posts.NODE);
        Element affiliation = affiliations.addChild("affiliation");
        affiliation.setAttribute("jid", other);
        affiliation.setAttribute("affiliation", blocked ? "outcast" : "none");
        return send(request) != null;
    }

    private boolean setSubscription(long peer, String state) {
        String jid = self();
        String other = host.jid(peer);
        if (jid == null || other == null) {
            return false;
        }
        Iq request = new Iq(Iq.Type.SET);
        request.setTo(Jid.of(jid));
        Element subscriptions = request.addChild("pubsub", PUBSUB_OWNER).addChild("subscriptions");
        subscriptions.setAttribute("node", Posts.NODE);
        Element subscription = subscriptions.addChild("subscription");
        subscription.setAttribute("jid", other);
        subscription.setAttribute("subscription", state);
        return send(request) != null;
    }

    private void putFollowing(String jid, boolean requested) {
        Iq request = new Iq(Iq.Type.SET);
        Element pubsub = request.addChild("pubsub", PUBSUB);
        Element publish = pubsub.addChild("publish");
        publish.setAttribute("node", FOLLOWING_NODE);
        Element follow = publish.addChild("item").setAttribute("id", jid).addChild("follow", FOLLOWING_NODE);
        if (requested) {
            follow.addChild("state", FOLLOWING_NODE).setContent("requested");
        }
        // Only we read our list.
        nodeForm(pubsub.addChild("publish-options"), PUBSUB + "#publish-options", "whitelist");
        sendWithConfiguration(request, FOLLOWING_NODE, "whitelist");
    }

    /** Adds a node's settings as a form of this type: who reads it, and that it keeps every item. */
    private static void nodeForm(Element parent, String formType, String accessModel) {
        Element form = parent.addChild("x", DATA);
        form.setAttribute("type", "submit");
        Element type = form.addChild("field");
        type.setAttribute("var", "FORM_TYPE");
        type.setAttribute("type", "hidden");
        type.addChild("value").setContent(formType);
        field(form, "pubsub#access_model", accessModel);
        field(form, "pubsub#persist_items", "true");
        field(form, "pubsub#max_items", "max");
        field(form, "pubsub#notify_retract", "true");
    }

    private static void field(Element form, String name, String value) {
        Element field = form.addChild("field");
        field.setAttribute("var", name);
        field.addChild("value").setContent(value);
    }

    /**
     * Sends a publish; when the node exists with other settings (an older version made it, or the server's defaults),
     * sets them as ours and publishes once more.
     */
    private Iq sendWithConfiguration(Iq request, String node, String accessModel) {
        try {
            return sendOrThrow(request);
        } catch (IqErrorException e) {
            Element error = e.getResponse().findChild("error");
            if (error == null || error.findChild("precondition-not-met", PUBSUB_ERRORS) == null) {
                FileLog.e("cogram: posts publish failed: " + e.getMessage());
                return null;
            }
        } catch (Exception e) {
            FileLog.e("cogram: posts publish failed", e);
            return null;
        }
        Iq configure = new Iq(Iq.Type.SET);
        Element owner = configure.addChild("pubsub", PUBSUB_OWNER).addChild("configure");
        owner.setAttribute("node", node);
        nodeForm(owner, PUBSUB + "#node_config", accessModel);
        if (send(configure) == null) {
            return null;
        }
        request.setId(null);
        return send(request);
    }

    private String self() {
        Account account = host.account();
        return account == null ? null : account.getJid().asBareJid().toString();
    }

    /** Sends a request and waits for its answer; null for an error, no answer in time, or no connection. */
    private Iq send(Iq request) {
        try {
            return sendOrThrow(request);
        } catch (IqErrorException e) {
            FileLog.e("cogram: posts request failed: " + e.getMessage());
            return null;
        } catch (Exception e) {
            FileLog.e("cogram: posts request failed", e);
            return null;
        }
    }

    private Iq sendOrThrow(Iq request) throws Exception {
        Account account = host.account();
        if (account == null) {
            throw new IllegalStateException("no account");
        }
        try {
            return account.getXmppConnection().sendIqPacket(request).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IqErrorException) {
                throw (IqErrorException) e.getCause();
            }
            throw e;
        }
    }
}
