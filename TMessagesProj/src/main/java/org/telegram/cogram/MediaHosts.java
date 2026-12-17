package org.telegram.cogram;

import android.content.SharedPreferences;

import eu.siacs.conversations.http.AesGcmURL;
import okhttp3.HttpUrl;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * The servers files may be fetched from. Fetching a file tells the server it is on our IP address, and
 * Telegram fetches what is on screen without being asked, so a link to someone's own server would tell them
 * where we are and when we read. Only our organisation's servers are asked: the account's domain with its
 * neighbours, and the address the server itself gives for uploads, which may be on another domain.
 */
final class MediaHosts {

    private static final String PREFERENCE = "media_hosts";

    private static volatile SharedPreferences preferences;
    private static volatile String domain = "";
    /** The part of the domain its owner registered, such as example.com of xmpp.example.com. */
    private static volatile String site = "";
    private static volatile Set<String> learned = Collections.emptySet();

    private MediaHosts() {
    }

    static void start(SharedPreferences stored, String accountDomain) {
        preferences = stored;
        domain = accountDomain.toLowerCase(Locale.ROOT);
        HttpUrl url = HttpUrl.parse("https://" + domain);
        String registered = url == null ? null : url.topPrivateDomain();
        site = registered == null ? domain : registered;
        learned = new HashSet<>(stored.getStringSet(PREFERENCE, Collections.emptySet()));
    }

    /** Remembers where our server keeps uploads, as it told us itself. True when that was not known. */
    static synchronized boolean learn(HttpUrl upload) {
        if (learned.contains(origin(upload))) {
            return false;
        }
        Set<String> all = new HashSet<>(learned);
        all.add(origin(upload));
        learned = all;
        preferences.edit().putStringSet(PREFERENCE, all).apply();
        return true;
    }

    static boolean allows(String link) {
        if (link == null) {
            return false;
        }
        HttpUrl url;
        try {
            url = AesGcmURL.of(link.trim());
        } catch (IllegalArgumentException e) {
            return false;
        }
        String host = url.host();
        return learned.contains(origin(url))
                || url.isHttps() && !site.isEmpty() && (host.equals(site) || host.endsWith("." + site));
    }

    private static String origin(HttpUrl url) {
        return url.scheme() + "://" + url.host();
    }
}
