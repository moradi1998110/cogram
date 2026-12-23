package eu.siacs.conversations.crypto.axolotl;

import static eu.siacs.conversations.utils.Random.SECURE_RANDOM;

import android.os.Bundle;
import android.os.SystemClock;
import android.security.KeyChain;
import android.util.Log;
import android.util.Pair;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import eu.siacs.conversations.Config;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Contact;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.parser.IqParser;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.utils.CryptoHelper;
import eu.siacs.conversations.utils.SerialSingleThreadExecutor;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.OnAdvancedStreamFeaturesLoaded;
import eu.siacs.conversations.xmpp.jingle.DescriptionTransport;
import eu.siacs.conversations.xmpp.jingle.OmemoVerification;
import eu.siacs.conversations.xmpp.jingle.OmemoVerifiedRtpContentMap;
import eu.siacs.conversations.xmpp.jingle.RtpContentMap;
import eu.siacs.conversations.xmpp.jingle.stanzas.IceUdpTransportInfo;
import eu.siacs.conversations.xmpp.jingle.stanzas.OmemoVerifiedIceUdpTransportInfo;
import eu.siacs.conversations.xmpp.jingle.stanzas.RtpDescription;
import eu.siacs.conversations.xmpp.manager.MultiUserChatManager;
import eu.siacs.conversations.xmpp.manager.PepManager;
import eu.siacs.conversations.xmpp.pep.PublishOptions;
import im.conversations.android.xmpp.model.error.Condition;
import im.conversations.android.xmpp.model.stanza.Iq;
import java.security.PrivateKey;
import java.security.Security;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.whispersystems.libsignal.IdentityKey;
import org.whispersystems.libsignal.IdentityKeyPair;
import org.whispersystems.libsignal.InvalidKeyException;
import org.whispersystems.libsignal.InvalidKeyIdException;
import org.whispersystems.libsignal.SessionBuilder;
import org.whispersystems.libsignal.SignalProtocolAddress;
import org.whispersystems.libsignal.UntrustedIdentityException;
import org.whispersystems.libsignal.ecc.ECPublicKey;
import org.whispersystems.libsignal.state.PreKeyBundle;
import org.whispersystems.libsignal.state.PreKeyRecord;
import org.whispersystems.libsignal.state.SignedPreKeyRecord;
import org.whispersystems.libsignal.util.KeyHelper;

public class AxolotlService implements OnAdvancedStreamFeaturesLoaded {

    private static final int MAX_DEVICES = 100;

    public static final String PEP_PREFIX = "eu.siacs.conversations.axolotl";
    public static final String PEP_DEVICE_LIST = PEP_PREFIX + ".devicelist";
    public static final String PEP_DEVICE_LIST_NOTIFY = PEP_DEVICE_LIST + "+notify";
    public static final String PEP_BUNDLES = PEP_PREFIX + ".bundles";
    public static final String PEP_VERIFICATION = PEP_PREFIX + ".verification";

    public static final String LOGPREFIX = "AxolotlService";

    private static final int NUM_KEYS_TO_PUBLISH = 100;
    private static final int publishTriesThreshold = 3;

    private final Account account;
    private final XmppConnectionService mXmppConnectionService;
    private final SQLiteAxolotlStore axolotlStore;
    private final SessionMap sessions;
    private final Map<Jid, Set<Integer>> deviceIds;
    private final Map<String, XmppAxolotlMessage> messageCache;
    private final FetchStatusMap fetchStatusMap;
    private final Map<Jid, Boolean> fetchDeviceListStatus = new ConcurrentHashMap<>();
    private final Set<Jid> jidsWithoutDeviceList = ConcurrentHashMap.newKeySet();
    private static final long SESSION_POLL_MILLIS = 100;

    /** How many members' device lists a room asks for at the same time. */
    private static final int DEVICE_LIST_REQUESTS = 16;

    /** How long a room's messages go without asking again for a member the server had no devices for. */
    private static final long DEVICE_LIST_RETRY_MILLIS = 60_000;

    /** How long, over all messages, a room waits for one member whose keys do not come. */
    private static final long MEMBER_WAIT_MILLIS = 60_000;

    /** When to ask again for the devices of those the server had none for, by elapsed time. */
    private final Map<Jid, Long> deviceListRetryAt = new ConcurrentHashMap<>();

    /** The same in the background, where a message being sent goes first. */
    private static final int BACKGROUND_REQUESTS = 4;

    /** How long the device list of a member who is no contact, so sends us no changes, is trusted. */
    private static final long DEVICE_LIST_FRESH_MILLIS = 60 * 60_000;

    private static final long BACKGROUND_TIMEOUT_MILLIS = 60_000;

    /** How long messages written while offline wait for the keys of those who joined since. */
    private static final long JOIN_TIMEOUT_MILLIS = 10_000;

    private static final Executor BACKGROUND = Executors.newCachedThreadPool();

    /** When to ask again for the devices of members who are no contacts, by elapsed time. */
    private final Map<Jid, Long> deviceListStaleAt = new ConcurrentHashMap<>();

    /** The rooms whose keys are being got ready in the background. */
    private final Set<String> preparing = ConcurrentHashMap.newKeySet();

    /** Since when rooms have been waiting for the keys of someone, by elapsed time. */
    private final Map<Jid, Long> waitingSince = new ConcurrentHashMap<>();

    private final HashMap<Jid, List<OnDeviceIdsFetched>> fetchDeviceIdsMap = new HashMap<>();
    private final SerialSingleThreadExecutor executor;
    private final Set<SignalProtocolAddress> healingAttempts = new HashSet<>();
    private final HashSet<Integer> cleanedOwnDeviceIds = new HashSet<>();
    private final Set<Integer> PREVIOUSLY_REMOVED_FROM_ANNOUNCEMENT = new HashSet<>();
    private int numPublishTriesOnEmptyPep = 0;
    private boolean pepBroken = false;
    private int lastDeviceListNotificationHash = 0;
    private final Set<XmppAxolotlSession> postponedSessions =
            new HashSet<>(); // sessions stored here will receive after mam catchup treatment
    private final Set<SignalProtocolAddress> postponedHealing =
            new HashSet<>(); // addresses stored here will need a healing notification after mam
    // catchup
    private final AtomicBoolean changeAccessMode = new AtomicBoolean(false);

    public AxolotlService(Account account, XmppConnectionService connectionService) {
        if (account == null || connectionService == null) {
            throw new IllegalArgumentException("account and service cannot be null");
        }
        if (Security.getProvider("BC") == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        this.mXmppConnectionService = connectionService;
        this.account = account;
        this.axolotlStore = new SQLiteAxolotlStore(this.account, this.mXmppConnectionService);
        this.deviceIds = new ConcurrentHashMap<>();
        this.messageCache = new ConcurrentHashMap<>();
        this.sessions = new SessionMap(mXmppConnectionService, axolotlStore, account);
        this.fetchStatusMap = new FetchStatusMap();
        this.executor = new SerialSingleThreadExecutor("Axolotl");
    }

    public static String getLogprefix(Account account) {
        return LOGPREFIX + " (" + account.getJid().asBareJid().toString() + "): ";
    }

    @Override
    public void onAdvancedStreamFeaturesAvailable(Account account) {
        if (account.getXmppConnection() != null
                && account.getXmppConnection().getManager(PepManager.class).isAvailable()) {
            publishBundlesIfNeeded(true, false);
        } else {
            Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": skipping OMEMO initialization");
        }
    }

    private boolean hasErrorFetchingDeviceList(Jid jid) {
        Boolean status = fetchDeviceListStatus.get(jid);
        return status != null && !status;
    }

    public boolean hasErrorFetchingDeviceList(List<Jid> jids) {
        for (Jid jid : jids) {
            if (hasErrorFetchingDeviceList(jid)) {
                return true;
            }
        }
        return false;
    }

