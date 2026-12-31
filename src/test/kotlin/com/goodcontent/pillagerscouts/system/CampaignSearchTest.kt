package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagercampaigns.core.VirtualReachability.Bounds
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Cell
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Point
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Result
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CampaignSearchTest {
    @Test fun `four concurrent searches use server snapshots and find long detours beyond the old corridor`() {
        runBatch(4, 4)
    }

    @Test fun `one two four and eight workers complete the same eight independent terrain proofs`() {
        for (workers in listOf(1, 2, 4, 8)) runBatch(workers, 8)
    }

    private fun runBatch(workers: Int, count: Int) {
        val pool = Executors.newFixedThreadPool(workers)
        val owner = Thread.currentThread()
        val start = System.nanoTime()
        val from = Point(0, 1, 0)
        val to = Point(600, 1, 0)
        val bounds = Bounds(-100..700, -2..4, -600..600)
        val running = MutableList(count) { CampaignSearch(from, to, bounds, start) }
        var pending = true
        try {
            while (running.isNotEmpty()) {
                assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(20))
                running.removeAll { search ->
                    val result = search.advance(pool, System.nanoTime() + 1_000_000L) { p ->
                        assertSame(owner, Thread.currentThread())
                        when {
                            pending -> { pending = false; Cell.PENDING }
                            p.y == 0 && (p.x == 0 || p.x == 600 || p.z == 500) -> Cell.SUPPORT
                            else -> Cell.CLEAR
                        }
                    }
                    if (result == Result.Running) false else {
                        assertTrue(result is Result.Reachable)
                        assertTrue(search.witness.size > 1536)
                        assertTrue(search.witness.any { it.z == 500 })
                        true
                    }
                }
                LockSupport.parkNanos(100_000L)
            }
            println("SYNTHETIC_BATCH workers=$workers searches=$count millis=${(System.nanoTime() - start) / 1_000_000}")
        } finally {
            running.forEach(CampaignSearch::cancel)
            pool.shutdownNow()
        }
    }
}
