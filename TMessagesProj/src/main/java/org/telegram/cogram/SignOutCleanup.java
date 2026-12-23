package org.telegram.cogram;

import android.content.Context;
import android.webkit.CookieManager;
import android.webkit.WebStorage;
import android.webkit.WebViewDatabase;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.HashtagSearchController;
import org.telegram.ui.web.BrowserHistory;
import org.telegram.ui.web.WebMetadataCache;

/**
 * Deletes what signing out would otherwise leave on the phone about the person: places looked for on the map, the
 * assistant's conversations, searches, and the in-app browser's history, cookies and site data. Downloaded maps stay:
 * they hold nothing about anyone, and are large to fetch again.
 */
final class SignOutCleanup {

    private SignOutCleanup() {
    }

    static void run(Context context, int account) {
        for (String name : new String[]{MapsActivity.RECENT_PREFERENCES, "webhistory", "web_recent_search",
                CogramGateway.chatListName(account)}) {
            EncryptedPreferences.of(context, name).edit().clear().apply();
        }
        AssistantBot.forget(account);
        // What the screens hold in memory too is changed where the screens change it.
        AndroidUtilities.runOnUIThread(() -> {
            HashtagSearchController.getInstance(account).clearHistory();
            if (BrowserHistory.historyLoaded) {
                BrowserHistory.clearHistory();
            } else if (BrowserHistory.getHistoryFile().exists() && !BrowserHistory.getHistoryFile().delete()) {
                FileLog.e("the browser's history was not deleted");
            }
            WebMetadataCache.getInstance().clear();
            clearWebView(context);
        });
    }

    private static void clearWebView(Context context) {
        try {
            CookieManager cookies = CookieManager.getInstance();
            cookies.removeAllCookies(null);
            cookies.flush();
            WebStorage.getInstance().deleteAllData();
            WebViewDatabase.getInstance(context).clearHttpAuthUsernamePassword();
        } catch (RuntimeException e) {
            // A phone without a working WebView has nothing of it to clear.
            FileLog.e(e);
        }
    }
}
