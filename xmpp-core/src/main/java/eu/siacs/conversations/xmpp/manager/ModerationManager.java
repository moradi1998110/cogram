package eu.siacs.conversations.xmpp.manager;

import android.util.Log;
import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import eu.siacs.conversations.Config;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.XmppConnection;
import eu.siacs.conversations.xml.Namespace;
import im.conversations.android.xmpp.model.fallback.Fallback;
import im.conversations.android.xmpp.model.hints.Store;
import im.conversations.android.xmpp.model.moderation.Moderate;
import im.conversations.android.xmpp.model.retraction.Retract;
import im.conversations.android.xmpp.model.stanza.Iq;
import im.conversations.android.xmpp.model.stanza.Message;
import java.util.Collection;
import java.util.List;

public class ModerationManager extends AbstractManager {

    private final XmppConnectionService service;

    public ModerationManager(final XmppConnectionService service, final XmppConnection connection) {
        super(service.getApplicationContext(), connection);
        this.service = service;
    }

    public ListenableFuture<Void> moderate(final eu.siacs.conversations.entities.Message message) {
        final var serverMsgId = message.getServerMsgId();
        final var previous = message.getEditedServerMessageIds();
        if (!previous.isEmpty()) {
            Log.d(
                    Config.LOGTAG,
                    getAccount().getJid()
                            + ": requesting deletion of previous stanza-ids: "
                            + previous);
        }
        final var serverMsgIds =
                new ImmutableSet.Builder<String>().add(serverMsgId).addAll(previous).build();
        final var conversation = message.getConversation();
        final var address = conversation.getAddress().asBareJid();
        final var future = moderate(address, serverMsgIds);
        return Futures.transform(
                future,
                result -> {
                    if (message.getConversation() instanceof Conversation c) {
                        c.remove(message);
                        if (getDatabase().deleteMessage(message.getUuid())) {
                            Log.d(Config.LOGTAG, "deleted local copy of moderated message");
                            deleteAssociatedFile(message);
                        }
                        this.service.updateConversationUi();
                        return null;
                    } else {
                        throw new IllegalStateException("Message was not part of conversation");
                    }
                },
                MoreExecutors.directExecutor());
    }

    private ListenableFuture<List<Iq>> moderate(final Jid address, final Collection<String> ids) {
        final var futures =
                Collections2.transform(
                        ids,
                        id -> {
                            final var iq = new Iq(Iq.Type.SET);
                            iq.setTo(address);
                            final var moderate = iq.addExtension(new Moderate(id));
                            moderate.addExtension(new Retract());
                            return this.connection.sendIqPacket(iq);
                        });
        return Futures.allAsList(futures);
    }

