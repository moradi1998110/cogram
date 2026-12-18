package org.telegram.cogram;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Build;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import eu.siacs.conversations.crypto.axolotl.AxolotlService;
import eu.siacs.conversations.crypto.axolotl.FingerprintStatus;
import eu.siacs.conversations.crypto.axolotl.XmppAxolotlSession;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xmpp.Jid;
import im.conversations.android.xmpp.IqErrorException;
import im.conversations.android.xmpp.model.stanza.Iq;
import im.conversations.android.xmpp.model.stanza.Message;
import im.conversations.android.xmpp.model.stanza.Presence;

/**
 * Our own account's devices, answered as Telegram's sessions (account.getAuthorizations), so Telegram's devices page
 * shows them. XMPP keeps no list of sessions, so the list is made of what it has: the account's OMEMO devices, the
 * resources connected now, and a card each Phogram device keeps of itself in a node of our own that only our account
 * reads (its phone, system, app and when it was last active). No location or address is kept: only the server knows
 * those.
 *
 * <p>Ending a session takes the device off our OMEMO list and stops encrypting for it here. A Phogram device is also
 * marked on its card, and signs itself out when it sees the mark, at once or the next time it connects. Another app
 * can't be signed out this way; only a new password does that, which the page says.
 *
 * <p>Requests wait for the server, so they run on this class's own thread, never on the engine's or the UI's.
 */
final class AccountDevices {

    /** What the backend gives this class. */
    interface Host {
        /** The signed-in account, or null while there is none. */
        Account account();

        /** Signs this device out, as the user would; a mark on our card asked for it. */
        void signOutHere();
    }

    /** Our node of device cards; announced with +notify, so the server tells our devices when a card changes. */
    static final String NODE = "urn:phogram:device:0";

    // The kinds of row, kept in api_id, which Telegram's page and sheet only use to hide settings XMPP doesn't have.
    static final int KIND_THIS = 1;
    static final int KIND_PHOGRAM = 2;
    /** An OMEMO device with no card: another app, or a Phogram from before cards. */
    static final int KIND_OTHER = 3;
    /** Connected now, but its OMEMO device isn't known: nothing to end. */
    static final int KIND_CONNECTED = 4;

    private static final String PREFERENCES = "phogram_devices";
    private static final String KEY_TTL_DAYS = "ttl_days";
    /** Six months, Telegram's own default. */
    private static final int DEFAULT_TTL_DAYS = 183;
    private static final long PUBLISH_EVERY_MS = 15 * 60 * 1000L;
    private static final long EXPIRE_EVERY_MS = 6 * 60 * 60 * 1000L;
    /** A mark no device came back to read is taken away after this, as that device is gone for good. */
    private static final long FORGET_ENDED_SECONDS = 90L * 24 * 60 * 60;
    private static final long TIMEOUT_SECONDS = 15;
    private static final long VERSION_TIMEOUT_SECONDS = 4;
    private static final int MAX_TEXT = 64;
    private static final int MAX_CARDS = 100;
    private static final int MAX_ASKED = 10;
    private static final String DATA = "jabber:x:data";

    /** What the devices page knows of each row's key, by the row's hash; one map, as only one account is served. */
    private static final Map<Long, Key> keys = new ConcurrentHashMap<>();

    /** A row's OMEMO key, for the sheet that shows one device. */
    static final class Key {
        final String fingerprint;
        final boolean verified;
        final boolean trusted;
        final boolean thisDevice;

        Key(String fingerprint, boolean verified, boolean trusted, boolean thisDevice) {
            this.fingerprint = fingerprint;
            this.verified = verified;
            this.trusted = trusted;
            this.thisDevice = thisDevice;
        }

        GatewayBackend.DeviceKey asDeviceKey() {
            return new GatewayBackend.DeviceKey(fingerprint, verified, trusted, thisDevice);
        }
    }

    /** What a Phogram device says of itself. Only read from our own node, and cut to size. */
    private static final class Card {
        int deviceId;
        String model = "";
        String system = "";
        String app = "";
        String version = "";
        String resource = "";
        long created;
        long active;
        /** When another of our devices ended this one; 0 while it is in use. */
        long ended;
    }

