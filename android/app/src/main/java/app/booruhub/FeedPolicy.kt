package app.booruhub

internal fun toggleSource(current: List<String>, code: String, enabled: Boolean): List<String> {
    if (enabled == (code in current)) return current
    if (!enabled) return (current - code).ifEmpty { current }
    return (current + code).sortedBy { Site.of(it).ordinal }
}

/** A refresh may supersede another load. A scroll event never may. */
internal fun canLoadPage(reset: Boolean, loading: Boolean, end: Boolean, stale: Boolean): Boolean =
    reset || (!loading && (!end || stale))

/** Copy at most one page, even for a long comic or a large local collection. */
internal fun <T> List<T>.pageFrom(start: Int): List<T> {
    if (start !in indices) return emptyList()
    return subList(start, start + minOf(PAGE, size - start)).toList()
}

/** Only the tiles between the previous and the new drag endpoints can change. */
internal fun changedTiles(previous: Int, current: Int): IntRange =
    if (current == previous) IntRange.EMPTY else minOf(previous, current)..maxOf(previous, current)

private val spaces = Regex("\\s+")

internal fun newBlockRules(existing: List<String>, rules: Iterable<String>): List<String> {
    val seen = existing.toHashSet()
    return rules.mapNotNull {
        val rule = it.trim().lowercase().replace(spaces, " ")
        rule.takeIf { it.isNotEmpty() && seen.add(it) }
    }
}
