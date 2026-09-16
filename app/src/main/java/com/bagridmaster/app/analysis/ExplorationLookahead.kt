package com.bagridmaster.app.analysis

import kotlin.math.abs

/** Limits apply to search, not to the separately bounded layout sampler. */
data class ExplorationSearchBudget(
    val timeMs: Long = 150,
    val maxStates: Int = 30_000,
    val maxCachedStates: Int = 8_000,
    val minEffectiveSamples: Double = 8.0,
)

data class ExplorationSearchDiagnostics(
    val requestedExtraSteps: Int,
    val completedTotalDepth: Int,
    val samplingMs: Double = 0.0,
    val searchMs: Double = 0.0,
    val evaluatedStates: Int = 0,
    val peakCachedStates: Int = 0,
    val uniqueLayouts: Int = 0,
    val rootEffectiveSamples: Double = 0.0,
    val sampledModelActionProven: Boolean = false,
    val stopReason: String = "",
    val openingBook: Boolean = false,
) {
    fun summary(): String = "探索搜索：额外前瞻${if (requestedExtraSteps == 0) "无限（预算内）" else requestedExtraSteps.toString()}；" +
        "完成总深度$completedTotalDepth；采样%.1fms 搜索%.1fms；状态$evaluatedStates 缓存$peakCachedStates；".format(samplingMs, searchMs) +
        "布局$uniqueLayouts；$stopReason" + if (sampledModelActionProven) "；采样模型内首选已证明最优（非真实分布保证）" else ""
}

/** Production first-hit Bellman search. All branches share the same weighted posterior.
 * Scores are UNNORMALIZED masses relative to the root, so a miss is conditioned exactly once.
 * A node only expands the miss branch; hit branches terminate. */
