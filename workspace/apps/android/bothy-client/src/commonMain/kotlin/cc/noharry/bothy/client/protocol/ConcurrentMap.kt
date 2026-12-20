@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package cc.noharry.bothy.client.protocol

import kotlin.concurrent.atomics.AtomicReference

/**
 * Lock-free copy-on-write concurrent map built on Kotlin stdlib [AtomicReference]
 * for small registries (in-flight RPC waiters, handlers, pending approval handles) in `commonMain`.
 */
internal class ConcurrentMap<K, V> {
    private val ref = AtomicReference<Map<K, V>>(emptyMap())

    val size: Int get() = ref.load().size

    operator fun get(key: K): V? = ref.load()[key]

    operator fun set(key: K, value: V) {
        while (true) {
            val current = ref.load()
            if (ref.compareAndSet(current, current + (key to value))) return
        }
    }

    fun remove(key: K): V? {
        while (true) {
            val current = ref.load()
            if (key !in current) return null
            if (ref.compareAndSet(current, current - key)) return current[key]
        }
    }

    fun drain(): Map<K, V> = ref.exchange(emptyMap())
}
