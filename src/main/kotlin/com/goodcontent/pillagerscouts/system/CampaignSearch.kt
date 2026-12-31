package com.goodcontent.pillagerscouts.system

import com.goodcontent.pillagercampaigns.core.VirtualReachability
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Bounds
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Cell
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Point
import com.goodcontent.pillagercampaigns.core.VirtualReachability.Result
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** One owner at a time: a worker expands the frontier, the server resolves page misses.
 * No level, block state or world callback is retained by the worker. A Future hands ownership back.
 * The page cache is speculative; only a new authoritative witness check can admit the route. */
internal class CampaignSearch(start: Point, target: Point, bounds: Bounds, private val started: Long) {
    companion object {
        private val cells = Cell.values()
        private val timeout = TimeUnit.MINUTES.toNanos(1)
        private const val PAGE_BYTES = 16 * 16 * 8
        private const val CACHE_BYTES = 8 * 1024 * 1024
        private const val FRONTIER_BYTES = 48 * 1024 * 1024
    }

    private val pages = object : LinkedHashMap<Point, ByteArray>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Point, ByteArray>?) =
            size > CACHE_BYTES / (PAGE_BYTES + 128)
    }
    private var missing: Point? = null
    private var fill = 0
    private var page = ByteArray(PAGE_BYTES)
    private var task: Future<Result>? = null
    private val solver = VirtualReachability(start, bounds, { it == target }, { 2 * it.lowerBoundTo(target) },
        Int.MAX_VALUE, ::sample, retainWitness = true, firstVisitOnly = true)
    val witness get() = solver.witness
    var expanded = 0
        private set

    private fun sample(point: Point): Cell {
        val key = Point(point.x and -16, point.y and -8, point.z and -16)
        val bytes = pages[key] ?: run { missing = key; return Cell.PENDING }
        return cells[bytes[(point.x and 15) + 16 * (point.z and 15) + 256 * (point.y and 7)].toInt()]
    }

    private fun runWorker(): Result {
        while (!Thread.currentThread().isInterrupted && System.nanoTime() - started < timeout) {
            val result = solver.advance(512)
            if (solver.estimatedSearchBytes() >= FRONTIER_BYTES)
                return Result.Unknown(VirtualReachability.UnknownReason.SEARCH_BUDGET)
            if (result != Result.Running || missing != null) return result
        }
        return Result.Running
    }

    fun cancel() { task?.cancel(true) }

    /** Server thread only. Never wait for a worker or for disk; yield the partly captured page. */
    fun advance(executor: ExecutorService, until: Long, terrain: (Point) -> Cell): Result {
        task?.let { future ->
            if (!future.isDone) return Result.Running
            val result = future.get()
            task = null
            expanded = solver.expanded
            if (result != Result.Running) return result
        }
        missing?.let { base ->
            while (fill < page.size) {
                if (fill % 16 == 0 && System.nanoTime() - until >= 0) return Result.Running
                val value = terrain(base.offset(fill and 15, fill shr 8, (fill shr 4) and 15))
                if (value == Cell.PENDING) return Result.Running
                page[fill++] = value.ordinal.toByte()
            }
            pages[base] = page
            missing = null
            page = ByteArray(PAGE_BYTES)
            fill = 0
        }
        task = executor.submit<Result> { runWorker() }
        return Result.Running
    }
}
