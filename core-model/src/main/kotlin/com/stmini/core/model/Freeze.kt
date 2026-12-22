package com.stmini.core.model

import java.util.Collections

internal fun <T> freezeList(items: List<T>): List<T> = Collections.unmodifiableList(items.toList())
internal fun <T> freezeSet(items: Set<T>): Set<T> = Collections.unmodifiableSet(LinkedHashSet(items))
internal fun <K, V> freezeMap(items: Map<K, V>): Map<K, V> = Collections.unmodifiableMap(LinkedHashMap(items))
