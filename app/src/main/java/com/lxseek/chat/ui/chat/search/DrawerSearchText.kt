package com.lxseek.chat.ui.chat.search

internal fun drawerSnippetAroundMatch(text: String, query: String, radius: Int = 20): String {
    if (query.isBlank()) return text
    val match = text.indexOf(query, ignoreCase = true)
    if (match < 0 || text.length <= radius * 2 + query.length) return text
    var start = (match - radius).coerceAtLeast(0)
    var end = (match + query.length + radius).coerceAtMost(text.length)
    if (start > 0 && text[start].isLowSurrogate() && text[start - 1].isHighSurrogate()) start--
    if (end < text.length && text[end].isLowSurrogate() && text[end - 1].isHighSurrogate()) end++
    val prefix = if (start > 0) "…" else ""
    val suffix = if (end < text.length) "…" else ""
    return prefix + text.substring(start, end) + suffix
}
