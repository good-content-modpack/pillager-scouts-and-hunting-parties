package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagerscouts.core.InvasionRules
import com.goodcontent.pillagerscouts.core.RecruitRole
import com.goodcontent.pillagerscouts.core.RecruitSpec
import kotlin.test.*

class BoundedCampaignWorkTest {
    @Test fun `invalidating a saved read cannot restore the submission allowance`() {
        val cache = SavedReadCache<String>(1)
        assertEquals("read", cache.getOrRead(1) { "read" })
        assertEquals("read", cache.getOrRead(1) { error("Repeated read") })
        cache.invalidate(1)
        assertNull(cache.getOrRead(1) { error("Reload after invalidation exceeded budget") })
        assertEquals(1, cache.submitted)
    }

    @Test fun `preflight does not spend path budget and a new tick restores slots`() {
        val budget = HuntQueryBudget(4)
        repeat(20) { assertTrue(budget.hasRoom(7)) }
        repeat(4) { assertTrue(budget.consume(7)) }
        assertFalse(budget.hasRoom(7))
        assertFalse(budget.consume(7))
        assertTrue(budget.consume(8))
    }

    @Test fun `a later session sees changed population without rescanning quiet sessions`() {
        var live = 91
        var scans = 0
        val population = CampaignBatchPopulation { scans++; live }
        assertEquals(91, population.current())
        assertEquals(91, population.current())
        assertEquals(1, scans)
        live = 96
        population.invalidate()
        assertEquals(96, population.current())
        assertEquals(2, scans)
    }

    @Test fun `roster spec is cached only for matching server and rules and rebuilds after reload`() {
        val one = Any()
        val two = Any()
        val cache = RosterSpecCache<Any>()
        val rules = InvasionRules()
        val recruit = RecruitSpec("minecraft:pillager", 2, 0, RecruitRole.RANGED)
        val initial = cache.get(one, rules) { listOf(recruit) }
        assertSame(initial, cache.get(one, rules) { error("Unnecessary registry scan") })
        assertNotSame(initial, cache.get(two, rules) { listOf(recruit) })
        val next = cache.get(one, rules.copy(maximumIntensity = 6)) { listOf(recruit) }
        assertNotEquals(initial.revision, next.revision)
        cache.invalidate(one)
        assertNotSame(next, cache.get(one, next.rules) { listOf(recruit) })
    }

    @Test fun `optional trace lookup caches linkage and instance method mismatch instead of retrying`() {
        val errors = mutableListOf<Throwable>()
        var lookups = 0
        val missing by lazy { resolveStaticTraceReceiver({ lookups++; throw NoClassDefFoundError("old provider") }, errors::add) }
        assertNull(missing)
        assertNull(missing)
        assertEquals(1, lookups)
        assertNull(resolveStaticTraceReceiver({ String::class.java.getMethod("isEmpty") }, errors::add))
        assertNotNull(resolveStaticTraceReceiver({ Integer::class.java.getMethod("toString", Int::class.javaPrimitiveType) }, errors::add))
        assertEquals(2, errors.size)
    }
}
