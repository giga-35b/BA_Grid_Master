package com.bagridmaster.app.analysis

import com.bagridmaster.app.model.normalizedExtraLookaheadSteps
import org.junit.Assert.*
import org.junit.Test

class ExplorationLookaheadTest {
    private val unlimited = ExplorationSearchBudget(60_000, 1_000_000, 20_000, 0.0)
    private val candidates = intArrayOf(0, 1, 2, 3, 4, 5)
    private val samples = listOf(3L to 3.0, 12L to 1.0, 48L to 2.0, 21L to 4.0, 42L to 1.0, 9L to 2.0)

    /** Deliberately independent, no memoization or production bounds. */
    private fun brute(samples: List<Pair<Long, Double>>, available: List<Int>, depth: Int): Double {
        if (depth == 0 || available.isEmpty()) return 0.0
        return available.maxOf { c ->
            val hit = samples.filter { it.first and (1L shl c) != 0L }.sumOf { it.second }
            hit + .78 * brute(samples.filter { it.first and (1L shl c) == 0L }, available - c, depth - 1)
        }
    }

    @Test fun matchesIndependentBellmanForMultipleWeightedPosteriors() {
        repeat(12) { seed ->
            val random = kotlin.random.Random(seed)
            val samples = (1L..63L).map { it to random.nextDouble(.01, 10.0) }
            val total = samples.sumOf { it.second }
            for (extra in listOf(1, 2, 3, 4, 0)) {
                val result = ExplorationLookahead(samples, candidates, unlimited).solve(extra)
                val h = result.diagnostics.completedTotalDepth
                // Each completed finite horizon equals full enumeration; earlier stopping may
                // prove the root choice optimal, but must not mix horizons across actions.
                for (c in candidates) {
                    val hit = samples.filter { it.first and (1L shl c) != 0L }.sumOf { it.second }
                    val expected = (hit + .78 * brute(samples.filter { it.first and (1L shl c) == 0L },
                        candidates.toList() - c, h - 1)) / total
                    assertEquals("seed=$seed extra=$extra cell=$c depth=$h", expected, result.scores[c], 1e-10)
                }
                if (extra == 0) {
                    val selected = ExplorationLookahead.ordered(candidates, result.scores).first()
                    val optimal = candidates.maxOf { c ->
                        (samples.filter { it.first and (1L shl c) != 0L }.sumOf { it.second } +
                            .78 * brute(samples.filter { it.first and (1L shl c) == 0L }, candidates.toList() - c, 5)) / total
                    }
                    val chosen = (samples.filter { it.first and (1L shl selected) != 0L }.sumOf { it.second } +
                        .78 * brute(samples.filter { it.first and (1L shl selected) == 0L }, candidates.toList() - selected, 5)) / total
                    assertEquals(optimal, chosen, 1e-10)
                    assertTrue(result.diagnostics.sampledModelActionProven)
                }
            }
        }
    }

    @Test fun stateOrTimeLimitDoesNotPublishPartialRootIteration() {
        val baseline = ExplorationLookahead(samples, candidates, unlimited).solve(1, greedy = true)
        for (budget in listOf(unlimited.copy(timeMs = 0), unlimited.copy(maxStates = 2))) {
            val stopped = ExplorationLookahead(samples, candidates, budget).solve(0)
            assertEquals(1, stopped.diagnostics.completedTotalDepth)
            assertArrayEquals(baseline.scores, stopped.scores, 0.0)
            assertTrue(stopped.diagnostics.stopReason.contains("预算"))
        }
    }

    @Test fun smallConditionalSampleDoesNotFabricateCertainty() {
        val broad = (1L..63L).map { it to 1.0 }
        val result = ExplorationLookahead(broad, candidates, unlimited.copy(minEffectiveSamples = 1000.0)).solve(0)
        assertEquals(2, result.diagnostics.completedTotalDepth)
        assertTrue(result.diagnostics.stopReason.contains("样本"))
    }

    @Test fun cacheBoundAndDuplicateMasksDoNotChangeResults() {
        val split = samples.flatMap { (mask, weight) -> listOf(mask to weight / 2, mask to weight / 2) }
        val cached = ExplorationLookahead(samples, candidates, unlimited).solve(0)
        val uncached = ExplorationLookahead(split, candidates, unlimited.copy(maxCachedStates = 0)).solve(0)
        assertArrayEquals(cached.scores, uncached.scores, 1e-12)
        assertEquals(0, uncached.diagnostics.peakCachedStates)
        assertEquals(samples.size, uncached.diagnostics.uniqueLayouts)
    }

    @Test fun interruptedThirdHorizonKeepsCompletedSecondHorizon() {
        val broad = (1L..63L).map { it to 1.0 }
        val two = ExplorationLookahead(broad, candidates, unlimited).solve(1)
        val interrupted = ExplorationLookahead(broad, candidates, unlimited.copy(maxStates = 8)).solve(0)
        assertEquals(2, interrupted.diagnostics.completedTotalDepth)
        assertArrayEquals(two.scores, interrupted.scores, 1e-12)
    }

    @Test fun settingsClampAndTerminalHit() {
        assertEquals(0, normalizedExtraLookaheadSteps(-1))
        assertEquals(4, normalizedExtraLookaheadSteps(5))
        val terminal = ExplorationLookahead(listOf(1L to 1.0), intArrayOf(0, 1), unlimited).solve(0)
        assertTrue(terminal.diagnostics.sampledModelActionProven)
        assertEquals(1.0, terminal.scores[0], 0.0)
    }
}
