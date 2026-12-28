// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import io.github.dewitweb.nasbackup.app.R
import java.util.Locale

/** Language of the app's texts. [NL] until the user chooses another one, also on a phone set to another language. */
enum class AppLanguage(val tag: String, val label: Int) {
    NL("nl", R.string.language_nl),
    EN("en", R.string.language_en),
    ;

    val locale: Locale get() = Locale.forLanguageTag(tag)

    /** Overrides only the language; everything else (screen, font size, dark mode) follows the phone. */
    fun configuration(): Configuration = Configuration().apply { setLocales(LocaleList(this@AppLanguage.locale)) }

    companion object {
        fun fromTag(tag: String?): AppLanguage = entries.firstOrNull { it.tag == tag } ?: NL
    }
}

/**
 * Keeps the chosen [AppLanguage] in a small SharedPreferences file of its own, not in the settings DataStore: the
 * language must be known synchronously, before the first screen or notification text is made.
 */
object LanguageStore {
    private const val FILE = "app_language"
    private const val KEY = "language"

    fun load(context: Context): AppLanguage =
        AppLanguage.fromTag(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null))

    /** Kept in memory at once and written to disk in the background (flushed before the app stops). */
    fun save(context: Context, language: AppLanguage) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, language.tag).apply()
    }

    /** Writes to disk before it returns (blocking); false when that failed. For restored settings, see [SettingsRepository.replayPendingLanguage]. */
    fun commit(context: Context, language: AppLanguage): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, language.tag).commit()
}
