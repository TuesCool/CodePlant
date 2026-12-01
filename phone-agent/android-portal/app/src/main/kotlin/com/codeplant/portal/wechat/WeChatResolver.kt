package com.codeplant.portal.wechat

/**
 * Exact WeChat contact representation.
 * No fuzzy/contains/character-overlap matching is ever allowed.
 */
data class Contact(
    val chatTitle: String,
    val searchKey: String = chatTitle,
    val aliases: List<String> = emptyList(),
    val isGroup: Boolean = false,
)

sealed interface Resolution {
    data class Unique(val contact: Contact) : Resolution
    data class Ambiguous(val options: List<Contact>) : Resolution
    data class Unknown(val literal: Contact) : Resolution
}

/**
 * Deterministic contact resolver & screen-row matcher (C03).
 *
 * Rules:
 * - Contact lookup requires exact match on chatTitle, searchKey, or an explicit alias.
 * - Multiple matching contacts ALWAYS produce [Resolution.Ambiguous] so the user can choose.
 * - Screen title / row matching requires exact equality; ONLY when [Contact.isGroup] is true
 *   may a trailing member-count suffix such as "(12)" or "（12）" be ignored.
 * - [pickRow] returns a row ONLY if there is strictly ONE exact match; 0 or 2+ matches return null.
 */
object WeChatResolver {

    private val groupCountSuffixRegex = Regex("\\s*[（(]\\d+[）)]")

    fun resolve(query: String, book: List<Contact>): Resolution {
        val q = query.trim()
        if (q.isEmpty()) return Resolution.Unknown(Contact(""))
        val hits = book.filter { c ->
            c.chatTitle.trim() == q ||
                c.searchKey.trim() == q ||
                c.aliases.any { it.trim() == q }
        }
        return when (hits.size) {
            0 -> Resolution.Unknown(Contact(chatTitle = q, searchKey = q))
            1 -> Resolution.Unique(hits[0])
            else -> Resolution.Ambiguous(hits)
        }
    }

    /**
     * Exact chat title comparison.
     * Group titles may carry WeChat's trailing member-count suffix like "项目群(12)" or "项目群（12）".
     * Direct contacts ALWAYS require strict equality.
     */
    fun isSameChat(expected: Contact, onScreen: String): Boolean {
        val shown = onScreen.trim()
        val expTitle = expected.chatTitle.trim()
        if (expTitle.isEmpty() || shown.isEmpty()) return false
        if (shown == expTitle) return true
        if (!expected.isGroup || !shown.startsWith(expTitle)) return false
        return shown.removePrefix(expTitle).matches(groupCountSuffixRegex)
    }

    /**
     * Selects a row ONLY when exactly ONE candidate matches [isSameChat].
     * Zero matches or 2+ identical matches return null (fail-closed, never guess).
     */
    fun <T> pickRow(expected: Contact, rows: List<Pair<T, String>>): T? =
        rows.filter { isSameChat(expected, it.second) }.singleOrNull()?.first
}