    public void handleRetraction(final Message message) {
        final var account = getAccount();
        final var from = Jid.Invalid.getNullForInvalid(message.getFrom());
        if (from == null || from.isFullJid() || message.getType() != Message.Type.GROUPCHAT) {
            Log.d(
                    Config.LOGTAG,
                    "received retraction from "
                            + from
                            + " but retractions are only supported in MUC");
            return;
        }
        final var mucOptions = getManager(MultiUserChatManager.class).getState(from.asBareJid());
        if (mucOptions == null) {
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid() + ": received retraction in MUC w/o state");
            return;
        }
        if (mucOptions.isPrivateAndNonAnonymous()) {
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": retractions are only supported in public channels");
            return;
        }
        final var retraction = message.getExtension(Retract.class);
        final var stanzaId = retraction == null ? null : retraction.getId();
        if (stanzaId == null) {
            Log.d(Config.LOGTAG, "retraction was missing stanza-id");
            return;
        }
        final var conversation = mucOptions.getConversation();
        final eu.siacs.conversations.entities.Message retractedMessage;
        final var inMemoryMessage = conversation.findMessageWithServerMsgId(stanzaId);
        if (inMemoryMessage != null) {
            retractedMessage = inMemoryMessage;
        } else {
            retractedMessage = getDatabase().getMessageWithServerMsgId(conversation, stanzaId);
        }
        if (retractedMessage == null) {
            Log.d(Config.LOGTAG, "received retraction for " + stanzaId + ". Message not found.");
            return;
        }
        final var moderated = retraction.getModerated();
        final var by = moderated == null ? null : moderated.getBy();
        conversation.remove(retractedMessage);
        this.service.getNotificationService().clear(retractedMessage);
        if (getDatabase().deleteMessage(retractedMessage.getUuid())) {
            Log.d(
                    Config.LOGTAG,
                    "received retraction for " + stanzaId + " in " + from + " by " + by);
            deleteAssociatedFile(retractedMessage);
        }
        this.service.updateConversationUi();
    }

    /** Deletes one of our messages in a one-to-one chat on both sides (XEP-0424). */
    public void retractOwn(final eu.siacs.conversations.entities.Message message) {
        if (!(message.getConversation() instanceof Conversation conversation)) {
            return;
        }
        final boolean room = conversation.getMode() == Conversation.MODE_MULTI;
        // A room knows a message by the id it gave it, and one it never confirmed can't be retracted.
        final var id = room ? message.getServerMsgId() : message.getMessageId();
        if (id == null) {
            deleteLocally(message);
            return;
        }
        final var packet = new Message(room ? Message.Type.GROUPCHAT : Message.Type.CHAT);
        packet.setTo(conversation.getAddress().asBareJid());
        final var retract = packet.addExtension(new Retract());
        retract.setId(id);
        final var fallback = packet.addExtension(new Fallback());
        fallback.setAttribute("for", Namespace.RETRACTION);
        packet.setBody(RETRACTION_FALLBACK);
        if (message.getEncryption() == eu.siacs.conversations.entities.Message.ENCRYPTION_AXOLOTL) {
            // The same request, encrypted, so that receivers can come to tell ours from one the server made up. In an
            // element of its own, which apps that don't know it pass over.
            final var proof =
                    getAccount()
                            .getAxolotlService()
                            .encrypt(
                                    new eu.siacs.conversations.entities.Message(
                                            conversation,
                                            RETRACTION_PROOF + id,
                                            eu.siacs.conversations.entities.Message.ENCRYPTION_AXOLOTL));
            if (proof != null) {
                packet.addChild("proof", NAMESPACE_RETRACTION_PROOF).addChild(proof.toElement());
            }
        }
        packet.addExtension(new Store());
        this.connection.sendMessagePacket(packet);
        deleteLocally(message);
    }

    /** Deletes a message on this device only. */
    public void deleteLocally(final eu.siacs.conversations.entities.Message message) {
        if (message.getConversation() instanceof Conversation conversation) {
            conversation.remove(message);
        }
        this.service.getNotificationService().clear(message);
        if (getDatabase().deleteMessage(message.getUuid())) {
            deleteAssociatedFile(message);
        }
        this.service.notifyMessageDeleted(message.getUuid());
        this.service.updateConversationUi();
    }

    /** A member deleting their own message in a room. Nobody else's can be retracted this way. */
    public void handleRoomRetraction(
            final Message packet,
            final MultiUserChatManager rooms,
            final Jid room,
            final MessageArchiveManager.Query query) {
        final var retraction = packet.getExtension(Retract.class);
        final var id = retraction == null ? null : retraction.getId();
        final var conversation = this.service.find(getAccount(), room.asBareJid());
        if (id == null || conversation == null || conversation.getMode() != Conversation.MODE_MULTI) {
            return;
        }
        final var sender = rooms.getMucUser(packet, query);
        var message = conversation.findMessageWithServerMsgId(id);
        if (message == null) {
            message = getDatabase().getMessageWithServerMsgId(conversation, id);
        }
        if (sender == null || sender.getRealJid() == null || message == null) {
            return;
        }
        final var author = message.getTrueCounterpart();
        if (author == null || !author.asBareJid().equals(sender.getRealJid())) {
            Log.d(Config.LOGTAG, "ignored retraction of a message by someone else");
            return;
        }
        deleteLocally(message);
    }

    /** A contact, or another device of ours, deleting a message in a one-to-one chat. */
    public void handlePrivateRetraction(final Message packet, final Jid counterpart) {
        final var retraction = packet.getExtension(Retract.class);
        final var id = retraction == null ? null : retraction.getId();
        final var conversation = this.service.find(getAccount(), counterpart.asBareJid());
        if (id == null || conversation == null || conversation.getMode() != Conversation.MODE_SINGLE) {
            return;
        }
        // Only the sender may retract, so a contact's retraction only finds messages they sent.
        final boolean received = !packet.fromAccount(getAccount());
        eu.siacs.conversations.entities.Message message =
                conversation.findMessageWithUuidOrRemoteId(id, null, received);
        if (message == null) {
            message = getDatabase().getMessageWithUuidOrRemoteId(conversation, id);
            if (message != null
                    && (message.getStatus() == eu.siacs.conversations.entities.Message.STATUS_RECEIVED) != received) {
                message = null;
            }
        }
        if (message == null) {
            Log.d(Config.LOGTAG, "received retraction for unknown message " + id);
            return;
        }
        deleteLocally(message);
    }

    private static final String NAMESPACE_RETRACTION_PROOF = "urn:phogram:retract:0";
    private static final String RETRACTION_PROOF = "retract:";

    private static final String RETRACTION_FALLBACK =
            "This person attempted to retract a previous message, but it's unsupported by your client.";

    private void deleteAssociatedFile(final eu.siacs.conversations.entities.Message message) {
        if (message.isFileOrImage()) {
            final var storageLocation = message.getRelativeFilePath();
            if (storageLocation == null) {
                return;
            }
            final var file = storageLocation.file();
            // since the retracted message has already been deleted this should come up
            // empty for files that are not used elsewhere
            final var messagesWithFile = getDatabase().getMessagesWithFile(file);
            if (messagesWithFile.isEmpty() && file.exists()) {
                synchronized (service.FILENAMES_TO_IGNORE_DELETION) {
                    service.FILENAMES_TO_IGNORE_DELETION.add(file.getAbsolutePath());
                }
                if (file.delete()) {
                    Log.d(Config.LOGTAG, "deleted associated file");
                }
            }
        }
    }
}
