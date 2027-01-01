package jp.nuits.echomuse.service

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * Strings for runtime/service code.
 *
 * MainActivity localizes its own base context per account profile, but the
 * runtime keeps the application context, whose locale is the OS locale
 * (en-US on rook). Reading status text through that context therefore
 * produced English "waiting to connect" / "reconnecting" messages even
 * when both profiles were set to Japanese. Resolve every runtime string
 * through a configuration context for the active profile's language.
 */
internal object AppStrings {
    private var cachedLanguage: String? = null
    private var cachedContext: Context? = null

    @Synchronized
    private fun localized(context: Context): Context {
        val language = ProfileLanguage.current(context)
        val cached = cachedContext
        if (cached != null && cachedLanguage == language) return cached
        val locale = if (language == "en") Locale.US else Locale.JAPAN
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        config.setLocales(android.os.LocaleList(locale))
        return context.createConfigurationContext(config).also {
            cachedLanguage = language
            cachedContext = it
        }
    }

    fun get(context: Context?, resId: Int, fallback: String): String =
        context?.let { localized(it).getString(resId) }?.takeIf { it.isNotEmpty() } ?: fallback

    fun format(context: Context?, resId: Int, fallback: String, vararg args: Any): String =
        context?.let { localized(it).getString(resId, *args) }?.takeIf { it.isNotEmpty() }
            ?: String.format(Locale.US, fallback, *args)
}
