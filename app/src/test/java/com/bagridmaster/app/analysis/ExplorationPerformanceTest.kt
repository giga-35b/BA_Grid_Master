package com.bagridmaster.app.analysis

import com.bagridmaster.app.model.StrategyAlgorithm
import com.bagridmaster.app.vision.BoardCellObservation
import com.bagridmaster.app.vision.BoardCellState
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Calls the production solver, not a second offline algorithm. Inputs transcribed from the
 * named original screenshots isolate search performance from Android OCR / CV errors. */
class ExplorationPerformanceTest {
    private fun board(vararg rows: String) = rows.flatMapIndexed { r, row -> row.mapIndexed { c, ch ->
        BoardCellObservation(r, c, when(ch) {
            'O' -> BoardCellState.OPEN_OBJECT
            'E' -> BoardCellState.OPEN_EMPTY
            else -> BoardCellState.CLOSED
        })
    } }

    @Test fun benchmarkProductionSolverOnThreeSampleStates() {
        assumeTrue(System.getenv("BA_SEARCH_BENCHMARK") == "true")
        val fixtures = listOf(
            Triple("sample0101_origin1", board(*Array(5) { "CCCCCCCCC" }), InventoryConfiguration.ROUND_1.items),
            Triple("sample0203_origin1", board("CCCCCCCCC", "CCCCCCCCC", "OOOOCCCCC", "OOOOCCCCC", "CCCCCCCCC"),
                listOf(RectInventoryItem(2, 2, 3), RectInventoryItem(2, 3, 2))),
            Triple("sample0314_origin1", board("CEOCOOOOC", "OOOCOOOOE", "OOOEOOOOC", "OOCOOOECE", "COOOCCOOC"),
                listOf(RectInventoryItem(1, 2, 1))),
        )
        val budgets = listOf("phone-default" to ExplorationSearchBudget(),
            "depth-probe" to ExplorationSearchBudget(2000, 200_000, 20_000))
        for ((name, cells, items) in fixtures) {
            println("INPUT|$name|closed=${cells.count { it.state.isUnopened }}|items=$items|source=manually-verified-screenshot")
            for ((label, budget) in budgets) for (extra in listOf(-1, 1, 2, 3, 4, 0)) {
                val algorithm = if (extra < 0) StrategyAlgorithm.GREEDY else StrategyAlgorithm.LIMITED_LOOKAHEAD
                fun run(): Pair<ExplorationSearchDiagnostics, CellRecommendation> {
                    var diagnostics: ExplorationSearchDiagnostics? = null
                    val ranked = BoardStrategySolver().rankComputed(cells, items, algorithm,
                        extraLookaheadSteps = extra.coerceAtLeast(0), searchBudget = budget,
                        onSearchDiagnostics = { diagnostics = it })
                    assertTrue("$name produced no recommendation", ranked.isNotEmpty())
                    return checkNotNull(diagnostics) to ranked.first()
                }
                repeat(2) { run() }
                val repeats = List(5) { run() }
                fun median(selector: (ExplorationSearchDiagnostics) -> Double) = repeats.map { selector(it.first) }.sorted()[2]
                println("BENCH|$name|$label|extra=$extra|sampleMs=${median { it.samplingMs }}|searchMs=${median { it.searchMs }}|" +
                    "totalMs=${median { it.samplingMs + it.searchMs }}|maxSearchMs=${repeats.maxOf { it.first.searchMs }}|" +
                    "depths=${repeats.map { it.first.completedTotalDepth }}|states=${repeats.map { it.first.evaluatedStates }}|" +
                    "cache=${repeats.maxOf { it.first.peakCachedStates }}|proof=${repeats.map { it.first.sampledModelActionProven }}|" +
                    "cells=${repeats.map { "${'A' + it.second.column}${it.second.row + 1}" }}|stop=${repeats.last().first.stopReason}")
            }
        }
    }

    @Test fun generateHighBudgetOpeningEntriesUsingProductionSolver() {
        assumeTrue(System.getenv("BA_GENERATE_OPENING") == "true")
        for (configuration in InventoryConfiguration.entries) {
            var cells = board(*Array(5) { "CCCCCCCCC" })
            repeat(2) { step ->
                var diag: ExplorationSearchDiagnostics? = null
                val recommendation = BoardStrategySolver().rankComputed(cells, configuration.items,
                    StrategyAlgorithm.LIMITED_LOOKAHEAD, sampleBudget = 25_000, extraLookaheadSteps = 0,
                    searchBudget = ExplorationSearchBudget(5000, 200_000, 20_000),
                    onSearchDiagnostics = { diag = it }).first()
                val book = PresetOpeningBook[configuration]
                val expected = if (step == 0) book.first else book.secondAfterEmpty
                assertEquals(expected, GridCell(recommendation.row, recommendation.column))
                assertTrue(checkNotNull(diag).sampledModelActionProven)
                assertEquals(if (step == 0) book.firstCertificationDepth else book.secondCertificationDepth,
                    checkNotNull(diag).completedTotalDepth)
                println("OPENING|${configuration.name}|step=$step|row=${recommendation.row}|column=${recommendation.column}|" +
                    "miss=${recommendation.missProbability}|$diag")
                cells = cells.map { if (it.row == recommendation.row && it.column == recommendation.column)
                    it.copy(state = BoardCellState.OPEN_EMPTY) else it }
            }
        }
    }

    @Test fun boundedSearchStressWithSymmetricSparsePosterior() {
        assumeTrue(System.getenv("BA_SEARCH_BENCHMARK") == "true")
        // Synthetic stress posterior (not a game screenshot): no root action has an early
        // strict advantage. Exercise deadline/cache protection rather than easy-hit pruning.
        val samples = (0 until 45).map { (1L shl it) to 1.0 }
        repeat(3) {
            val result = ExplorationLookahead(samples, IntArray(45) { it }, ExplorationSearchBudget()).solve(0)
            assertTrue(result.diagnostics.completedTotalDepth >= 1)
            assertTrue(result.diagnostics.peakCachedStates <= 8000)
            assertFalse(result.diagnostics.sampledModelActionProven)
            assertTrue(result.diagnostics.stopReason.contains("预算"))
            println("STRESS|$it|${result.diagnostics}")
        }
    }
}