    private final Host host;
    private final SharedPreferences preferences;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "phogramDevices");
        thread.setDaemon(true);
        return thread;
    });
    private volatile long lastPublished;
    private volatile long lastExpired;
    private volatile boolean signingOut;
    /** Created on our first card; kept so it stays the same while the device is in use. */
    private long created;

    AccountDevices(Host host) {
        this.host = host;
        this.preferences = ApplicationLoader.applicationContext.getSharedPreferences(PREFERENCES, Activity.MODE_PRIVATE);
    }

    static Key keyOf(long hash) {
        return keys.get(hash);
    }

    /** Answers Telegram's requests for its devices page; null for any other request. */
    TLObject handle(TLObject request) {
        if (request instanceof TL_account.getAuthorizations) {
            return defer(this::authorizations);
        } else if (request instanceof TL_account.resetAuthorization) {
            long hash = ((TL_account.resetAuthorization) request).hash;
            return defer(() -> end(hash) ? new TLRPC.TL_boolTrue() : null);
        } else if (request instanceof TLRPC.TL_auth_resetAuthorizations) {
            return defer(() -> endAllOthers() ? new TLRPC.TL_boolTrue() : null);
        } else if (request instanceof TL_account.setAuthorizationTTL) {
            int days = ((TL_account.setAuthorizationTTL) request).authorization_ttl_days;
            if (days <= 0 || days > 730) {
                return new TLRPC.TL_boolFalse();
            }
            preferences.edit().putInt(KEY_TTL_DAYS, days).apply();
            lastExpired = 0;
            return new TLRPC.TL_boolTrue();
        } else if (request instanceof TL_account.changeAuthorizationSettings) {
            // Telegram's switches for secret chats and calls per session; the page doesn't show them in Phogram.
            return new TLRPC.TL_boolTrue();
        }
        return null;
    }

    /** Runs a request on our thread; a null answer is an error the page shows as a failure. */
    private DeferredReply defer(java.util.concurrent.Callable<TLObject> task) {
        DeferredReply reply = new DeferredReply();
        worker.execute(() -> {
            TLObject response = null;
            try {
                response = task.call();
            } catch (Exception e) {
                FileLog.e("devices: request failed", e);
            }
            if (response != null) {
                reply.complete(response, null);
            } else {
                TLRPC.TL_error error = new TLRPC.TL_error();
                error.code = 400;
                error.text = "COGRAM_DEVICES_FAILED";
                reply.complete(null, error);
            }
        });
        return reply;
    }

    // Our card.

    /**
     * Called often while connected; at most every quarter of an hour it reads our card (signing out if another
     * device ended this one) and writes it again with the time, and every few hours ends devices idle too long.
     */
    void tick() {
        Account account = host.account();
        long now = System.currentTimeMillis();
        if (signingOut || account == null || !account.isOnlineAndConnected() || now - lastPublished < PUBLISH_EVERY_MS) {
            return;
        }
        lastPublished = now;
        worker.execute(() -> {
            if (!publishOwnCard(account)) {
                // Tried again at the next tick after a minute, not after a quarter of an hour.
                lastPublished = System.currentTimeMillis() - PUBLISH_EVERY_MS + 60_000L;
                return;
            }
            if (System.currentTimeMillis() - lastExpired >= EXPIRE_EVERY_MS) {
                lastExpired = System.currentTimeMillis();
                expireIdle(account);
            }
        });
    }

    private boolean publishOwnCard(Account account) {
        int own = account.getAxolotlService().getOwnDeviceId();
        Map<Integer, Card> cards = fetchCards(account);
        if (cards == null) {
            return false;
        }
        Card mine = cards.get(own);
        if (mine != null && mine.ended > 0) {
            signOut();
            return true;
        }
        long seconds = System.currentTimeMillis() / 1000;
        if (created == 0) {
            created = mine != null && mine.created > 0 ? mine.created : seconds;
        }
        Card card = thisCard(account, own, seconds);
        return publish(account, card);
    }

    private Card thisCard(Account account, int own, long seconds) {
        Card card = new Card();
        card.deviceId = own;
        card.model = deviceModel();
        card.system = "Android " + Build.VERSION.RELEASE;
        card.app = "Phogram";
        card.version = BuildVars.BUILD_VERSION_STRING;
        String resource = account.getJid().getResource();
        card.resource = resource == null ? "" : resource;
        card.created = created > 0 ? created : seconds;
        card.active = seconds;
        return card;
    }

    /** The phone's maker and model, as Telegram shows them: "Xiaomi 25028PC03G". */
    private static String deviceModel() {
        String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        if (!maker.isEmpty()) {
            maker = maker.substring(0, 1).toUpperCase(Locale.ROOT) + maker.substring(1);
        }
        if (model.toLowerCase(Locale.ROOT).startsWith(maker.toLowerCase(Locale.ROOT))) {
            return clean(model);
        }
        return clean((maker + " " + model).trim());
    }

    /**
     * Another of our devices ended this one: the app signs out as the user would. The card stays with its mark, so the
     * other devices keep it off the list, and take its id off the OMEMO list again should the engine have put it back.
     */
    private void signOut() {
        if (signingOut) {
            return;
        }
        signingOut = true;
        FileLog.d("devices: this device was ended from another one, signing out");
        host.signOutHere();
    }

    /** A card changed on our node: if it is ours and marks this device as ended, it signs out. */
    void onEvent(Account account, Message message) {
        // On the engine's thread: only looks, the rest runs on ours.
        Jid from = message.getFrom();
        Element event = message.findChild("event", XmppPosts.PUBSUB + "#event");
        Element items = event == null ? null : event.findChild("items", XmppPosts.PUBSUB + "#event");
        if (account == null || items == null || !NODE.equals(items.getAttribute("node"))
                || from == null || !from.isBareJid() || !from.equals(account.getJid().asBareJid())) {
            return;
        }
        int own = account.getAxolotlService().getOwnDeviceId();
        for (Element item : items.getChildren()) {
            if (!"item".equals(item.getName()) || !String.valueOf(own).equals(item.getAttribute("id"))) {
                continue;
            }
            Card card = readCard(item);
            if (card != null && card.deviceId == own && card.ended > 0) {
                worker.execute(this::signOut);
            }
        }
    }

    // The list.

    private TLObject authorizations() {
        Account account = host.account();
        if (account == null) {
            return null;
        }
        AxolotlService axolotl = account.getAxolotlService();
        int own = axolotl.getOwnDeviceId();
        Map<Integer, Card> cards = fetchCards(account);
        if (cards == null) {
            cards = new HashMap<>();
        }
        int now = (int) (System.currentTimeMillis() / 1000);

        // The resources connected now, besides this one.
        String ownResource = account.getJid().getResource();
        List<String> online = new ArrayList<>();
        for (Presence presence : account.getSelfContact().getPresences()) {
            Jid from = presence.getFrom();
            String resource = from == null ? null : from.getResource();
            if (resource != null && !resource.equals(ownResource) && !online.contains(resource)) {
                online.add(resource);
            }
        }

        // The OMEMO keys of our other devices, by device id.
        Map<Integer, XmppAxolotlSession> sessions = new HashMap<>();
        for (XmppAxolotlSession session : axolotl.findOwnSessions()) {
            FingerprintStatus status = session.getFingerprint() == null ? null : session.getTrust();
            if (status != null && status.isActive()) {
                sessions.put(session.getRemoteAddress().getDeviceId(), session);
            }
        }
        Set<Integer> deviceIds = new TreeSet<>(sessions.keySet());
        Set<Integer> listed = axolotl.getOwnDeviceIds();
        if (listed != null) {
            deviceIds.addAll(listed);
        }
        for (Card card : cards.values()) {
            if (card.ended == 0) {
                deviceIds.add(card.deviceId);
            }
        }
        deviceIds.remove(own);

        Map<Long, Key> found = new HashMap<>();
        TL_account.authorizations result = new TL_account.authorizations();
        result.authorization_ttl_days = ttlDays();

        TLRPC.TL_authorization current = row(KIND_THIS, own, thisCard(account, own, now));
        current.flags |= 1;
        current.current = true;
        current.date_active = now;
        result.authorizations.add(current);
        found.put((long) own, new Key(axolotl.getOwnFingerprint(), true, true, true));

        for (int deviceId : deviceIds) {
            Card card = cards.get(deviceId);
            if (card != null && card.ended > 0) {
                if (listed != null && listed.contains(deviceId)) {
                    axolotl.removeOwnDevice(deviceId);
                }
                continue;
            }
            XmppAxolotlSession session = sessions.get(deviceId);
            TLRPC.TL_authorization row;
            if (card != null) {
                row = row(KIND_PHOGRAM, deviceId, card);
                if (!card.resource.isEmpty() && online.remove(card.resource)) {
                    row.date_active = now;
                }
            } else {
                row = row(KIND_OTHER, deviceId, null);
                row.device_model = LocaleController.getString(R.string.PhogramDeviceOtherApp);
                row.app_name = "OMEMO";
                row.app_version = session == null ? "" : shortFingerprint(session.getFingerprint());
            }
            result.authorizations.add(row);
            if (session != null) {
                FingerprintStatus status = session.getTrust();
                found.put((long) deviceId, new Key(session.getFingerprint(), status.isVerified(), status.isTrusted(), false));
            }
        }

        // Connected now with no card: another app, named by what it says of itself.
        Map<String, String[]> versions = askVersions(account, online);
        for (String resource : online) {
            String[] version = versions.get(resource);
            TLRPC.TL_authorization row = row(KIND_CONNECTED, 0, null);
            row.hash = -1 - (resource.hashCode() & 0x7fffffffL);
            row.device_model = version != null && !version[2].isEmpty() ? version[2] : LocaleController.getString(R.string.PhogramDeviceOtherApp);
            row.platform = version == null ? "" : version[2];
            row.app_name = version != null && !version[0].isEmpty() ? version[0] : clean(resource);
            row.app_version = version == null ? "" : version[1];
            row.date_active = now;
            result.authorizations.add(row);
        }

        keys.clear();
        keys.putAll(found);
        return result;
    }

    /**
     * Asks each resource what software it is (XEP-0092), all at once, waiting a few seconds at most, and returns
     * their names, versions and systems by resource.
     */
    private static Map<String, String[]> askVersions(Account account, List<String> resources) {
        Map<String, String[]> versions = new HashMap<>();
        Map<String, Future<Iq>> asked = new HashMap<>();
        for (String resource : resources) {
            if (asked.size() >= MAX_ASKED) {
                break;
            }
            Iq request = new Iq(Iq.Type.GET);
            request.setTo(account.getJid().asBareJid().withResource(resource));
            request.addChild("query", "jabber:iq:version");
            asked.put(resource, account.getXmppConnection().sendIqPacket(request));
        }
        long until = System.currentTimeMillis() + VERSION_TIMEOUT_SECONDS * 1000;
        for (Map.Entry<String, Future<Iq>> entry : asked.entrySet()) {
            try {
                long left = Math.max(1, until - System.currentTimeMillis());
                Iq answer = entry.getValue().get(left, TimeUnit.MILLISECONDS);
                Element query = answer == null ? null : answer.findChild("query", "jabber:iq:version");
                if (query != null) {
                    versions.put(entry.getKey(), new String[]{clean(query.findChildContent("name")),
                            clean(query.findChildContent("version")), clean(query.findChildContent("os"))});
                }
            } catch (Exception e) {
                // Some apps don't answer; the row then names the resource.
            }
        }
        return versions;
    }

    private static TLRPC.TL_authorization row(int kind, int deviceId, Card card) {
        TLRPC.TL_authorization row = new TLRPC.TL_authorization();
        row.hash = deviceId;
        row.api_id = kind;
        row.device_model = card == null ? "" : card.model;
        row.platform = card == null ? "" : "Android";
        row.system_version = card == null ? "" : card.system;
        row.app_name = card == null ? "" : card.app;
        row.app_version = card == null ? "" : card.version;
        row.date_created = card == null ? 0 : (int) card.created;
        row.date_active = card == null ? 0 : (int) card.active;
        row.ip = "";
        row.country = "";
        row.region = "";
        row.official_app = true;
        return row;
    }

    private int ttlDays() {
        return preferences.getInt(KEY_TTL_DAYS, DEFAULT_TTL_DAYS);
    }

    // Ending sessions.

    private boolean end(long hash) {
        Account account = host.account();
        if (account == null || hash <= 0 || hash > Integer.MAX_VALUE) {
            // A row only connected, with no device to end.
            return false;
        }
        int deviceId = (int) hash;
        if (deviceId == account.getAxolotlService().getOwnDeviceId()) {
            return false;
        }
        Map<Integer, Card> cards = fetchCards(account);
        if (cards == null) {
            return false;
        }
        endDevice(account, deviceId, cards.get(deviceId));
        return true;
    }

    private boolean endAllOthers() {
        Account account = host.account();
        if (account == null) {
            return false;
        }
        AxolotlService axolotl = account.getAxolotlService();
        int own = axolotl.getOwnDeviceId();
        Map<Integer, Card> cards = fetchCards(account);
        if (cards == null) {
            return false;
        }
        Set<Integer> deviceIds = new TreeSet<>(cards.keySet());
        Set<Integer> listed = axolotl.getOwnDeviceIds();
        if (listed != null) {
            deviceIds.addAll(listed);
        }
        for (XmppAxolotlSession session : axolotl.findOwnSessions()) {
            deviceIds.add(session.getRemoteAddress().getDeviceId());
        }
        deviceIds.remove(own);
        for (int deviceId : deviceIds) {
            Card card = cards.get(deviceId);
            if (card == null || card.ended == 0) {
                endDevice(account, deviceId, card);
            }
        }
        return true;
    }

    /** Marks a Phogram device's card as ended, takes the device off our OMEMO list and stops encrypting for it. */
    private void endDevice(Account account, int deviceId, Card card) {
        if (card != null && card.ended == 0) {
            card.ended = System.currentTimeMillis() / 1000;
            publish(account, card);
        }
        AxolotlService axolotl = account.getAxolotlService();
        axolotl.removeOwnDevice(deviceId);
        for (XmppAxolotlSession session : axolotl.findOwnSessions()) {
            if (session.getRemoteAddress().getDeviceId() == deviceId && session.getFingerprint() != null) {
                FingerprintStatus status = session.getTrust();
                if (status != null) {
                    axolotl.setFingerprintTrust(session.getFingerprint(), status.toUntrusted());
                }
            }
        }
        FileLog.d("devices: ended a device" + (card != null ? " (Phogram)" : ""));
    }

    /** Ends Phogram devices idle longer than the page's setting, and forgets marks no device came back to read. */
    private void expireIdle(Account account) {
        int own = account.getAxolotlService().getOwnDeviceId();
        Map<Integer, Card> cards = fetchCards(account);
        if (cards == null) {
            return;
        }
        long seconds = System.currentTimeMillis() / 1000;
        long idle = ttlDays() * 24L * 60 * 60;
        for (Card card : cards.values()) {
            if (card.deviceId == own) {
                continue;
            }
            if (card.ended > 0) {
                if (seconds - card.ended > FORGET_ENDED_SECONDS) {
                    retract(account, card.deviceId);
                } else {
                    // An ended device puts itself back on the list when it connects, before it reads its mark.
                    account.getAxolotlService().removeOwnDevice(card.deviceId);
                }
            } else if (card.active > 0 && seconds - card.active > idle) {
                endDevice(account, card.deviceId, card);
            }
        }
    }

    // Our node.

    /** The cards on our node by device id; empty when there is none yet, null when the server couldn't be asked. */
    private Map<Integer, Card> fetchCards(Account account) {
        Iq request = new Iq(Iq.Type.GET);
        request.addChild("pubsub", XmppPosts.PUBSUB).addChild("items").setAttribute("node", NODE);
        Iq answer;
        try {
            answer = sendOrThrow(account, request);
        } catch (IqErrorException e) {
            Element error = e.getResponse().findChild("error");
            if (error != null && error.findChild("item-not-found", "urn:ietf:params:xml:ns:xmpp-stanzas") != null) {
                return new HashMap<>();
            }
            FileLog.e("devices: cards not read: " + e.getMessage());
            return null;
        } catch (Exception e) {
            FileLog.e("devices: cards not read", e);
            return null;
        }
        Map<Integer, Card> cards = new HashMap<>();
        Element pubsub = answer == null ? null : answer.findChild("pubsub", XmppPosts.PUBSUB);
        Element items = pubsub == null ? null : pubsub.findChild("items");
        if (items != null) {
            for (Element item : items.getChildren()) {
                Card card = "item".equals(item.getName()) ? readCard(item) : null;
                if (card != null && cards.size() < MAX_CARDS) {
                    cards.put(card.deviceId, card);
                }
            }
        }
        return cards;
    }

    /** A card from its item; null unless the item's id and the card's device agree. */
    private static Card readCard(Element item) {
        Element device = item.findChild("device", NODE);
        if (device == null) {
            return null;
        }
        Card card = new Card();
        try {
            card.deviceId = Integer.parseInt(item.getAttribute("id"));
        } catch (NumberFormatException e) {
            return null;
        }
        if (card.deviceId <= 0) {
            return null;
        }
        card.model = clean(device.getAttribute("model"));
        card.system = clean(device.getAttribute("system"));
        card.app = clean(device.getAttribute("app"));
        card.version = clean(device.getAttribute("version"));
        card.resource = clean(device.getAttribute("resource"));
        card.created = seconds(device.getAttribute("created"));
        card.active = seconds(device.getAttribute("active"));
        card.ended = seconds(device.getAttribute("ended"));
        return card;
    }

    private boolean publish(Account account, Card card) {
        Iq request = new Iq(Iq.Type.SET);
        Element pubsub = request.addChild("pubsub", XmppPosts.PUBSUB);
        Element publish = pubsub.addChild("publish");
        publish.setAttribute("node", NODE);
        Element device = publish.addChild("item").setAttribute("id", String.valueOf(card.deviceId)).addChild("device", NODE);
        device.setAttribute("model", card.model);
        device.setAttribute("system", card.system);
        device.setAttribute("app", card.app);
        device.setAttribute("version", card.version);
        device.setAttribute("resource", card.resource);
        device.setAttribute("created", String.valueOf(card.created));
        device.setAttribute("active", String.valueOf(card.active));
        if (card.ended > 0) {
            device.setAttribute("ended", String.valueOf(card.ended));
        }
        // Only our account reads the cards.
        XmppPosts.nodeForm(pubsub.addChild("publish-options"), XmppPosts.PUBSUB + "#publish-options", "whitelist");
        try {
            sendOrThrow(account, request);
            return true;
        } catch (IqErrorException e) {
            Element error = e.getResponse().findChild("error");
            if (error == null || error.findChild("precondition-not-met", XmppPosts.PUBSUB + "#errors") == null) {
                FileLog.e("devices: card not written: " + e.getMessage());
                return false;
            }
        } catch (Exception e) {
            FileLog.e("devices: card not written", e);
            return false;
        }
        // The node has other settings (the server's defaults): ours are set, then the card is written again.
        Iq configure = new Iq(Iq.Type.SET);
        Element owner = configure.addChild("pubsub", XmppPosts.PUBSUB + "#owner").addChild("configure");
        owner.setAttribute("node", NODE);
        XmppPosts.nodeForm(owner, XmppPosts.PUBSUB + "#node_config", "whitelist");
        try {
            sendOrThrow(account, configure);
            request.setId(null);
            sendOrThrow(account, request);
            return true;
        } catch (Exception e) {
            FileLog.e("devices: card not written after configuring", e);
            return false;
        }
    }

    private void retract(Account account, int deviceId) {
        Iq request = new Iq(Iq.Type.SET);
        Element retract = request.addChild("pubsub", XmppPosts.PUBSUB).addChild("retract");
        retract.setAttribute("node", NODE);
        retract.setAttribute("notify", "true");
        retract.addChild("item").setAttribute("id", String.valueOf(deviceId));
        try {
            sendOrThrow(account, request);
        } catch (Exception e) {
            FileLog.e("devices: card not removed", e);
        }
    }

    private static Iq sendOrThrow(Account account, Iq request) throws Exception {
        try {
            return account.getXmppConnection().sendIqPacket(request).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IqErrorException) {
                throw (IqErrorException) e.getCause();
            }
            throw e;
        }
    }

    // Text from other devices is shown as plain text, one line, cut short.

    static String clean(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length() && out.length() < MAX_TEXT; i++) {
            char c = text.charAt(i);
            if (!Character.isISOControl(c) && Character.getType(c) != Character.FORMAT) {
                out.append(c);
            }
        }
        return out.toString().trim();
    }

    private static long seconds(String text) {
        try {
            long value = text == null ? 0 : Long.parseLong(text);
            long now = System.currentTimeMillis() / 1000;
            // Not before 2020, and not more than a day ahead of this phone's clock.
            return value < 1_577_836_800L || value > now + 86_400L ? 0 : value;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** The first eight characters of a fingerprint, in two groups, to tell apps without a card apart. */
    private static String shortFingerprint(String fingerprint) {
        if (fingerprint == null || fingerprint.length() < 10) {
            return "";
        }
        String digits = fingerprint.substring(2, 10).toUpperCase(Locale.ROOT);
        return digits.substring(0, 4) + " " + digits.substring(4);
    }
}
