package org.telegram.cogram;

import android.content.Context;

import androidx.annotation.StringRes;

import org.telegram.localization.LocalizationUtils;
import org.telegram.utils.localization.Localization;

import java.util.Locale;

/**
 * The app's texts for the screens of the crash report's process. A build keeps them in files of its own rather than in
 * Android's resources, so a view cannot look them up, and LocaleController, which can, starts parts of Telegram.
 */
final class ReportText {

    private final Context context;
    private final Localization texts;

    ReportText(Context context) {
        this.context = context;
        Localization.Builder builder = new Localization.Builder()
                .addResLocalization(context, LocalizationUtils.DEFAULT_LOCALIZATION);
        String translated = LocalizationUtils.getLocalizationAsset(chosenLocale(context));
        if (translated != null) {
            builder.addResLocalization(context, translated);
        }
        texts = builder.build();
    }

    String get(@StringRes int text) {
        return texts.getByResId(context, text);
    }

    /** The language chosen in the app, or else the phone's. */
    private static Locale chosenLocale(Context context) {
        String language = context.getSharedPreferences("mainconfig", Context.MODE_PRIVATE).getString("language", null);
        return language == null ? Locale.getDefault() : Locale.forLanguageTag(language.replace('_', '-'));
    }
}
