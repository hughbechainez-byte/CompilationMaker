package com.example.compilationmaker

/** Use only local successful runs from comparable workloads. Keep unmeasured rows last. */
internal fun <T, K : Any> orderSelectorOptions(
    options: List<T>,
    measuredMillis: Map<K, Long>,
    key: (T) -> K
): List<T> {
    if (measuredMillis.isEmpty()) return options.toList()
    return options.map { it to measuredMillis[key(it)]?.takeIf { ms -> ms > 0 } }
        .sortedWith(compareBy<Pair<T, Long?>> { it.second == null }.thenBy { it.second })
        .map { it.first }
}

/** Look up the stored ID/enum ordinal; UI positions are not persistence keys. */
internal fun <T, K : Any> selectorPosition(
    options: List<T>,
    selected: K?,
    fallback: K,
    key: (T) -> K
): Int {
    require(options.isNotEmpty())
    val position = options.indexOfFirst { key(it) == selected }
    return if (position >= 0) position else options.indexOfFirst { key(it) == fallback }.coerceAtLeast(0)
}
