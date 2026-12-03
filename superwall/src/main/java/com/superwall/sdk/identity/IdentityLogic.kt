package com.superwall.sdk.identity

//  File.kt
//
//
//  Created by Yusuf Tör on 16/09/2022.
//

import java.util.*

object IdentityLogic {
    enum class IdentityConfigurationAction {
        RESET,
        LOAD_ASSIGNMENTS,
    }

    fun generateAlias(): String = "\$SuperwallAlias:${UUID.randomUUID()}"

    fun generateSeed(): Int = (0 until 100).random()

    fun mergeAttributes(
        newAttributes: Map<String, Any?>,
        oldAttributes: Map<String, Any>,
        appInstalledAtString: String,
    ): MutableMap<String, Any> {
        val mergedAttributes = oldAttributes.toMutableMap()

        for ((key, value) in newAttributes) {
            // Keys beginning with `$` are reserved for Superwall and dropped, as
            // `setUserAttributes` documents and as on iOS. They used to be renamed without the `$`,
            // so a paywall setting `$name` overwrote, or with a null value deleted, `name`.
            if (key.startsWith("\$")) {
                continue
            }
            if (value != null) {
                mergedAttributes[key] = value
            } else {
                mergedAttributes.remove(key)
            }
        }

        // we want camel case
        mergedAttributes["applicationInstalledAt"] = appInstalledAtString

        return mergedAttributes
    }

    /**
     * Logic to figure out whether to get assignments before firing triggers.
     *
     * The logic is:
     * - If is logged in to account that existed PRE static config, get assignments.
     * - If anonymous, is NOT first app open since install, and existed PRE static config, get assignments.
     * - If logged in POST static config, don't get assignments.
     * - If anonymous, is NOT first app open since install, and existed POST static config, don't get assignments.
     * - If anonymous, IS first app open since install, existed PRE static, don't get assignments.
     * - If anonymous, IS first app open since install, existed POST static, don't get assignments.
     */
    fun shouldGetAssignments(
        isLoggedIn: Boolean,
        neverCalledStaticConfig: Boolean,
        isFirstAppOpen: Boolean,
    ): Boolean {
        if (neverCalledStaticConfig) {
            if (isLoggedIn || !isFirstAppOpen) {
                return true
            }
        }

        return false
    }

    /**
     * The characters trimmed from both ends of a user id: the same set as iOS's
     * `CharacterSet.whitespacesAndNewlines` (Unicode `Zs`, `Zl` and `Zp`, U+0009 to U+000D, U+0085
     * and U+200B), so the same id sanitizes to the same `appUserId` on both platforms.
     */
    private val userIdTrimmedCharacters: Set<Char> =
        buildSet {
            ('\u0009'..'\u000D').forEach(::add)
            add('\u0020')
            add('\u0085')
            add('\u00A0')
            add('\u1680')
            ('\u2000'..'\u200B').forEach(::add)
            add('\u2028')
            add('\u2029')
            add('\u202F')
            add('\u205F')
            add('\u3000')
        }

    /**
     * Removes white spaces and new lines from both ends.
     *
     * - Returns: An optional `String` of the trimmed `userId`. This is `null`
     * if the `userId` is empty.
     */
    fun sanitize(userId: String): String? {
        val trimmed = userId.trim { it in userIdTrimmedCharacters }
        return trimmed.ifEmpty { null }
    }
}
