package com.superwall.sdk.network.device

import java.util.Locale

/**
 * The locale's identifier in the form iOS's `Locale.identifier` uses and the paywall locales
 * are listed in: `language[-Script][_REGION][_VARIANT]`, such as `en_US`, `zh-Hans_CN` or
 * `sr-Latn_RS`.
 *
 * [Locale.toString] puts the script last (`zh_CN_#Hans`), and some Android versions use the
 * withdrawn codes `iw`, `in` and `ji` for Hebrew, Indonesian and Yiddish. Both would stop the
 * locale matching a paywall's. Extensions such as a numbering system aren't included.
 */
internal fun Locale.identifier(): String {
    // The language tag always uses the current ISO codes (`he`, not `iw`).
    val languageCode =
        toLanguageTag()
            .substringBefore('-')
            .takeIf { it.isNotEmpty() && it != "und" }
            ?: language
    return buildString {
        append(languageCode)
        if (script.isNotEmpty()) append('-').append(script)
        if (country.isNotEmpty()) append('_').append(country)
        if (variant.isNotEmpty()) {
            // Locale.toString keeps an empty region between the language and the variant.
            if (country.isEmpty()) append('_')
            append('_').append(variant)
        }
    }
}