internal class ExplorationLookahead(
    samples: List<Pair<Long, Double>>,
    private val candidates: IntArray,
    private val budget: ExplorationSearchBudget,
) {
    data class Result(val scores: DoubleArray, val hitProbabilities: DoubleArray, val diagnostics: ExplorationSearchDiagnostics)
    private data class Stats(val mass: Double, val squareMass: Double, val hits: DoubleArray)
    private data class Bounds(val value: Double, val upper: Double)
    private class Stop(val reason: String) : RuntimeException(null, null, false, false)
    private val candidateMask = candidates.fold(0L) { acc, c -> acc or (1L shl c) }
    private val masks: LongArray
    private val weights: DoubleArray
    private val squares: DoubleArray
    private val statsCache = HashMap<Long, Stats>()
    private val values = HashMap<Long, Bounds>()
    // Include posterior compaction/preparation in the time budget and reported search cost.
    private val start = System.nanoTime()
    private var states = 0
    private var peak = 0

    init {
        val total = samples.sumOf { it.second }
        require(total > 0 && total.isFinite())
        val grouped = linkedMapOf<Long, DoubleArray>()
        samples.forEach { (mask, rawWeight) ->
            require(rawWeight >= 0 && rawWeight.isFinite())
            val w = rawWeight / total
            val entry = grouped.getOrPut(mask and candidateMask) { DoubleArray(2) }
            entry[0] += w
            entry[1] += w * w
        }
        masks = grouped.keys.toLongArray()
        weights = grouped.values.map { it[0] }.toDoubleArray()
        squares = grouped.values.map { it[1] }.toDoubleArray()
    }

    fun solve(extraSteps: Int, greedy: Boolean = false): Result {
        val root = stats(0L, checkLimits = false)
        val hits = DoubleArray(45) { root.hits[it] / root.mass }
        var scores = hits.copyOf()
        var depth = 1
        var proven = candidates.size <= 1 || candidates.any { hits[it] >= 1.0 - EPS }
        var reason = if (greedy) "贪婪" else "达到请求深度"
        val target = if (greedy) 1 else if (extraSteps == 0) candidates.size else minOf(candidates.size, extraSteps + 1)
        if (!greedy && !proven) {
            try {
                for (h in 2..target) {
                    values.clear() // remaining depth is determined by miss-set size within this iteration
                    val next = DoubleArray(45)
                    val upper = DoubleArray(45)
                    for (c in candidates) {
                        checkBudget()
                        val hit = root.hits[c]
                        if (hit <= EPS) continue // zero-information miss cannot improve first-hit reward
                        val child = value(1L shl c, h - 1)
                        next[c] = hit + DISCOUNT * child.value
                        upper[c] = hit + DISCOUNT * child.upper
                    }
                    // Only publish a horizon after EVERY root action has been evaluated.
                    scores = next
                    depth = h
                    val best = ordered(candidates, scores).firstOrNull()
                    proven = best == null || candidates.all { it == best || upper[it] <= scores[best] + EPS }
                    if (proven) { reason = "首选动作上下界收敛"; break }
                }
            } catch (stop: Stop) { reason = stop.reason }
        } else if (proven && !greedy) reason = "存在确定命中或至多一个可选动作"
        return Result(scores, hits, ExplorationSearchDiagnostics(
            requestedExtraSteps = extraSteps, completedTotalDepth = depth,
            searchMs = (System.nanoTime() - start) / 1e6, evaluatedStates = states,
            peakCachedStates = peak, uniqueLayouts = masks.size,
            rootEffectiveSamples = effective(root), sampledModelActionProven = proven && !greedy,
            stopReason = reason,
        ))
    }

    private fun value(missed: Long, remaining: Int): Bounds {
        values[missed]?.let { return it }
        checkBudget()
        val s = stats(missed)
        if (s.mass <= EPS) return Bounds(0.0, 0.0)
        val available = candidates.filter { missed and (1L shl it) == 0L && s.hits[it] > EPS }.toIntArray()
        if (available.isEmpty()) return Bounds(0.0, 0.0)
        val order = ordered(available, s.hits)
        val greedy = s.hits[order.first()]
        if (greedy >= s.mass - EPS) return Bounds(greedy, greedy)
        if (remaining == 1) return Bounds(greedy, greedy + DISCOUNT * (s.mass - greedy))
        // Do not manufacture deeper certainty from an impoverished conditional posterior.
        // Abort the whole horizon rather than mix depths between root actions.
        if (effective(s) < budget.minEffectiveSamples) throw Stop("条件样本有效量不足，保留上一完整深度")
        var best = 0.0
        var fullUpper = 0.0
        for (c in order) {
            val hit = s.hits[c]
            val bound = hit + DISCOUNT * (s.mass - hit)
            if (bound <= best + EPS) continue
            val child = value(missed or (1L shl c), remaining - 1)
            best = maxOf(best, hit + DISCOUNT * child.value)
            fullUpper = maxOf(fullUpper, hit + DISCOUNT * child.upper)
        }
        return Bounds(best, maxOf(best, fullUpper)).also {
            if (values.size < budget.maxCachedStates.coerceAtLeast(0)) values[missed] = it
        }
    }

    private fun stats(missed: Long, checkLimits: Boolean = true): Stats {
        statsCache[missed]?.let { return it }
        if (checkLimits) checkBudget()
        states++
        val hits = DoubleArray(45)
        var mass = 0.0
        var squareMass = 0.0
        for (i in masks.indices) {
            if (checkLimits && i and 127 == 0) checkBudget()
            if (masks[i] and missed != 0L) continue
            mass += weights[i]
            squareMass += squares[i]
            var bits = masks[i]
            while (bits != 0L) {
                val c = java.lang.Long.numberOfTrailingZeros(bits)
                hits[c] += weights[i]
                bits = bits and (bits - 1)
            }
        }
        return Stats(mass, squareMass, hits).also {
            if (statsCache.size < budget.maxCachedStates.coerceAtLeast(0)) statsCache[missed] = it
            peak = maxOf(peak, statsCache.size)
        }
    }

    private fun effective(s: Stats): Double = if (s.squareMass > 0) s.mass * s.mass / s.squareMass else 0.0
    private fun checkBudget() {
        if ((System.nanoTime() - start) / 1e6 >= budget.timeMs.coerceAtLeast(0)) throw Stop("达到搜索时间预算")
        if (states >= budget.maxStates.coerceAtLeast(1)) throw Stop("达到搜索状态预算")
    }

    companion object {
        const val DISCOUNT = 0.78
        private const val EPS = 1e-12
        internal fun ordered(cells: IntArray, scores: DoubleArray): List<Int> = cells.sortedWith(
            compareByDescending<Int> { kotlin.math.round(scores[it] * 1e9) }
                .thenBy { abs(it / 9 * 2 - 4) + abs(it % 9 * 2 - 8) }
                .thenBy { it },
        )
    }
}