    public boolean fetchMapHasErrors(List<Jid> jids) {
        for (Jid jid : jids) {
            if (deviceIds.get(jid) != null) {
                for (Integer foreignId : this.deviceIds.get(jid)) {
                    SignalProtocolAddress address =
                            new SignalProtocolAddress(jid.toString(), foreignId);
                    if (fetchStatusMap.getAll(address.getName()).containsValue(FetchStatus.ERROR)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public void preVerifyFingerprint(Contact contact, String fingerprint) {
        axolotlStore.preVerifyFingerprint(
                contact.getAccount(), contact.getAddress().asBareJid().toString(), fingerprint);
    }

    public void preVerifyFingerprint(Account account, String fingerprint) {
        axolotlStore.preVerifyFingerprint(
                account, account.getJid().asBareJid().toString(), fingerprint);
    }

    public boolean hasVerifiedKeys(String name) {
        for (XmppAxolotlSession session : this.sessions.getAll(name).values()) {
            if (session.getTrust().isVerified()) {
                return true;
            }
        }
        // Phogram: a key may have been verified, by scanning a code, before there is a session with it.
        return mXmppConnectionService.databaseBackend.hasVerifiedKeys(account, name);
    }

    /** Phogram: whether a message with this fingerprint came from a device that is known and not trusted. */
    public boolean isDistrusted(final String fingerprint) {
        if (fingerprint == null || fingerprint.equals(getOwnFingerprint())) {
            return false;
        }
        final FingerprintStatus status = getFingerprintTrust(fingerprint);
        return status != null && !status.isTrusted();
    }

    public String getOwnFingerprint() {
        return CryptoHelper.bytesToHex(
                axolotlStore.getIdentityKeyPair().getPublicKey().serialize());
    }

    public Set<IdentityKey> getKeysWithTrust(FingerprintStatus status) {
        return axolotlStore.getContactKeysWithTrust(
                account.getJid().asBareJid().toString(), status);
    }

    public Set<IdentityKey> getKeysWithTrust(FingerprintStatus status, Jid jid) {
        return axolotlStore.getContactKeysWithTrust(jid.asBareJid().toString(), status);
    }

    public Set<IdentityKey> getKeysWithTrust(
            final FingerprintStatus status, final Collection<Jid> jids) {
        Set<IdentityKey> keys = new HashSet<>();
        for (Jid jid : jids) {
            keys.addAll(axolotlStore.getContactKeysWithTrust(jid.toString(), status));
        }
        return keys;
    }

    public long getNumTrustedKeys(Jid jid) {
        return axolotlStore.getContactNumTrustedKeys(jid.asBareJid().toString());
    }

    public boolean anyTargetHasNoTrustedKeys(final Collection<Jid> jids) {
        for (Jid jid : jids) {
            if (axolotlStore.getContactNumTrustedKeys(jid.asBareJid().toString()) == 0) {
                return true;
            }
        }
        return false;
    }

    private SignalProtocolAddress getAddressForJid(Jid jid) {
        return new SignalProtocolAddress(jid.toString(), 0);
    }

    public Collection<XmppAxolotlSession> findOwnSessions() {
        SignalProtocolAddress ownAddress = getAddressForJid(account.getJid().asBareJid());
        ArrayList<XmppAxolotlSession> s =
                new ArrayList<>(this.sessions.getAll(ownAddress.getName()).values());
        Collections.sort(s);
        return s;
    }

    public Collection<XmppAxolotlSession> findSessionsForContact(Contact contact) {
        SignalProtocolAddress contactAddress = getAddressForJid(contact.getAddress());
        ArrayList<XmppAxolotlSession> s =
                new ArrayList<>(this.sessions.getAll(contactAddress.getName()).values());
        Collections.sort(s);
        return s;
    }

    private Set<XmppAxolotlSession> findSessionsForConversation(Conversation conversation) {
        if (conversation.getContact().isSelf()) {
            // will be added in findOwnSessions()
            return Collections.emptySet();
        }
        HashSet<XmppAxolotlSession> sessions = new HashSet<>();
        for (Jid jid : conversation.getAcceptedCryptoTargets()) {
            sessions.addAll(this.sessions.getAll(getAddressForJid(jid).getName()).values());
        }
        return sessions;
    }

    private boolean hasAny(Jid jid) {
        return sessions.hasAny(getAddressForJid(jid));
    }

    public boolean isPepBroken() {
        return this.pepBroken;
    }

    public void resetBrokenness() {
        this.pepBroken = false;
        this.numPublishTriesOnEmptyPep = 0;
        this.lastDeviceListNotificationHash = 0;
        this.healingAttempts.clear();
    }

    public void clearErrorsInFetchStatusMap(Jid jid) {
        fetchStatusMap.clearErrorFor(jid);
        fetchDeviceListStatus.remove(jid);
        deviceListRetryAt.remove(jid);
    }

    public void regenerateKeys(boolean wipeOther) {
        axolotlStore.regenerate();
        sessions.clear();
        fetchStatusMap.clear();
        fetchDeviceIdsMap.clear();
        fetchDeviceListStatus.clear();
        deviceListRetryAt.clear();
        deviceListStaleAt.clear();
        waitingSince.clear();
        publishBundlesIfNeeded(true, wipeOther);
    }

    public void destroy() {
        Log.d(
                Config.LOGTAG,
                account.getJid().asBareJid()
                        + ": destroying old axolotl service. no longer in use");
        mXmppConnectionService.databaseBackend.wipeAxolotlDb(account);
    }

    public AxolotlService makeNew() {
        Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": make new axolotl service");
        return new AxolotlService(this.account, this.mXmppConnectionService);
    }

    public int getOwnDeviceId() {
        return axolotlStore.getLocalRegistrationId();
    }

    public SignalProtocolAddress getOwnAxolotlAddress() {
        return new SignalProtocolAddress(account.getJid().asBareJid().toString(), getOwnDeviceId());
    }

    public Set<Integer> getOwnDeviceIds() {
        return this.deviceIds.get(account.getJid().asBareJid());
    }

    public void registerDevices(final Jid jid, @NonNull final Set<Integer> announced) {
        // Phogram: no one has this many; each would be looked up and fetched on every send.
        final Set<Integer> deviceIds =
                announced.size() <= MAX_DEVICES
                        ? announced
                        : new HashSet<>(ImmutableList.copyOf(announced).subList(0, MAX_DEVICES));
        mXmppConnectionService.notifyDevicesSeen(account, jid, ImmutableSet.copyOf(deviceIds), true);
        final int hash = deviceIds.hashCode();
        final boolean me = jid.asBareJid().equals(account.getJid().asBareJid());
        if (me) {
            if (hash != 0 && hash == this.lastDeviceListNotificationHash) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid() + ": ignoring duplicate own device id list");
                return;
            }
            this.lastDeviceListNotificationHash = hash;
        }
        boolean needsPublishing = me && !deviceIds.contains(getOwnDeviceId());
        if (me) {
            deviceIds.remove(getOwnDeviceId());
        }
        final Set<Integer> expiredDevices =
                new HashSet<>(axolotlStore.getSubDeviceSessions(jid.asBareJid().toString()));
        expiredDevices.removeAll(deviceIds);
        for (Integer deviceId : expiredDevices) {
            SignalProtocolAddress address =
                    new SignalProtocolAddress(jid.asBareJid().toString(), deviceId);
            XmppAxolotlSession session = sessions.get(address);
            if (session != null && session.getFingerprint() != null) {
                if (session.getTrust().isActive()) {
                    session.setTrust(session.getTrust().toInactive());
                }
            }
        }
        final Set<Integer> newDevices = ImmutableSet.copyOf(deviceIds);
        for (final Integer deviceId : newDevices) {
            SignalProtocolAddress address =
                    new SignalProtocolAddress(jid.asBareJid().toString(), deviceId);
            XmppAxolotlSession session = sessions.get(address);
            if (session != null && session.getFingerprint() != null) {
                if (!session.getTrust().isActive()) {
                    Log.d(
                            Config.LOGTAG,
                            "reactivating device with fingerprint " + session.getFingerprint());
                    session.setTrust(session.getTrust().toActive());
                }
            }
        }
        if (me) {
            if (Config.OMEMO_AUTO_EXPIRY != 0) {
                needsPublishing |= deviceIds.removeAll(getExpiredDevices());
            }
            needsPublishing |= this.changeAccessMode.get();
            for (final Integer deviceId : deviceIds) {
                SignalProtocolAddress ownDeviceAddress =
                        new SignalProtocolAddress(jid.asBareJid().toString(), deviceId);
                if (sessions.get(ownDeviceAddress) == null) {
                    FetchStatus status = fetchStatusMap.get(ownDeviceAddress);
                    if (status == null || status == FetchStatus.TIMEOUT) {
                        fetchStatusMap.put(ownDeviceAddress, FetchStatus.PENDING);
                        this.buildSessionFromPEP(ownDeviceAddress);
                    }
                }
            }
            if (needsPublishing) {
                // do not run next device list update notification through de-duplication (might get
                // skipped by CSI)
                this.lastDeviceListNotificationHash = 0;
                publishOwnDeviceId(deviceIds);
            }
        }
        final Set<Integer> oldSet = this.deviceIds.get(jid);
        final boolean changed = oldSet == null || oldSet.hashCode() != hash;
        this.deviceIds.put(jid, deviceIds);
        if (deviceIds.isEmpty()) {
            askAgainLater(jid);
        } else {
            deviceListRetryAt.remove(jid);
        }
        if (changed) {
            mXmppConnectionService.updateConversationUi(); // update the lock icon
            mXmppConnectionService.keyStatusUpdated(null);
            if (me) {
                mXmppConnectionService.updateAccountUi();
            }
        } else {
            Log.d(Config.LOGTAG, "skipped device list update because it hasn't changed");
        }
    }

    public void wipeOtherPepDevices() {
        if (pepBroken) {
            Log.d(
                    Config.LOGTAG,
                    getLogprefix(account)
                            + "wipeOtherPepDevices called, but PEP is broken. Ignoring... ");
            return;
        }
        Set<Integer> deviceIds = new HashSet<>();
        deviceIds.add(getOwnDeviceId());
        publishDeviceIdsAndRefineAccessModel(deviceIds);
    }

    /**
     * Phogram: takes one of our other devices off our published device list, so no new message is encrypted for it.
     * A device still running adds itself back the next time it connects; the app asks it to sign out first.
     */
    public void removeOwnDevice(final int deviceId) {
        if (pepBroken || deviceId == getOwnDeviceId()) {
            return;
        }
        final Set<Integer> current = getOwnDeviceIds();
        final Set<Integer> deviceIds = current == null ? new HashSet<>() : new HashSet<>(current);
        if (deviceIds.remove(deviceId)) {
            publishOwnDeviceId(deviceIds);
        }
    }

    public void distrustFingerprint(final String fingerprint) {
        final String fp = fingerprint.replaceAll("\\s", "");
        final FingerprintStatus fingerprintStatus = axolotlStore.getFingerprintStatus(fp);
        axolotlStore.setFingerprintStatus(fp, fingerprintStatus.toUntrusted());
    }

    private void publishOwnDeviceIdIfNeeded() {
        if (pepBroken) {
            Log.d(
                    Config.LOGTAG,
                    getLogprefix(account)
                            + "publishOwnDeviceIdIfNeeded called, but PEP is broken. Ignoring... ");
            return;
        }
        Iq packet =
                mXmppConnectionService
                        .getIqGenerator()
                        .retrieveDeviceIds(account.getJid().asBareJid());
        mXmppConnectionService.sendIqPacket(
                account,
                packet,
                response -> {
                    if (response.getType() == Iq.Type.TIMEOUT) {
                        Log.d(
                                Config.LOGTAG,
                                getLogprefix(account)
                                        + "Timeout received while retrieving own Device Ids.");
                    } else {
                        // TODO consider calling registerDevices only after item-not-found to
                        // account for broken PEPs
                        // TODO use new API
                        final Element item = IqParser.getItem(response);
                        final Set<Integer> deviceIds = IqParser.deviceIds(item);
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": retrieved own device list: "
                                        + deviceIds);
                        registerDevices(account.getJid().asBareJid(), deviceIds);
                    }
                });
    }

    private Set<Integer> getExpiredDevices() {
        Set<Integer> devices = new HashSet<>();
        for (XmppAxolotlSession session : findOwnSessions()) {
            if (session.getTrust().isActive()) {
                long diff = System.currentTimeMillis() - session.getTrust().getLastActivation();
                if (diff > Config.OMEMO_AUTO_EXPIRY) {
                    long lastMessageDiff =
                            System.currentTimeMillis()
                                    - mXmppConnectionService.databaseBackend
                                            .getLastTimeFingerprintUsed(
                                                    account, session.getFingerprint());
                    long hours = Math.round(lastMessageDiff / (1000 * 60.0 * 60.0));
                    if (lastMessageDiff > Config.OMEMO_AUTO_EXPIRY) {
                        devices.add(session.getRemoteAddress().getDeviceId());
                        session.setTrust(session.getTrust().toInactive());
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": added own device "
                                        + session.getFingerprint()
                                        + " to list of expired devices. Last message received "
                                        + hours
                                        + " hours ago");
                    } else {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": own device "
                                        + session.getFingerprint()
                                        + " was active "
                                        + hours
                                        + " hours ago");
                    }
                } // TODO print last activation diff
            }
        }
        return devices;
    }

    private void publishOwnDeviceId(final Set<Integer> deviceIds) {
        final Set<Integer> deviceIdsCopy = new HashSet<>(deviceIds);
        Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "publishing own device ids");
        if (deviceIdsCopy.isEmpty()) {
            if (numPublishTriesOnEmptyPep >= publishTriesThreshold) {
                Log.w(
                        Config.LOGTAG,
                        getLogprefix(account)
                                + "Own device publish attempt threshold exceeded, aborting...");
                pepBroken = true;
                return;
            } else {
                numPublishTriesOnEmptyPep++;
                Log.w(
                        Config.LOGTAG,
                        getLogprefix(account)
                                + "Own device list empty, attempting to publish (try "
                                + numPublishTriesOnEmptyPep
                                + ")");
            }
        } else {
            numPublishTriesOnEmptyPep = 0;
        }
        deviceIdsCopy.add(getOwnDeviceId());
        publishDeviceIdsAndRefineAccessModel(deviceIdsCopy);
    }

    private void publishDeviceIdsAndRefineAccessModel(Set<Integer> ids) {
        publishDeviceIdsAndRefineAccessModel(ids, true);
    }

    private void publishDeviceIdsAndRefineAccessModel(
            final Set<Integer> ids, final boolean firstAttempt) {
        final Bundle publishOptions =
                account.getXmppConnection().getFeatures().pepPublishOptions()
                        ? PublishOptions.openAccess()
                        : null;
        final var publish =
                mXmppConnectionService.getIqGenerator().publishDeviceIds(ids, publishOptions);
        mXmppConnectionService.sendIqPacket(
                account,
                publish,
                response -> {
                    final Element error =
                            response.getType() == Iq.Type.ERROR
                                    ? response.findChild("error")
                                    : null;
                    final boolean preConditionNotMet = PublishOptions.preconditionNotMet(response);
                    if (firstAttempt && preConditionNotMet) {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": precondition wasn't met for device list. pushing node"
                                        + " configuration");
                        mXmppConnectionService.pushNodeConfiguration(
                                account,
                                AxolotlService.PEP_DEVICE_LIST,
                                publishOptions,
                                new XmppConnectionService.OnConfigurationPushed() {
                                    @Override
                                    public void onPushSucceeded() {
                                        publishDeviceIdsAndRefineAccessModel(ids, false);
                                    }

                                    @Override
                                    public void onPushFailed() {
                                        publishDeviceIdsAndRefineAccessModel(ids, false);
                                    }
                                });
                    } else {
                        if (AxolotlService.this.changeAccessMode.compareAndSet(true, false)) {
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid() + ": done changing access mode");
                            account.setOption(Account.OPTION_REQUIRES_ACCESS_MODE_CHANGE, false);
                            mXmppConnectionService.databaseBackend.updateAccount(account);
                        }
                        if (response.getType() == Iq.Type.ERROR) {
                            if (preConditionNotMet) {
                                Log.d(
                                        Config.LOGTAG,
                                        account.getJid().asBareJid()
                                                + ": device list pre condition still not met on"
                                                + " second attempt");
                            } else if (error != null) {
                                pepBroken = true;
                                Log.d(
                                        Config.LOGTAG,
                                        getLogprefix(account)
                                                + "Error received while publishing own device id"
                                                + response.findChild("error"));
                            }
                        }
                    }
                });
    }

    public void publishDeviceVerificationAndBundle(
            final SignedPreKeyRecord signedPreKeyRecord,
            final Set<PreKeyRecord> preKeyRecords,
            final boolean announceAfter,
            final boolean wipe) {
        try {
            IdentityKey axolotlPublicKey = axolotlStore.getIdentityKeyPair().getPublicKey();
            PrivateKey x509PrivateKey =
                    KeyChain.getPrivateKey(mXmppConnectionService, account.getPrivateKeyAlias());
            X509Certificate[] chain =
                    KeyChain.getCertificateChain(
                            mXmppConnectionService, account.getPrivateKeyAlias());
            Signature verifier = Signature.getInstance("sha256WithRSA");
            verifier.initSign(x509PrivateKey, SECURE_RANDOM);
            verifier.update(axolotlPublicKey.serialize());
            byte[] signature = verifier.sign();
            final Iq packet =
                    mXmppConnectionService
                            .getIqGenerator()
                            .publishVerification(signature, chain, getOwnDeviceId());
            Log.d(
                    Config.LOGTAG,
                    AxolotlService.getLogprefix(account)
                            + ": publish verification for device "
                            + getOwnDeviceId());
            mXmppConnectionService.sendIqPacket(
                    account,
                    packet,
                    response -> {
                        String node = AxolotlService.PEP_VERIFICATION + ":" + getOwnDeviceId();
                        mXmppConnectionService.pushNodeConfiguration(
                                account,
                                node,
                                PublishOptions.openAccess(),
                                new XmppConnectionService.OnConfigurationPushed() {
                                    @Override
                                    public void onPushSucceeded() {
                                        Log.d(
                                                Config.LOGTAG,
                                                getLogprefix(account)
                                                        + "configured verification node to be world"
                                                        + " readable");
                                        publishDeviceBundle(
                                                signedPreKeyRecord,
                                                preKeyRecords,
                                                announceAfter,
                                                wipe);
                                    }

                                    @Override
                                    public void onPushFailed() {
                                        Log.d(
                                                Config.LOGTAG,
                                                getLogprefix(account)
                                                        + "unable to set access model on"
                                                        + " verification node");
                                        publishDeviceBundle(
                                                signedPreKeyRecord,
                                                preKeyRecords,
                                                announceAfter,
                                                wipe);
                                    }
                                });
                    });
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public void publishBundlesIfNeeded(final boolean announce, final boolean wipe) {
        if (pepBroken) {
            Log.d(
                    Config.LOGTAG,
                    getLogprefix(account)
                            + "publishBundlesIfNeeded called, but PEP is broken. Ignoring... ");
            return;
        }

        if (account.getXmppConnection().getFeatures().pepPublishOptions()) {
            this.changeAccessMode.set(
                    account.isOptionSet(Account.OPTION_REQUIRES_ACCESS_MODE_CHANGE));
        } else {
            if (account.setOption(Account.OPTION_REQUIRES_ACCESS_MODE_CHANGE, true)) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": server doesn’t support publish-options. setting for later"
                                + " access mode change");
                mXmppConnectionService.databaseBackend.updateAccount(account);
            }
        }
        if (this.changeAccessMode.get()) {
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": server gained publish-options capabilities. changing access"
                            + " model");
        }
        final Iq packet =
                mXmppConnectionService
                        .getIqGenerator()
                        .retrieveBundlesForDevice(account.getJid().asBareJid(), getOwnDeviceId());
        mXmppConnectionService.sendIqPacket(
                account,
                packet,
                response -> {
                    if (response.getType() == Iq.Type.TIMEOUT) {
                        return; // ignore timeout. do nothing
                    }

                    if (response.getType() == Iq.Type.ERROR) {
                        Element error = response.findChild("error");
                        if (error == null || !error.hasChild("item-not-found")) {
                            pepBroken = true;
                            Log.w(
                                    Config.LOGTAG,
                                    AxolotlService.getLogprefix(account)
                                            + "request for device bundles came back with something"
                                            + " other than item-not-found"
                                            + response);
                            return;
                        }
                    }

                    PreKeyBundle bundle = IqParser.bundle(response);
                    final Map<Integer, ECPublicKey> keys = IqParser.preKeyPublics(response);
                    boolean flush = false;
                    if (bundle == null) {
                        Log.w(
                                Config.LOGTAG,
                                AxolotlService.getLogprefix(account)
                                        + "Received invalid bundle:"
                                        + response);
                        bundle = new PreKeyBundle(-1, -1, -1, null, -1, null, null, null);
                        flush = true;
                    }
                    if (keys == null) {
                        Log.w(
                                Config.LOGTAG,
                                AxolotlService.getLogprefix(account)
                                        + "Received invalid prekeys:"
                                        + response);
                    }
                    try {
                        boolean changed = false;
                        // Validate IdentityKey
                        IdentityKeyPair identityKeyPair = axolotlStore.getIdentityKeyPair();
                        if (flush
                                || !identityKeyPair
                                        .getPublicKey()
                                        .equals(bundle.getIdentityKey())) {
                            Log.i(
                                    Config.LOGTAG,
                                    AxolotlService.getLogprefix(account)
                                            + "Adding own IdentityKey "
                                            + identityKeyPair.getPublicKey()
                                            + " to PEP.");
                            changed = true;
                        }

                        // Validate signedPreKeyRecord + ID
                        SignedPreKeyRecord signedPreKeyRecord;
                        int numSignedPreKeys = axolotlStore.getSignedPreKeysCount();
                        try {
                            signedPreKeyRecord =
                                    axolotlStore.loadSignedPreKey(bundle.getSignedPreKeyId());
                            if (flush
                                    || !bundle.getSignedPreKey()
                                            .equals(signedPreKeyRecord.getKeyPair().getPublicKey())
                                    || !Arrays.equals(
                                            bundle.getSignedPreKeySignature(),
                                            signedPreKeyRecord.getSignature())) {
                                Log.i(
                                        Config.LOGTAG,
                                        AxolotlService.getLogprefix(account)
                                                + "Adding new signedPreKey with ID "
                                                + (numSignedPreKeys + 1)
                                                + " to PEP.");
                                signedPreKeyRecord =
                                        KeyHelper.generateSignedPreKey(
                                                identityKeyPair, numSignedPreKeys + 1);
                                axolotlStore.storeSignedPreKey(
                                        signedPreKeyRecord.getId(), signedPreKeyRecord);
                                changed = true;
                            }
                        } catch (InvalidKeyIdException e) {
                            Log.i(
                                    Config.LOGTAG,
                                    AxolotlService.getLogprefix(account)
                                            + "Adding new signedPreKey with ID "
                                            + (numSignedPreKeys + 1)
                                            + " to PEP.");
                            signedPreKeyRecord =
                                    KeyHelper.generateSignedPreKey(
                                            identityKeyPair, numSignedPreKeys + 1);
                            axolotlStore.storeSignedPreKey(
                                    signedPreKeyRecord.getId(), signedPreKeyRecord);
                            changed = true;
                        }

                        // Validate PreKeys
                        Set<PreKeyRecord> preKeyRecords = new HashSet<>();
                        if (keys != null) {
                            for (Integer id : keys.keySet()) {
                                try {
                                    PreKeyRecord preKeyRecord = axolotlStore.loadPreKey(id);
                                    if (preKeyRecord
                                            .getKeyPair()
                                            .getPublicKey()
                                            .equals(keys.get(id))) {
                                        preKeyRecords.add(preKeyRecord);
                                    }
                                } catch (InvalidKeyIdException ignored) {
                                }
                            }
                        }
                        int newKeys = NUM_KEYS_TO_PUBLISH - preKeyRecords.size();
                        if (newKeys > 0) {
                            List<PreKeyRecord> newRecords =
                                    KeyHelper.generatePreKeys(
                                            axolotlStore.getCurrentPreKeyId() + 1, newKeys);
                            preKeyRecords.addAll(newRecords);
                            for (PreKeyRecord record : newRecords) {
                                axolotlStore.storePreKey(record.getId(), record);
                            }
                            changed = true;
                            Log.i(
                                    Config.LOGTAG,
                                    AxolotlService.getLogprefix(account)
                                            + "Adding "
                                            + newKeys
                                            + " new preKeys to PEP.");
                        }

                        if (changed || changeAccessMode.get()) {
                            if (account.getPrivateKeyAlias() != null && Config.X509_VERIFICATION) {
                                mXmppConnectionService.publishDisplayName(account);
                                publishDeviceVerificationAndBundle(
                                        signedPreKeyRecord, preKeyRecords, announce, wipe);
                            } else {
                                publishDeviceBundle(
                                        signedPreKeyRecord, preKeyRecords, announce, wipe);
                            }
                        } else {
                            Log.d(
                                    Config.LOGTAG,
                                    getLogprefix(account)
                                            + "Bundle "
                                            + getOwnDeviceId()
                                            + " in PEP was current");
                            if (wipe) {
                                wipeOtherPepDevices();
                            } else if (announce) {
                                Log.d(
                                        Config.LOGTAG,
                                        getLogprefix(account)
                                                + "Announcing device "
                                                + getOwnDeviceId());
                                publishOwnDeviceIdIfNeeded();
                            }
                        }
                    } catch (InvalidKeyException e) {
                        Log.e(
                                Config.LOGTAG,
                                AxolotlService.getLogprefix(account)
                                        + "Failed to publish bundle "
                                        + getOwnDeviceId()
                                        + ", reason: "
                                        + e.getMessage());
                    }
                });
    }

    private void publishDeviceBundle(
            SignedPreKeyRecord signedPreKeyRecord,
            Set<PreKeyRecord> preKeyRecords,
            final boolean announceAfter,
            final boolean wipe) {
        publishDeviceBundle(signedPreKeyRecord, preKeyRecords, announceAfter, wipe, true);
    }

    private void publishDeviceBundle(
            final SignedPreKeyRecord signedPreKeyRecord,
            final Set<PreKeyRecord> preKeyRecords,
            final boolean announceAfter,
            final boolean wipe,
            final boolean firstAttempt) {
        final Bundle publishOptions =
                account.getXmppConnection().getFeatures().pepPublishOptions()
                        ? PublishOptions.openAccess()
                        : null;
        final Iq publish =
                mXmppConnectionService
                        .getIqGenerator()
                        .publishBundles(
                                signedPreKeyRecord,
                                axolotlStore.getIdentityKeyPair().getPublicKey(),
                                preKeyRecords,
                                getOwnDeviceId(),
                                publishOptions);
        Log.d(
                Config.LOGTAG,
                AxolotlService.getLogprefix(account)
                        + ": Bundle "
                        + getOwnDeviceId()
                        + " in PEP not current. Publishing...");
        mXmppConnectionService.sendIqPacket(
                account,
                publish,
                response -> {
                    final boolean preconditionNotMet = PublishOptions.preconditionNotMet(response);
                    if (firstAttempt && preconditionNotMet) {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": precondition wasn't met for bundle. pushing node"
                                        + " configuration");
                        final String node = AxolotlService.PEP_BUNDLES + ":" + getOwnDeviceId();
                        mXmppConnectionService.pushNodeConfiguration(
                                account,
                                node,
                                publishOptions,
                                new XmppConnectionService.OnConfigurationPushed() {
                                    @Override
                                    public void onPushSucceeded() {
                                        publishDeviceBundle(
                                                signedPreKeyRecord,
                                                preKeyRecords,
                                                announceAfter,
                                                wipe,
                                                false);
                                    }

                                    @Override
                                    public void onPushFailed() {
                                        publishDeviceBundle(
                                                signedPreKeyRecord,
                                                preKeyRecords,
                                                announceAfter,
                                                wipe,
                                                false);
                                    }
                                });
                    } else if (response.getType() == Iq.Type.RESULT) {
                        Log.d(
                                Config.LOGTAG,
                                AxolotlService.getLogprefix(account)
                                        + "Successfully published bundle. ");
                        if (wipe) {
                            wipeOtherPepDevices();
                        } else if (announceAfter) {
                            Log.d(
                                    Config.LOGTAG,
                                    getLogprefix(account)
                                            + "Announcing device "
                                            + getOwnDeviceId());
                            publishOwnDeviceIdIfNeeded();
                        }
                    } else if (response.getType() == Iq.Type.ERROR) {
                        if (preconditionNotMet) {
                            Log.d(
                                    Config.LOGTAG,
                                    getLogprefix(account)
                                            + "bundle precondition still not met after second"
                                            + " attempt");
                        } else {
                            Log.d(
                                    Config.LOGTAG,
                                    getLogprefix(account)
                                            + "Error received while publishing bundle: "
                                            + response);
                        }
                        pepBroken = true;
                    }
                });
    }

    public void deleteOmemoIdentity() {
        mXmppConnectionService.deletePepNode(
                account, AxolotlService.PEP_BUNDLES + ":" + getOwnDeviceId());
        final Set<Integer> ownDeviceIds = getOwnDeviceIds();
        publishDeviceIdsAndRefineAccessModel(
                ownDeviceIds == null ? Collections.emptySet() : ownDeviceIds);
    }

    public ImmutableSet<Jid> getCryptoTargets(final Conversation conversation) {
        if (conversation.getMode() == Conversation.MODE_SINGLE) {
            return ImmutableSet.of(conversation.getAddress().asBareJid());
        } else {
            return conversation.getMucOptions().getMembers();
        }
    }

    public FingerprintStatus getFingerprintTrust(String fingerprint) {
        return axolotlStore.getFingerprintStatus(fingerprint);
    }

    public X509Certificate getFingerprintCertificate(String fingerprint) {
        return axolotlStore.getFingerprintCertificate(fingerprint);
    }

    public void setFingerprintTrust(final String fingerprint, final FingerprintStatus status) {
        axolotlStore.setFingerprintStatus(fingerprint, status);
        // TODO we decided to call this after a fingerprint gets toggled to update the 'your contact
        //  is using unverified devices text'; however this means the entire screen gets redrawn
        //  after a toggle which might be annoying or cause other weird UI glitches
        mXmppConnectionService.updateAccountUi();
    }

    private ListenableFuture<XmppAxolotlSession> verifySessionWithPEP(
            final XmppAxolotlSession session) {
        Log.d(
                Config.LOGTAG,
                "trying to verify fresh session ("
                        + session.getRemoteAddress().getName()
                        + ") with pep");
        final SignalProtocolAddress address = session.getRemoteAddress();
        final IdentityKey identityKey = session.getIdentityKey();
        final Jid jid;
        try {
            jid = Jid.of(address.getName());
        } catch (final IllegalArgumentException e) {
            fetchStatusMap.put(address, FetchStatus.SUCCESS);
            finishBuildingSessionsFromPEP(address);
            return Futures.immediateFuture(session);
        }
        final SettableFuture<XmppAxolotlSession> future = SettableFuture.create();
        final Iq packet =
                mXmppConnectionService
                        .getIqGenerator()
                        .retrieveVerificationForDevice(jid, address.getDeviceId());
        mXmppConnectionService.sendIqPacket(
                account,
                packet,
                response -> {
                    Pair<X509Certificate[], byte[]> verification = IqParser.verification(response);
                    if (verification != null) {
                        try {
                            Signature verifier = Signature.getInstance("sha256WithRSA");
                            verifier.initVerify(verification.first[0]);
                            verifier.update(identityKey.serialize());
                            if (verifier.verify(verification.second)) {
                                try {
                                    mXmppConnectionService
                                            .getMemorizingTrustManager()
                                            .getNonInteractive()
                                            .checkClientTrusted(verification.first, "RSA");
                                    String fingerprint = session.getFingerprint();
                                    Log.d(
                                            Config.LOGTAG,
                                            "verified session with x.509 signature. fingerprint"
                                                    + " was: "
                                                    + fingerprint);
                                    setFingerprintTrust(
                                            fingerprint,
                                            FingerprintStatus.createActiveVerified(true));
                                    axolotlStore.setFingerprintCertificate(
                                            fingerprint, verification.first[0]);
                                    fetchStatusMap.put(address, FetchStatus.SUCCESS_VERIFIED);
                                    Bundle information =
                                            CryptoHelper.extractCertificateInformation(
                                                    verification.first[0]);
                                    try {
                                        final String cn = information.getString("subject_cn");
                                        final Jid jid1 = Jid.of(address.getName());
                                        Log.d(
                                                Config.LOGTAG,
                                                "setting common name for " + jid1 + " to " + cn);
                                        account.getRoster().getContact(jid1).setCommonName(cn);
                                    } catch (final IllegalArgumentException ignored) {
                                        // ignored
                                    }
                                    finishBuildingSessionsFromPEP(address);
                                    future.set(session);
                                    return;
                                } catch (Exception e) {
                                    Log.d(Config.LOGTAG, "could not verify certificate");
                                }
                            }
                        } catch (Exception e) {
                            Log.d(Config.LOGTAG, "error during verification " + e.getMessage());
                        }
                    } else {
                        Log.d(Config.LOGTAG, "no verification found");
                    }
                    fetchStatusMap.put(address, FetchStatus.SUCCESS);
                    finishBuildingSessionsFromPEP(address);
                    future.set(session);
                });
        return future;
    }

    private void finishBuildingSessionsFromPEP(final SignalProtocolAddress address) {
        SignalProtocolAddress ownAddress =
                new SignalProtocolAddress(account.getJid().asBareJid().toString(), 0);
        Map<Integer, FetchStatus> own = fetchStatusMap.getAll(ownAddress.getName());
        Map<Integer, FetchStatus> remote = fetchStatusMap.getAll(address.getName());
        if (!own.containsValue(FetchStatus.PENDING) && !remote.containsValue(FetchStatus.PENDING)) {
            FetchStatus report = null;
            if (own.containsValue(FetchStatus.SUCCESS)
                    || remote.containsValue(FetchStatus.SUCCESS)) {
                report = FetchStatus.SUCCESS;
            } else if (own.containsValue(FetchStatus.SUCCESS_VERIFIED)
                    || remote.containsValue(FetchStatus.SUCCESS_VERIFIED)) {
                report = FetchStatus.SUCCESS_VERIFIED;
            } else if (own.containsValue(FetchStatus.SUCCESS_TRUSTED)
                    || remote.containsValue(FetchStatus.SUCCESS_TRUSTED)) {
                report = FetchStatus.SUCCESS_TRUSTED;
            } else if (own.containsValue(FetchStatus.ERROR)
                    || remote.containsValue(FetchStatus.ERROR)) {
                report = FetchStatus.ERROR;
            }
            mXmppConnectionService.keyStatusUpdated(report);
        }
        if (Config.REMOVE_BROKEN_DEVICES) {
            Set<Integer> ownDeviceIds = new HashSet<>(getOwnDeviceIds());
            boolean publish = false;
            for (Map.Entry<Integer, FetchStatus> entry : own.entrySet()) {
                int id = entry.getKey();
                if (entry.getValue() == FetchStatus.ERROR
                        && PREVIOUSLY_REMOVED_FROM_ANNOUNCEMENT.add(id)
                        && ownDeviceIds.remove(id)) {
                    publish = true;
                    Log.d(
                            Config.LOGTAG,
                            account.getJid().asBareJid()
                                    + ": error fetching own device with id "
                                    + id
                                    + ". removing from announcement");
                }
            }
            if (publish) {
                publishOwnDeviceId(ownDeviceIds);
            }
        }
    }

    public boolean hasEmptyDeviceList(Jid jid) {
        return !hasAny(jid) && (!deviceIds.containsKey(jid) || deviceIds.get(jid).isEmpty());
    }

    public void fetchDeviceIds(final Jid jid) {
        fetchDeviceIds(jid, null);
    }

    private void fetchDeviceIds(final Jid jid, OnDeviceIdsFetched callback) {
        final Iq packet;
        synchronized (this.fetchDeviceIdsMap) {
            List<OnDeviceIdsFetched> callbacks = this.fetchDeviceIdsMap.get(jid);
            if (callbacks != null) {
                if (callback != null) {
                    callbacks.add(callback);
                }
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": fetching device ids for "
                                + jid
                                + " already running. adding callback");
                packet = null;
            } else {
                callbacks = new ArrayList<>();
                if (callback != null) {
                    callbacks.add(callback);
                }
                this.fetchDeviceIdsMap.put(jid, callbacks);
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid() + ": fetching device ids for " + jid);
                packet = mXmppConnectionService.getIqGenerator().retrieveDeviceIds(jid);
            }
        }
        if (packet != null) {
            mXmppConnectionService.sendIqPacket(
                    account,
                    packet,
                    response -> {
                        if (response.getType() == Iq.Type.RESULT) {
                            fetchDeviceListStatus.put(jid, true);
                            jidsWithoutDeviceList.remove(jid);
                            // TODO use new API
                            final Element item = IqParser.getItem(response);
                            final Set<Integer> deviceIds = IqParser.deviceIds(item);
                            // Someone we have sessions with keeps them when the server has no list now.
                            if (!deviceIds.isEmpty() || hasEmptyDeviceList(jid)) {
                                registerDevices(jid, deviceIds);
                            }
                            final List<OnDeviceIdsFetched> callbacks;
                            synchronized (fetchDeviceIdsMap) {
                                callbacks = fetchDeviceIdsMap.remove(jid);
                            }
                            if (callbacks != null) {
                                for (OnDeviceIdsFetched c : callbacks) {
                                    c.fetched(jid, deviceIds);
                                }
                            }
                        } else {
                            if (response.getType() == Iq.Type.TIMEOUT) {
                                fetchDeviceListStatus.remove(jid);
                            } else {
                                fetchDeviceListStatus.put(jid, false);
                                askAgainLater(jid);
                                final var error = response.getError();
                                if (error != null && error.getCondition() instanceof Condition.ItemNotFound) {
                                    jidsWithoutDeviceList.add(jid);
                                }
                            }
                            final List<OnDeviceIdsFetched> callbacks;
                            synchronized (fetchDeviceIdsMap) {
                                callbacks = fetchDeviceIdsMap.remove(jid);
                            }
                            if (callbacks != null) {
                                for (OnDeviceIdsFetched c : callbacks) {
                                    c.fetched(jid, null);
                                }
                            }
                        }
                    });
        }
    }

    private void fetchDeviceIds(Collection<Jid> jids, final OnMultipleDeviceIdFetched callback) {
        final ArrayList<Jid> unfinishedJids = new ArrayList<>(jids);
        synchronized (unfinishedJids) {
            for (Jid jid : unfinishedJids) {
                fetchDeviceIds(
                        jid,
                        (j, deviceIds) -> {
                            synchronized (unfinishedJids) {
                                unfinishedJids.remove(j);
                                if (unfinishedJids.size() == 0 && callback != null) {
                                    callback.fetched();
                                }
                            }
                        });
            }
        }
    }

    private ListenableFuture<XmppAxolotlSession> buildSessionFromPEP(
            final SignalProtocolAddress address) {
        return buildSessionFromPEP(address, null);
    }

    private ListenableFuture<XmppAxolotlSession> buildSessionFromPEP(
            final SignalProtocolAddress address, OnSessionBuildFromPep callback) {
        final SettableFuture<XmppAxolotlSession> sessionSettableFuture = SettableFuture.create();
        Log.i(
                Config.LOGTAG,
                AxolotlService.getLogprefix(account)
                        + "Building new session for "
                        + address.toString());
        if (address.equals(getOwnAxolotlAddress())) {
            throw new AssertionError(
                    "We should NEVER build a session with ourselves. What happened here?!");
        }
        final Jid jid = Jid.of(address.getName());
        final boolean oneOfOurs = jid.asBareJid().equals(account.getJid().asBareJid());
        final Iq bundlesPacket =
                mXmppConnectionService
                        .getIqGenerator()
                        .retrieveBundlesForDevice(jid, address.getDeviceId());
        mXmppConnectionService.sendIqPacket(
                account,
                bundlesPacket,
                packet -> {
                    if (packet.getType() == Iq.Type.TIMEOUT) {
                        fetchStatusMap.put(address, FetchStatus.TIMEOUT);
                        sessionSettableFuture.setException(
                                new CryptoFailedException("Unable to build session. Timeout"));
                    } else if (packet.getType() == Iq.Type.RESULT) {
                        Log.d(
                                Config.LOGTAG,
                                AxolotlService.getLogprefix(account)
                                        + "Received preKey IQ packet, processing...");
                        final List<PreKeyBundle> preKeyBundleList = IqParser.preKeys(packet);
                        final PreKeyBundle bundle = IqParser.bundle(packet);
                        if (preKeyBundleList.isEmpty() || bundle == null) {
                            Log.e(
                                    Config.LOGTAG,
                                    AxolotlService.getLogprefix(account)
                                            + "preKey IQ packet invalid: "
                                            + packet);
                            fetchStatusMap.put(address, FetchStatus.ERROR);
                            finishBuildingSessionsFromPEP(address);
                            if (callback != null) {
                                callback.onSessionBuildFailed();
                            }
                            sessionSettableFuture.setException(
                                    new CryptoFailedException(
                                            "Unable to build session. IQ Packet Invalid"));
                            return;
                        }
                        Random random = new Random();
                        final PreKeyBundle preKey =
                                preKeyBundleList.get(random.nextInt(preKeyBundleList.size()));
                        if (preKey == null) {
                            // should never happen
                            fetchStatusMap.put(address, FetchStatus.ERROR);
                            finishBuildingSessionsFromPEP(address);
                            if (callback != null) {
                                callback.onSessionBuildFailed();
                            }
                            sessionSettableFuture.setException(
                                    new CryptoFailedException(
                                            "Unable to build session. No suitable PreKey found"));
                            return;
                        }

                        final PreKeyBundle preKeyBundle =
                                new PreKeyBundle(
                                        0,
                                        address.getDeviceId(),
                                        preKey.getPreKeyId(),
                                        preKey.getPreKey(),
                                        bundle.getSignedPreKeyId(),
                                        bundle.getSignedPreKey(),
                                        bundle.getSignedPreKeySignature(),
                                        bundle.getIdentityKey());

                        try {
                            SessionBuilder builder = new SessionBuilder(axolotlStore, address);
                            builder.process(preKeyBundle);
                            XmppAxolotlSession session =
                                    new XmppAxolotlSession(
                                            account,
                                            axolotlStore,
                                            address,
                                            bundle.getIdentityKey());
                            sessions.put(address, session);
                            if (Config.X509_VERIFICATION) {
                                sessionSettableFuture.setFuture(
                                        verifySessionWithPEP(
                                                session)); // TODO; maybe inject callback in here
                                // too
                            } else {
                                FingerprintStatus status =
                                        getFingerprintTrust(
                                                CryptoHelper.bytesToHex(
                                                        bundle.getIdentityKey()
                                                                .getPublicKey()
                                                                .serialize()));
                                FetchStatus fetchStatus;
                                if (status != null && status.isVerified()) {
                                    fetchStatus = FetchStatus.SUCCESS_VERIFIED;
                                } else if (status != null && status.isTrusted()) {
                                    fetchStatus = FetchStatus.SUCCESS_TRUSTED;
                                } else {
                                    fetchStatus = FetchStatus.SUCCESS;
                                }
                                fetchStatusMap.put(address, fetchStatus);
                                finishBuildingSessionsFromPEP(address);
                                if (callback != null) {
                                    callback.onSessionBuildSuccessful();
                                }
                                sessionSettableFuture.set(session);
                            }
                        } catch (UntrustedIdentityException | InvalidKeyException e) {
                            Log.e(
                                    Config.LOGTAG,
                                    AxolotlService.getLogprefix(account)
                                            + "Error building session for "
                                            + address
                                            + ": "
                                            + e.getClass().getName()
                                            + ", "
                                            + e.getMessage());
                            fetchStatusMap.put(address, FetchStatus.ERROR);
                            finishBuildingSessionsFromPEP(address);
                            if (oneOfOurs && cleanedOwnDeviceIds.add(address.getDeviceId())) {
                                removeFromDeviceAnnouncement(address.getDeviceId());
                            }
                            if (callback != null) {
                                callback.onSessionBuildFailed();
                            }
                            sessionSettableFuture.setException(new CryptoFailedException(e));
                        }
                    } else {
                        fetchStatusMap.put(address, FetchStatus.ERROR);
                        Element error = packet.findChild("error");
                        boolean itemNotFound = error != null && error.hasChild("item-not-found");
                        Log.d(
                                Config.LOGTAG,
                                getLogprefix(account)
                                        + "Error received while building session:"
                                        + packet.findChild("error"));
                        finishBuildingSessionsFromPEP(address);
                        if (oneOfOurs
                                && itemNotFound
                                && cleanedOwnDeviceIds.add(address.getDeviceId())) {
                            removeFromDeviceAnnouncement(address.getDeviceId());
                        }
                        if (callback != null) {
                            callback.onSessionBuildFailed();
                        }
                        sessionSettableFuture.setException(
                                new CryptoFailedException(
                                        "Unable to build session. IQ Packet Error"));
                    }
                });
        return sessionSettableFuture;
    }

    private void removeFromDeviceAnnouncement(Integer id) {
        HashSet<Integer> temp = new HashSet<>(getOwnDeviceIds());
        if (temp.remove(id)) {
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + " remove own device id "
                            + id
                            + " from announcement. devices left:"
                            + temp);
            publishOwnDeviceId(temp);
        }
    }

    public Set<SignalProtocolAddress> findDevicesWithoutSession(final Conversation conversation) {
        Set<SignalProtocolAddress> addresses = new HashSet<>();
        for (Jid jid : getCryptoTargets(conversation)) {
            Log.d(
                    Config.LOGTAG,
                    AxolotlService.getLogprefix(account)
                            + "Finding devices without session for "
                            + jid);
            final Set<Integer> ids = deviceIds.get(jid);
            if (ids != null && !ids.isEmpty()) {
                for (Integer foreignId : ids) {
                    SignalProtocolAddress address =
                            new SignalProtocolAddress(jid.toString(), foreignId);
                    if (sessions.get(address) == null) {
                        IdentityKey identityKey =
                                axolotlStore
                                        .loadSession(address)
                                        .getSessionState()
                                        .getRemoteIdentityKey();
                        if (identityKey != null) {
                            Log.d(
                                    Config.LOGTAG,
                                    AxolotlService.getLogprefix(account)
                                            + "Already have session for "
                                            + address
                                            + ", adding to cache...");
                            XmppAxolotlSession session =
                                    new XmppAxolotlSession(
                                            account, axolotlStore, address, identityKey);
                            sessions.put(address, session);
                        } else {
                            Log.d(
                                    Config.LOGTAG,
                                    AxolotlService.getLogprefix(account)
                                            + "Found device "
                                            + jid
                                            + ":"
                                            + foreignId);
                            if (fetchStatusMap.get(address) != FetchStatus.ERROR) {
                                addresses.add(address);
                            } else {
                                Log.d(
                                        Config.LOGTAG,
                                        getLogprefix(account)
                                                + "skipping over "
                                                + address
                                                + " because it's broken");
                            }
                        }
                    }
                }
            } else {
                mXmppConnectionService.keyStatusUpdated(FetchStatus.ERROR);
                Log.w(
                        Config.LOGTAG,
                        AxolotlService.getLogprefix(account) + "Have no target devices in PEP!");
            }
        }
        Set<Integer> ownIds = this.deviceIds.get(account.getJid().asBareJid());
        for (Integer ownId : (ownIds != null ? ownIds : new HashSet<Integer>())) {
            SignalProtocolAddress address =
                    new SignalProtocolAddress(account.getJid().asBareJid().toString(), ownId);
            if (sessions.get(address) == null) {
                IdentityKey identityKey =
                        axolotlStore.loadSession(address).getSessionState().getRemoteIdentityKey();
                if (identityKey != null) {
                    Log.d(
                            Config.LOGTAG,
                            AxolotlService.getLogprefix(account)
                                    + "Already have session for "
                                    + address
                                    + ", adding to cache...");
                    XmppAxolotlSession session =
                            new XmppAxolotlSession(account, axolotlStore, address, identityKey);
                    sessions.put(address, session);
                } else {
                    Log.d(
                            Config.LOGTAG,
                            AxolotlService.getLogprefix(account)
                                    + "Found device "
                                    + account.getJid().asBareJid()
                                    + ":"
                                    + ownId);
                    if (fetchStatusMap.get(address) != FetchStatus.ERROR) {
                        addresses.add(address);
                    } else {
                        Log.d(
                                Config.LOGTAG,
                                getLogprefix(account)
                                        + "skipping over "
                                        + address
                                        + " because it's broken");
                    }
                }
            }
        }

        return addresses;
    }

    public boolean createSessionsIfNeeded(final Conversation conversation) {
        final var targets = getCryptoTargets(conversation);
        final var jidsWithEmptyDeviceList = Collections2.filter(targets, this::hasEmptyDeviceList);
        Log.d(
                Config.LOGTAG,
                account.getJid().asBareJid()
                        + ": createSessionsIfNeeded() - jids with empty device list: "
                        + jidsWithEmptyDeviceList);
        if (jidsWithEmptyDeviceList.isEmpty()) {
            return createSessionsIfNeededActual(conversation);
        } else {
            fetchDeviceIds(
                    jidsWithEmptyDeviceList, () -> createSessionsIfNeededActual(conversation));
            return true;
        }
    }

    private boolean createSessionsIfNeededActual(final Conversation conversation) {
        Log.i(
                Config.LOGTAG,
                AxolotlService.getLogprefix(account) + "Creating axolotl sessions if needed...");
        boolean newSessions = false;
        final List<SignalProtocolAddress> toFetch = new ArrayList<>();
        Set<SignalProtocolAddress> addresses = findDevicesWithoutSession(conversation);
        for (SignalProtocolAddress address : addresses) {
            Log.d(
                    Config.LOGTAG,
                    AxolotlService.getLogprefix(account)
                            + "Processing device: "
                            + address.toString());
            final FetchStatus status;
            // Two chats that share a member get ready at the same time; only one of them asks.
            synchronized (this.fetchStatusMap) {
                status = fetchStatusMap.get(address);
                if (status == null || status == FetchStatus.TIMEOUT) {
                    fetchStatusMap.put(address, FetchStatus.PENDING);
                    toFetch.add(address);
                }
            }
            if (status == null || status == FetchStatus.TIMEOUT) {
                newSessions = true;
            } else if (status == FetchStatus.PENDING) {
                newSessions = true;
            } else {
                Log.d(
                        Config.LOGTAG,
                        AxolotlService.getLogprefix(account)
                                + "Already fetching bundle for "
                                + address);
            }
        }
        for (final SignalProtocolAddress address : toFetch) {
            this.buildSessionFromPEP(address);
        }

        return newSessions;
    }

    public enum SessionReadiness {
        READY,
        NO_OMEMO,
        FAILED
    }

    /**
     * Gets a one-to-one chat ready to encrypt, for an app that has no screen waiting for keys the
     * way Conversations' does: fetches the contact's device list and keys and builds the sessions.
     * Blocks until that is done, so it must not be called on the engine's own threads.
     */
    public SessionReadiness prepareSessions(
            final Conversation conversation, final long timeoutMillis) {
        if (conversation.getContact().isSelf()) {
            return SessionReadiness.READY;
        }
        final long deadline = System.currentTimeMillis() + timeoutMillis;
        final boolean room = conversation.getMode() == Conversation.MODE_MULTI;
        if (room) {
            return prepareRoomSessions(conversation, deadline);
        }
        final Jid jid = conversation.getAddress().asBareJid();
        try {
            while (!account.isOnlineAndConnected()) {
                // Existing sessions are enough, and the engine sends the message once online.
                if (hasTrustedSession(conversation)) {
                    return SessionReadiness.READY;
                }
                if (System.currentTimeMillis() > deadline) {
                    return SessionReadiness.FAILED;
                }
                Thread.sleep(SESSION_POLL_MILLIS);
            }
            if (hasEmptyDeviceList(jid)) {
                final CountDownLatch fetched = new CountDownLatch(1);
                final AtomicReference<Set<Integer>> devices = new AtomicReference<>();
                fetchDeviceIds(
                        jid,
                        (j, ids) -> {
                            devices.set(ids);
                            fetched.countDown();
                        });
                if (!fetched.await(
                        deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS)) {
                    return SessionReadiness.FAILED;
                }
                final Set<Integer> ids = devices.get();
                if (ids == null) {
                    return jidsWithoutDeviceList.contains(jid)
                            ? SessionReadiness.NO_OMEMO
                            : SessionReadiness.FAILED;
                }
                if (ids.isEmpty()) {
                    return SessionReadiness.NO_OMEMO;
                }
            }
            createSessionsIfNeededActual(conversation);
            final var targets = getCryptoTargets(conversation);
            while (hasPendingKeyFetches(targets) && System.currentTimeMillis() < deadline) {
                Thread.sleep(SESSION_POLL_MILLIS);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return SessionReadiness.FAILED;
        }
        return hasTrustedSession(conversation) ? SessionReadiness.READY : SessionReadiness.FAILED;
    }

    /**
     * A room encrypts to whoever is a member now, so a removed member stops receiving keys and a
     * new one gets them only from here on. Conversations' screen accepted the members; this does.
     */
    private SessionReadiness prepareRoomSessions(
            final Conversation conversation, final long deadline) {
        try {
            // Until the join is complete, only some of the members are known.
            while (!account.isOnlineAndConnected()
                    || !conversation.getMucOptions().online()
                    || isJoinInProgress(conversation)) {
                // With sessions to the members already there, the message can wait in the engine,
                // which sends it once the room is joined again, instead of here.
                if (!conversation.getAcceptedCryptoTargets().isEmpty()
                        && hasTrustedSession(conversation)) {
                    return SessionReadiness.READY;
                }
                if (System.currentTimeMillis() > deadline) {
                    return SessionReadiness.FAILED;
                }
                Thread.sleep(SESSION_POLL_MILLIS);
            }
            return buildRoomSessions(conversation, deadline);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return SessionReadiness.FAILED;
        }
    }

    private SessionReadiness buildRoomSessions(final Conversation conversation, final long deadline)
            throws InterruptedException {
        final var members = getCryptoTargets(conversation);
        if (!conversation.getAcceptedCryptoTargets().equals(members)) {
            conversation.setAcceptedCryptoTargets(members);
            mXmppConnectionService.databaseBackend.updateConversation(conversation);
        }
        if (members.isEmpty()) {
            return SessionReadiness.READY;
        }
        forgetFinishedWaits(members);
        fetchDevicesOfMembers(members, hasTrustedSession(conversation), deadline);
        createSessionsIfNeededActual(conversation);
        while (isWorthWaitingFor(members) && System.currentTimeMillis() < deadline) {
            Thread.sleep(SESSION_POLL_MILLIS);
        }
        return hasTrustedSession(conversation) ? SessionReadiness.READY : SessionReadiness.FAILED;
    }

    private boolean isJoinInProgress(final Conversation conversation) {
        return account.getXmppConnection()
                .getManager(MultiUserChatManager.class)
                .isJoinInProgress(conversation);
    }

    /**
     * Gets a room's keys ready before a message needs them, and looks for devices that members who
     * are no contacts added or removed. Returns at once, and asks for little when all is fresh. It
     * looks for those devices only while mayRefresh says so, since it takes a request for each member
     * and a server that limits how fast we send would hold a message back behind them.
     */
    public void prepareInBackground(
            final Conversation conversation, final BooleanSupplier mayRefresh) {
        if (conversation.getMode() != Conversation.MODE_MULTI
                || conversation.getNextEncryption() != Message.ENCRYPTION_AXOLOTL
                || !preparing.add(conversation.getUuid())) {
            return;
        }
        BACKGROUND.execute(
                () -> {
                    try {
                        if (!account.isOnlineAndConnected()
                                || !conversation.getMucOptions().online()
                                || isJoinInProgress(conversation)) {
                            return;
                        }
                        final long deadline =
                                System.currentTimeMillis() + BACKGROUND_TIMEOUT_MILLIS;
                        final var members = getCryptoTargets(conversation);
                        fetchDevicesOfMembers(members, true, deadline);
                        createSessionsIfNeededActual(conversation);
                        if (refreshDevices(members, mayRefresh, deadline)) {
                            createSessionsIfNeededActual(conversation);
                        }
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        preparing.remove(conversation.getUuid());
                    }
                });
    }

    /**
     * Runs then once the room's messages can be encrypted for all who are members now, or after a
     * while without those whose keys did not come.
     */
    public void whenMembersReady(final Conversation conversation, final Runnable then) {
        BACKGROUND.execute(
                () -> {
                    try {
                        buildRoomSessions(
                                conversation, System.currentTimeMillis() + JOIN_TIMEOUT_MILLIS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        then.run();
                    }
                });
    }

    /**
     * Asks for the device lists of the members who have none here, several at a time, and waits for
     * the answers. Someone the server had none for is left to refreshDevices, unless the room has
     * nobody else to encrypt to.
     */
    private void fetchDevicesOfMembers(
            final Collection<Jid> members, final boolean skipKnownWithout, final long deadline)
            throws InterruptedException {
        final Semaphore requests = new Semaphore(DEVICE_LIST_REQUESTS);
        for (final Jid member : members) {
            if (!hasEmptyDeviceList(member)
                    || (skipKnownWithout && deviceListRetryAt.containsKey(member))) {
                continue;
            }
            if (!requests.tryAcquire(remaining(deadline), TimeUnit.MILLISECONDS)) {
                return;
            }
            fetchDeviceIds(member, (jid, ids) -> requests.release());
        }
        requests.tryAcquire(DEVICE_LIST_REQUESTS, remaining(deadline), TimeUnit.MILLISECONDS);
    }

    private static long remaining(final long deadline) {
        return Math.max(0, deadline - System.currentTimeMillis());
    }

    /**
     * Asks again for members the server had no devices for a minute ago, and for those whose changes
     * we are not told of. No message waits for it: a device found here gets the next one.
     */
    private boolean refreshDevices(
            final Collection<Jid> members, final BooleanSupplier mayRefresh, final long deadline)
            throws InterruptedException {
        final Semaphore requests = new Semaphore(BACKGROUND_REQUESTS);
        boolean asked = false;
        for (final Jid member : members) {
            if (!isDeviceListStale(member)) {
                continue;
            }
            if (!requests.tryAcquire(remaining(deadline), TimeUnit.MILLISECONDS)
                    || !mayRefresh.getAsBoolean()) {
                // The rest stay stale, so the next time goes on with them.
                return asked;
            }
            asked = true;
            fetchDeviceIds(
                    member,
                    (jid, ids) -> {
                        deviceListStaleAt.put(
                                jid,
                                SystemClock.elapsedRealtime()
                                        + (ids == null
                                                ? DEVICE_LIST_RETRY_MILLIS
                                                : DEVICE_LIST_FRESH_MILLIS));
                        requests.release();
                    });
        }
        requests.tryAcquire(BACKGROUND_REQUESTS, remaining(deadline), TimeUnit.MILLISECONDS);
        return asked;
    }

    private boolean isDeviceListStale(final Jid jid) {
        final long now = SystemClock.elapsedRealtime();
        if (hasEmptyDeviceList(jid)) {
            final Long retryAt = deviceListRetryAt.get(jid);
            return retryAt != null && now >= retryAt;
        }
        final Contact contact = account.getRoster().getContactFromContactList(jid);
        if (contact != null && contact.mutualPresenceSubscription()) {
            return false;
        }
        final Long staleAt = deviceListStaleAt.get(jid);
        return staleAt == null || now >= staleAt;
    }

    private void askAgainLater(final Jid jid) {
        deviceListRetryAt.put(jid, SystemClock.elapsedRealtime() + DEVICE_LIST_RETRY_MILLIS);
    }

    private void forgetFinishedWaits(final Collection<Jid> members) {
        final Jid self = account.getJid().asBareJid();
        if (!hasPendingKeyFetch(self)) {
            waitingSince.remove(self);
        }
        for (final Jid member : members) {
            if (!hasPendingKeyFetch(member)) {
                waitingSince.remove(member);
            }
        }
    }

    /**
     * Whether keys of a member, or of our own devices, are still coming. Someone whose keys have not
     * come after a minute no longer holds back each message; they are used once they come.
     */
    private boolean isWorthWaitingFor(final Collection<Jid> members) {
        final long now = SystemClock.elapsedRealtime();
        boolean waiting = isWorthWaitingFor(account.getJid().asBareJid(), now);
        for (final Jid member : members) {
            waiting |= isWorthWaitingFor(member, now);
        }
        return waiting;
    }

    private boolean isWorthWaitingFor(final Jid jid, final long now) {
        if (!hasPendingKeyFetch(jid)) {
            waitingSince.remove(jid);
            return false;
        }
        final Long since = waitingSince.putIfAbsent(jid, now);
        return since == null || now - since < MEMBER_WAIT_MILLIS;
    }

    private boolean hasPendingKeyFetch(final Jid jid) {
        if (fetchStatusMap.getAll(jid.asBareJid().toString()).containsValue(FetchStatus.PENDING)) {
            return true;
        }
        if (deviceListRetryAt.containsKey(jid) || !hasEmptyDeviceList(jid)) {
            // Asked in the background, see refreshDevices.
            return false;
        }
        synchronized (this.fetchDeviceIdsMap) {
            return this.fetchDeviceIdsMap.containsKey(jid);
        }
    }

    private Set<Integer> fetchDevicesBlocking(final Jid jid, final long deadline)
            throws InterruptedException {
        final CountDownLatch fetched = new CountDownLatch(1);
        final AtomicReference<Set<Integer>> devices = new AtomicReference<>();
        fetchDeviceIds(
                jid,
                (j, ids) -> {
                    devices.set(ids);
                    fetched.countDown();
                });
        fetched.await(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
        return devices.get();
    }

    /** Whether someone can receive OMEMO, asked before adding them to an encrypted room. */
    public boolean publishesOmemo(final Jid jid, final long timeoutMillis) {
        final Jid address = jid.asBareJid();
        if (!hasEmptyDeviceList(address)) {
            return true;
        }
        try {
            final Set<Integer> ids =
                    fetchDevicesBlocking(address, System.currentTimeMillis() + timeoutMillis);
            return ids != null && !ids.isEmpty();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean hasTrustedSession(final Conversation conversation) {
        for (final XmppAxolotlSession session : findSessionsForConversation(conversation)) {
            if (session.getTrust().isTrustedAndActive()) {
                return true;
            }
        }
        return false;
    }

    public boolean trustedSessionVerified(final Conversation conversation) {
        final Set<XmppAxolotlSession> sessions = new HashSet<>();
        sessions.addAll(findSessionsForConversation(conversation));
        sessions.addAll(findOwnSessions());
        boolean verified = false;
        for (XmppAxolotlSession session : sessions) {
            if (session.getTrust().isTrustedAndActive()) {
                if (session.getTrust().getTrust() == FingerprintStatus.Trust.VERIFIED_X509) {
                    verified = true;
                } else {
                    return false;
                }
            }
        }
        return verified;
    }

    public boolean hasPendingKeyFetches(final Collection<Jid> jids) {
        SignalProtocolAddress ownAddress =
                new SignalProtocolAddress(account.getJid().asBareJid().toString(), 0);
        if (fetchStatusMap.getAll(ownAddress.getName()).containsValue(FetchStatus.PENDING)) {
            return true;
        }
        for (final Jid jid : jids) {
            if (hasPendingKeyFetch(jid)) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private boolean buildHeader(XmppAxolotlMessage axolotlMessage, Conversation c) {
        Set<XmppAxolotlSession> remoteSessions = findSessionsForConversation(c);
        final boolean acceptEmpty =
                (c.getMode() == Conversation.MODE_MULTI && c.getMucOptions().getUserCount() == 0)
                        || c.getContact().isSelf();
        Collection<XmppAxolotlSession> ownSessions = findOwnSessions();
        if (remoteSessions.isEmpty() && !acceptEmpty) {
            return false;
        }
        for (XmppAxolotlSession session : remoteSessions) {
            axolotlMessage.addDevice(session);
        }
        for (XmppAxolotlSession session : ownSessions) {
            axolotlMessage.addDevice(session);
        }

        return true;
    }

    // this is being used for private muc messages only
    private boolean buildHeader(XmppAxolotlMessage axolotlMessage, Jid jid) {
        if (jid == null) {
            return false;
        }
        HashSet<XmppAxolotlSession> sessions = new HashSet<>();
        sessions.addAll(this.sessions.getAll(getAddressForJid(jid).getName()).values());
        if (sessions.isEmpty()) {
            return false;
        }
        sessions.addAll(findOwnSessions());
        for (XmppAxolotlSession session : sessions) {
            axolotlMessage.addDevice(session);
        }
        return true;
    }

    @Nullable
    public XmppAxolotlMessage encrypt(Message message) {
        final XmppAxolotlMessage axolotlMessage =
                new XmppAxolotlMessage(account.getJid().asBareJid(), getOwnDeviceId());
        final String content;
        if (message.hasFileOnRemoteHost()) {
            content = message.getFileParams().url;
        } else {
            content = message.getBody();
        }
        try {
            axolotlMessage.encrypt(content);
        } catch (CryptoFailedException e) {
            Log.w(
                    Config.LOGTAG,
                    getLogprefix(account) + "Failed to encrypt message: " + e.getMessage());
            return null;
        }

        final boolean success;
        if (message.isPrivateMessage()) {
            success = buildHeader(axolotlMessage, message.getTrueCounterpart());
        } else {
            success = buildHeader(axolotlMessage, (Conversation) message.getConversation());
        }
        return success ? axolotlMessage : null;
    }

    public void preparePayloadMessage(final Message message, final boolean delay) {
        executor.execute(
                new Runnable() {
                    @Override
                    public void run() {
                        final long started = SystemClock.elapsedRealtime();
                        XmppAxolotlMessage axolotlMessage = encrypt(message);
                        if (axolotlMessage == null) {
                            mXmppConnectionService.markMessage(message, Message.STATUS_SEND_FAILED);
                            // mXmppConnectionService.updateConversationUi();
                        } else {
                            Log.d(
                                    Config.LOGTAG,
                                    AxolotlService.getLogprefix(account)
                                            + "Generated message, caching: "
                                            + message.getUuid());
                            mXmppConnectionService.notifyMessageEncrypted(
                                    message,
                                    axolotlMessage.countKeys(),
                                    axolotlMessage.countKeyBytes(),
                                    SystemClock.elapsedRealtime() - started);
                            messageCache.put(message.getUuid(), axolotlMessage);
                            mXmppConnectionService.resendMessage(message, delay);
                        }
                    }
                });
    }

    private OmemoVerifiedIceUdpTransportInfo encrypt(
            final IceUdpTransportInfo element, final XmppAxolotlSession session)
            throws CryptoFailedException {
        final OmemoVerifiedIceUdpTransportInfo transportInfo =
                new OmemoVerifiedIceUdpTransportInfo();
        transportInfo.setAttributes(element.getAttributes());
        for (final Element child : element.getChildren()) {
            if ("fingerprint".equals(child.getName())
                    && Namespace.JINGLE_APPS_DTLS.equals(child.getNamespace())) {
                final Element fingerprint =
                        new Element("fingerprint", Namespace.OMEMO_DTLS_SRTP_VERIFICATION);
                fingerprint.setAttribute("setup", child.getAttribute("setup"));
                fingerprint.setAttribute("hash", child.getAttribute("hash"));
                final XmppAxolotlMessage axolotlMessage =
                        new XmppAxolotlMessage(account.getJid().asBareJid(), getOwnDeviceId());
                final String content = child.getContent();
                axolotlMessage.encrypt(content);
                axolotlMessage.addDevice(session, true);
                fingerprint.addChild(axolotlMessage.toElement());
                transportInfo.addChild(fingerprint);
            } else {
                transportInfo.addChild(child);
            }
        }
        return transportInfo;
    }

    public ListenableFuture<OmemoVerifiedPayload<OmemoVerifiedRtpContentMap>> encrypt(
            final RtpContentMap rtpContentMap, final Jid jid, final int deviceId) {
        return Futures.transformAsync(
                getSession(jid, deviceId),
                session -> encrypt(rtpContentMap, session),
                MoreExecutors.directExecutor());
    }

    private ListenableFuture<OmemoVerifiedPayload<OmemoVerifiedRtpContentMap>> encrypt(
            final RtpContentMap rtpContentMap, final XmppAxolotlSession session) {
        if (Config.REQUIRE_RTP_VERIFICATION) {
            requireVerification(session);
        }
        final ImmutableMap.Builder<
                        String, DescriptionTransport<RtpDescription, IceUdpTransportInfo>>
                descriptionTransportBuilder = new ImmutableMap.Builder<>();
        final OmemoVerification omemoVerification = new OmemoVerification();
        omemoVerification.setDeviceId(session.getRemoteAddress().getDeviceId());
        omemoVerification.setSessionFingerprint(session.getFingerprint());
        for (final Map.Entry<String, DescriptionTransport<RtpDescription, IceUdpTransportInfo>>
                content : rtpContentMap.contents.entrySet()) {
            final DescriptionTransport<RtpDescription, IceUdpTransportInfo> descriptionTransport =
                    content.getValue();
            final OmemoVerifiedIceUdpTransportInfo encryptedTransportInfo;
            try {
                encryptedTransportInfo = encrypt(descriptionTransport.transport, session);
            } catch (final CryptoFailedException e) {
                return Futures.immediateFailedFuture(e);
            }
            descriptionTransportBuilder.put(
                    content.getKey(),
                    new DescriptionTransport<>(
                            descriptionTransport.senders,
                            descriptionTransport.description,
                            encryptedTransportInfo));
        }
        return Futures.immediateFuture(
                new OmemoVerifiedPayload<>(
                        omemoVerification,
                        new OmemoVerifiedRtpContentMap(
                                rtpContentMap.group, descriptionTransportBuilder.build())));
    }

    private ListenableFuture<XmppAxolotlSession> getSession(final Jid jid, final int deviceId) {
        final SignalProtocolAddress address =
                new SignalProtocolAddress(jid.asBareJid().toString(), deviceId);
        final XmppAxolotlSession session = sessions.get(address);
        if (session == null) {
            return buildSessionFromPEP(address);
        }
        return Futures.immediateFuture(session);
    }

    public ListenableFuture<OmemoVerifiedPayload<RtpContentMap>> decrypt(
            OmemoVerifiedRtpContentMap omemoVerifiedRtpContentMap, final Jid from) {
        final ImmutableMap.Builder<
                        String, DescriptionTransport<RtpDescription, IceUdpTransportInfo>>
                descriptionTransportBuilder = new ImmutableMap.Builder<>();
        final OmemoVerification omemoVerification = new OmemoVerification();
        final ImmutableList.Builder<ListenableFuture<XmppAxolotlSession>> pepVerificationFutures =
                new ImmutableList.Builder<>();
        for (final Map.Entry<String, DescriptionTransport<RtpDescription, IceUdpTransportInfo>>
                content : omemoVerifiedRtpContentMap.contents.entrySet()) {
            final DescriptionTransport<RtpDescription, IceUdpTransportInfo> descriptionTransport =
                    content.getValue();
            final OmemoVerifiedPayload<IceUdpTransportInfo> decryptedTransport;
            try {
                decryptedTransport =
                        decrypt(
                                (OmemoVerifiedIceUdpTransportInfo) descriptionTransport.transport,
                                from,
                                pepVerificationFutures);
            } catch (CryptoFailedException e) {
                return Futures.immediateFailedFuture(e);
            }
            omemoVerification.setOrEnsureEqual(decryptedTransport);
            descriptionTransportBuilder.put(
                    content.getKey(),
                    new DescriptionTransport<>(
                            descriptionTransport.senders,
                            descriptionTransport.description,
                            decryptedTransport.payload));
        }
        processPostponed();
        final ImmutableList<ListenableFuture<XmppAxolotlSession>> sessionFutures =
                pepVerificationFutures.build();
        return Futures.transform(
                Futures.allAsList(sessionFutures),
                sessions -> {
                    if (Config.REQUIRE_RTP_VERIFICATION) {
                        for (XmppAxolotlSession session : sessions) {
                            requireVerification(session);
                        }
                    }
                    return new OmemoVerifiedPayload<>(
                            omemoVerification,
                            new RtpContentMap(
                                    omemoVerifiedRtpContentMap.group,
                                    descriptionTransportBuilder.build()));
                },
                MoreExecutors.directExecutor());
    }

    private OmemoVerifiedPayload<IceUdpTransportInfo> decrypt(
            final OmemoVerifiedIceUdpTransportInfo verifiedIceUdpTransportInfo,
            final Jid from,
            ImmutableList.Builder<ListenableFuture<XmppAxolotlSession>> pepVerificationFutures)
            throws CryptoFailedException {
        final IceUdpTransportInfo transportInfo = new IceUdpTransportInfo();
        transportInfo.setAttributes(verifiedIceUdpTransportInfo.getAttributes());
        final OmemoVerification omemoVerification = new OmemoVerification();
        for (final Element child : verifiedIceUdpTransportInfo.getChildren()) {
            if ("fingerprint".equals(child.getName())
                    && Namespace.OMEMO_DTLS_SRTP_VERIFICATION.equals(child.getNamespace())) {
                final Element fingerprint = new Element("fingerprint", Namespace.JINGLE_APPS_DTLS);
                fingerprint.setAttribute("setup", child.getAttribute("setup"));
                fingerprint.setAttribute("hash", child.getAttribute("hash"));
                final Element encrypted =
                        child.findChildEnsureSingle(
                                XmppAxolotlMessage.CONTAINERTAG, AxolotlService.PEP_PREFIX);
                final XmppAxolotlMessage xmppAxolotlMessage;
                try {
                    xmppAxolotlMessage =
                            XmppAxolotlMessage.fromElement(encrypted, from.asBareJid());
                } catch (final Exception e) {
                    throw new CryptoFailedException(e);
                }
                final XmppAxolotlSession session = getReceivingSession(xmppAxolotlMessage);
                final XmppAxolotlMessage.XmppAxolotlPlaintextMessage plaintext =
                        xmppAxolotlMessage.decrypt(session, getOwnDeviceId());
                final Integer preKeyId = session.getPreKeyIdAndReset();
                if (preKeyId != null) {
                    postponedSessions.add(session);
                }
                if (session.isFresh()) {
                    pepVerificationFutures.add(putFreshSession(session));
                } else if (Config.REQUIRE_RTP_VERIFICATION) {
                    pepVerificationFutures.add(Futures.immediateFuture(session));
                }
                fingerprint.setContent(plaintext.getPlaintext());
                omemoVerification.setDeviceId(session.getRemoteAddress().getDeviceId());
                omemoVerification.setSessionFingerprint(plaintext.getFingerprint());
                transportInfo.addChild(fingerprint);
            } else {
                transportInfo.addChild(child);
            }
        }
        return new OmemoVerifiedPayload<>(omemoVerification, transportInfo);
    }

    private static void requireVerification(final XmppAxolotlSession session) {
        if (session.getTrust().isVerified()) {
            return;
        }
        throw new NotVerifiedException(
                String.format("session with %s was not verified", session.getFingerprint()));
    }

    public ListenableFuture<XmppAxolotlMessage> prepareKeyTransportMessage(
            final Conversation conversation) {
        return Futures.submit(
                () -> {
                    final XmppAxolotlMessage axolotlMessage =
                            new XmppAxolotlMessage(account.getJid().asBareJid(), getOwnDeviceId());
                    if (buildHeader(axolotlMessage, conversation)) {
                        return axolotlMessage;
                    } else {
                        throw new IllegalStateException("No session to decrypt to");
                    }
                },
                executor);
    }

    public XmppAxolotlMessage fetchAxolotlMessageFromCache(Message message) {
        XmppAxolotlMessage axolotlMessage = messageCache.get(message.getUuid());
        if (axolotlMessage != null) {
            Log.d(
                    Config.LOGTAG,
                    AxolotlService.getLogprefix(account) + "Cache hit: " + message.getUuid());
            messageCache.remove(message.getUuid());
        } else {
            Log.d(
                    Config.LOGTAG,
                    AxolotlService.getLogprefix(account) + "Cache miss: " + message.getUuid());
        }
        return axolotlMessage;
    }

    private XmppAxolotlSession recreateUncachedSession(SignalProtocolAddress address) {
        IdentityKey identityKey =
                axolotlStore.loadSession(address).getSessionState().getRemoteIdentityKey();
        return (identityKey != null)
                ? new XmppAxolotlSession(account, axolotlStore, address, identityKey)
                : null;
    }

    private XmppAxolotlSession getReceivingSession(XmppAxolotlMessage message) {
        SignalProtocolAddress senderAddress =
                new SignalProtocolAddress(
                        message.getFrom().toString(), message.getSenderDeviceId());
        return getReceivingSession(senderAddress);
    }

    private XmppAxolotlSession getReceivingSession(SignalProtocolAddress senderAddress) {
        XmppAxolotlSession session = sessions.get(senderAddress);
        if (session == null) {
            session = recreateUncachedSession(senderAddress);
            if (session == null) {
                session = new XmppAxolotlSession(account, axolotlStore, senderAddress);
            }
        }
        return session;
    }

    public XmppAxolotlMessage.XmppAxolotlPlaintextMessage processReceivingPayloadMessage(
            XmppAxolotlMessage message, boolean postponePreKeyMessageHandling)
            throws NotEncryptedForThisDeviceException,
                    BrokenSessionException,
                    OutdatedSenderException {
        XmppAxolotlMessage.XmppAxolotlPlaintextMessage plaintextMessage = null;

        XmppAxolotlSession session = getReceivingSession(message);
        int ownDeviceId = getOwnDeviceId();
        try {
            plaintextMessage = message.decrypt(session, ownDeviceId);
            Integer preKeyId = session.getPreKeyIdAndReset();
            if (preKeyId != null) {
                postPreKeyMessageHandling(session, postponePreKeyMessageHandling);
            }
        } catch (NotEncryptedForThisDeviceException e) {
            if (account.getJid().asBareJid().equals(message.getFrom().asBareJid())
                    && message.getSenderDeviceId() == ownDeviceId) {
                Log.w(Config.LOGTAG, getLogprefix(account) + "Reflected omemo message received");
            } else {
                throw e;
            }
        } catch (final BrokenSessionException e) {
            throw e;
        } catch (final OutdatedSenderException e) {
            Log.e(Config.LOGTAG, account.getJid().asBareJid() + ": " + e.getMessage());
            throw e;
        } catch (CryptoFailedException e) {
            Log.w(
                    Config.LOGTAG,
                    getLogprefix(account) + "Failed to decrypt message from " + message.getFrom(),
                    e);
        }

        if (session.isFresh() && plaintextMessage != null) {
            putFreshSession(session);
        }

        return plaintextMessage;
    }

    public void reportBrokenSessionException(BrokenSessionException e, boolean postpone) {
        Log.e(
                Config.LOGTAG,
                account.getJid().asBareJid()
                        + ": broken session with "
                        + e.getSignalProtocolAddress().toString()
                        + " detected",
                e);
        if (postpone) {
            postponedHealing.add(e.getSignalProtocolAddress());
        } else {
            notifyRequiresHealing(e.getSignalProtocolAddress());
        }
    }

    private void notifyRequiresHealing(final SignalProtocolAddress signalProtocolAddress) {
        if (healingAttempts.add(signalProtocolAddress)) {
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid() + ": attempt to heal " + signalProtocolAddress);
            buildSessionFromPEP(
                    signalProtocolAddress,
                    new OnSessionBuildFromPep() {
                        @Override
                        public void onSessionBuildSuccessful() {
                            Log.d(
                                    Config.LOGTAG,
                                    "successfully build new session from pep after detecting broken"
                                            + " session");
                            completeSession(getReceivingSession(signalProtocolAddress));
                        }

                        @Override
                        public void onSessionBuildFailed() {
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid()
                                            + ": unable to build new session from pep after"
                                            + " detecting broken session");
                        }
                    });
        } else {
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": do not attempt to heal "
                            + signalProtocolAddress
                            + " again");
        }
    }

    private void postPreKeyMessageHandling(
            final XmppAxolotlSession session, final boolean postpone) {
        if (postpone) {
            postponedSessions.add(session);
        } else {
            if (axolotlStore.flushPreKeys()) {
                publishBundlesIfNeeded(false, false);
            } else {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid() + ": nothing to flush. Not republishing key");
            }
            if (trustedOrPreviouslyResponded(session) && Config.AUTOMATICALLY_COMPLETE_SESSIONS) {
                completeSession(session);
            }
        }
    }

    public void processPostponed() {
        if (postponedSessions.size() > 0) {
            if (axolotlStore.flushPreKeys()) {
                publishBundlesIfNeeded(false, false);
            }
        }
        final Iterator<XmppAxolotlSession> iterator = postponedSessions.iterator();
        while (iterator.hasNext()) {
            final XmppAxolotlSession session = iterator.next();
            if (trustedOrPreviouslyResponded(session) && Config.AUTOMATICALLY_COMPLETE_SESSIONS) {
                completeSession(session);
            }
            iterator.remove();
        }
        final Iterator<SignalProtocolAddress> postponedHealingAttemptsIterator =
                postponedHealing.iterator();
        while (postponedHealingAttemptsIterator.hasNext()) {
            notifyRequiresHealing(postponedHealingAttemptsIterator.next());
            postponedHealingAttemptsIterator.remove();
        }
    }

    private boolean trustedOrPreviouslyResponded(XmppAxolotlSession session) {
        try {
            return trustedOrPreviouslyResponded(Jid.of(session.getRemoteAddress().getName()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public boolean trustedOrPreviouslyResponded(Jid jid) {
        final Contact contact = account.getRoster().getContact(jid);
        if (contact.showInRoster() || contact.isSelf()) {
            return true;
        }
        final Conversation conversation = mXmppConnectionService.find(account, jid);
        return conversation != null && conversation.sentMessagesCount() > 0;
    }

    private void completeSession(XmppAxolotlSession session) {
        final XmppAxolotlMessage axolotlMessage =
                new XmppAxolotlMessage(account.getJid().asBareJid(), getOwnDeviceId());
        axolotlMessage.addDevice(session, true);
        try {
            final Jid jid = Jid.of(session.getRemoteAddress().getName());
            final var packet =
                    mXmppConnectionService
                            .getMessageGenerator()
                            .generateKeyTransportMessage(jid, axolotlMessage);
            mXmppConnectionService.sendMessagePacket(account, packet);
        } catch (IllegalArgumentException e) {
            throw new Error(
                    "Remote addresses are created from jid and should convert back to jid", e);
        }
    }

    public XmppAxolotlMessage.XmppAxolotlKeyTransportMessage processReceivingKeyTransportMessage(
            XmppAxolotlMessage message, final boolean postponePreKeyMessageHandling) {
        final XmppAxolotlMessage.XmppAxolotlKeyTransportMessage keyTransportMessage;
        final XmppAxolotlSession session = getReceivingSession(message);
        try {
            keyTransportMessage = message.getParameters(session, getOwnDeviceId());
            Integer preKeyId = session.getPreKeyIdAndReset();
            if (preKeyId != null) {
                postPreKeyMessageHandling(session, postponePreKeyMessageHandling);
            }
        } catch (CryptoFailedException e) {
            Log.d(Config.LOGTAG, "could not decrypt keyTransport message " + e.getMessage());
            return null;
        }

        if (session.isFresh() && keyTransportMessage != null) {
            putFreshSession(session);
        }

        return keyTransportMessage;
    }

    private ListenableFuture<XmppAxolotlSession> putFreshSession(XmppAxolotlSession session) {
        sessions.put(session);
        if (Config.X509_VERIFICATION) {
            if (session.getIdentityKey() != null) {
                return verifySessionWithPEP(session);
            } else {
                Log.e(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": identity key was empty after reloading for x509 verification");
            }
        }
        return Futures.immediateFuture(session);
    }

    public enum FetchStatus {
        PENDING,
        SUCCESS,
        SUCCESS_VERIFIED,
        TIMEOUT,
        SUCCESS_TRUSTED,
        ERROR
    }

    public interface OnDeviceIdsFetched {
        void fetched(Jid jid, Set<Integer> deviceIds);
    }

    public interface OnMultipleDeviceIdFetched {
        void fetched();
    }

    interface OnSessionBuildFromPep {
        void onSessionBuildSuccessful();

        void onSessionBuildFailed();
    }

    private static class AxolotlAddressMap<T> {
        protected final Object MAP_LOCK = new Object();
        protected Map<String, Map<Integer, T>> map;

        public AxolotlAddressMap() {
            this.map = new HashMap<>();
        }

        public void put(SignalProtocolAddress address, T value) {
            synchronized (MAP_LOCK) {
                Map<Integer, T> devices = map.get(address.getName());
                if (devices == null) {
                    devices = new HashMap<>();
                    map.put(address.getName(), devices);
                }
                devices.put(address.getDeviceId(), value);
            }
        }

        public T get(SignalProtocolAddress address) {
            synchronized (MAP_LOCK) {
                Map<Integer, T> devices = map.get(address.getName());
                if (devices == null) {
                    return null;
                }
                return devices.get(address.getDeviceId());
            }
        }

        public Map<Integer, T> getAll(String name) {
            synchronized (MAP_LOCK) {
                Map<Integer, T> devices = map.get(name);
                if (devices == null) {
                    return new HashMap<>();
                }
                // A copy, since it is gone through while other threads add devices.
                return new HashMap<>(devices);
            }
        }

        public boolean hasAny(SignalProtocolAddress address) {
            synchronized (MAP_LOCK) {
                Map<Integer, T> devices = map.get(address.getName());
                return devices != null && !devices.isEmpty();
            }
        }

        public void clear() {
            synchronized (MAP_LOCK) {
                map.clear();
            }
        }
    }

    private static class SessionMap extends AxolotlAddressMap<XmppAxolotlSession> {
        private final XmppConnectionService xmppConnectionService;
        private final Account account;

        public SessionMap(
                XmppConnectionService service, SQLiteAxolotlStore store, Account account) {
            super();
            this.xmppConnectionService = service;
            this.account = account;
            this.fillMap(store);
        }

        private void putDevicesForJid(
                String bareJid, List<Integer> deviceIds, SQLiteAxolotlStore store) {
            for (Integer deviceId : deviceIds) {
                SignalProtocolAddress axolotlAddress = new SignalProtocolAddress(bareJid, deviceId);
                IdentityKey identityKey =
                        store.loadSession(axolotlAddress).getSessionState().getRemoteIdentityKey();
                if (Config.X509_VERIFICATION) {
                    X509Certificate certificate =
                            store.getFingerprintCertificate(
                                    CryptoHelper.bytesToHex(
                                            identityKey.getPublicKey().serialize()));
                    if (certificate != null) {
                        Bundle information =
                                CryptoHelper.extractCertificateInformation(certificate);
                        try {
                            final String cn = information.getString("subject_cn");
                            final Jid jid = Jid.of(bareJid);
                            Log.d(Config.LOGTAG, "setting common name for " + jid + " to " + cn);
                            account.getRoster().getContact(jid).setCommonName(cn);
                        } catch (final IllegalArgumentException ignored) {
                            // ignored
                        }
                    }
                }
                this.put(
                        axolotlAddress,
                        new XmppAxolotlSession(account, store, axolotlAddress, identityKey));
            }
        }

        private void fillMap(SQLiteAxolotlStore store) {
            List<Integer> deviceIds =
                    store.getSubDeviceSessions(account.getJid().asBareJid().toString());
            putDevicesForJid(account.getJid().asBareJid().toString(), deviceIds, store);
            for (String address : store.getKnownAddresses()) {
                deviceIds = store.getSubDeviceSessions(address);
                putDevicesForJid(address, deviceIds, store);
            }
        }

        @Override
        public void put(SignalProtocolAddress address, XmppAxolotlSession value) {
            super.put(address, value);
            value.setNotFresh();
        }

        public void put(XmppAxolotlSession session) {
            this.put(session.getRemoteAddress(), session);
        }
    }

    private static class FetchStatusMap extends AxolotlAddressMap<FetchStatus> {

        public void clearErrorFor(Jid jid) {
            synchronized (MAP_LOCK) {
                Map<Integer, FetchStatus> devices = this.map.get(jid.asBareJid().toString());
                if (devices == null) {
                    return;
                }
                for (Map.Entry<Integer, FetchStatus> entry : devices.entrySet()) {
                    if (entry.getValue() == FetchStatus.ERROR) {
                        Log.d(
                                Config.LOGTAG,
                                "resetting error for "
                                        + jid.asBareJid()
                                        + "("
                                        + entry.getKey()
                                        + ")");
                        entry.setValue(FetchStatus.TIMEOUT);
                    }
                }
            }
        }
    }

    public static class OmemoVerifiedPayload<T> {
        private final int deviceId;
        private final String fingerprint;
        private final T payload;

        private OmemoVerifiedPayload(OmemoVerification omemoVerification, T payload) {
            this.deviceId = omemoVerification.getDeviceId();
            this.fingerprint = omemoVerification.getFingerprint();
            this.payload = payload;
        }

        public int getDeviceId() {
            return deviceId;
        }

        public String getFingerprint() {
            return fingerprint;
        }

        public T getPayload() {
            return payload;
        }
    }

    public static class NotVerifiedException extends SecurityException {

        public NotVerifiedException(String message) {
            super(message);
        }
    }
}
