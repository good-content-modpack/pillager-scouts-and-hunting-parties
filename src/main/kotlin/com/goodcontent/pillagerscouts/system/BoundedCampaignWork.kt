package com.goodcontent.pillagerscouts.system

/** Per-query admission accounting independent of cache residency. */
internal class SavedReadCache<V : Any>(private val limit: Int) {
    init { require(limit >= 0) }
    private val entries = mutableMapOf<Long, V>()
    var submitted = 0
        private set

    fun getOrRead(key: Long, read: () -> V): V? {
        entries[key]?.let { return it }
        if (submitted >= limit) return null
        submitted++
        return read().also { entries[key] = it }
    }

    fun invalidate(key: Long) { entries.remove(key) }
}

/** Check capacity without charging; only a native path query consumes a slot. */
internal class CampaignBatchPopulation(private val scan: () -> Int) {
    private var cached: Int? = null
    fun current(): Int = cached ?: scan().also { cached = it }
    fun invalidate() { cached = null }
}

internal class HuntQueryBudget(private val limit: Int) {
    private var tick = Long.MIN_VALUE
    private var used = 0

    fun hasRoom(now: Long): Boolean {
        if (tick != now) { tick = now; used = 0 }
        return used < limit
    }

    fun consume(now: Long): Boolean {
        if (!hasRoom(now)) return false
        used++
        return true
    }
}
