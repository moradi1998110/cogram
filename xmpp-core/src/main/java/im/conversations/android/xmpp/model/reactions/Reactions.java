package im.conversations.android.xmpp.model.reactions;

import com.google.common.base.Strings;
import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import eu.siacs.conversations.utils.Emoticons;
import im.conversations.android.annotation.XmlElement;
import im.conversations.android.xmpp.model.Extension;
import java.util.Collection;

@XmlElement
public class Reactions extends Extension {

    // The longest emoji sequences take about 35 chars.
    private static final int MAX_LENGTH = 64;
    private static final int MAX_COUNT = 20;

    public Reactions() {
        super(Reactions.class);
    }

    public Collection<String> getReactions() {
        return ImmutableSet.copyOf(
                Iterables.limit(
                        Collections2.filter(
                                Collections2.transform(
                                        getExtensions(Reaction.class),
                                        reaction ->
                                                reaction != null ? reaction.getContent() : null),
                                r -> {
                                    if (Strings.isNullOrEmpty(r) || r.length() > MAX_LENGTH) {
                                        return false;
                                    }
                                    return Emoticons.isEmoji(r);
                                }),
                        MAX_COUNT));
    }

    public String getId() {
        return Strings.emptyToNull(this.getAttribute("id"));
    }

    public void setId(String id) {
        this.setAttribute("id", id);
    }

    public static Reactions to(final String id) {
        final var reactions = new Reactions();
        reactions.setId(id);
        return reactions;
    }
}
