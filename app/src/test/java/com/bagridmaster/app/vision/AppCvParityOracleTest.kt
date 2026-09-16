package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.*
import java.awt.image.BufferedImage
import java.io.File
import java.security.MessageDigest
import javax.imageio.ImageIO
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Test-only bridge used by offline_recognizer.  It deliberately calls the production Kotlin CV
 * classes instead of maintaining a second "almost the same" implementation.  No Android UI,
 * capture API, ML Kit OCR or production source is changed by this bridge.
 *
 * Environment:
 *   BA_GRID_PARITY_INPUT  newline separated absolute image paths
 *   BA_GRID_PARITY_OUTPUT absolute NDJSON output path
 *   BA_GRID_PARITY_STATEFUL true to retain ItemTemplateStore between listed frames
 *   BA_GRID_PARITY_PREVIEW_DIR optional directory for aligned previews and split tiles
 */
class AppCvParityOracleTest {
    @Test fun exportProductionCvStages() {
        val input = System.getenv("BA_GRID_PARITY_INPUT").orEmpty()
        val output = System.getenv("BA_GRID_PARITY_OUTPUT").orEmpty()
        assumeTrue("offline parity export was not requested", input.isNotBlank() && output.isNotBlank())
        val stateful = System.getenv("BA_GRID_PARITY_STATEFUL").equals("true", ignoreCase = true)
        val phaseGuard = System.getenv("BA_GRID_PARITY_PHASE_GUARD").equals("true", ignoreCase = true)
        val silhouetteRecovery = System.getenv("BA_GRID_PARITY_SILHOUETTE_RECOVERY").equals("true", ignoreCase = true)
        val inventoryRecovery = System.getenv("BA_GRID_PARITY_INVENTORY_RECOVERY").equals("true", ignoreCase = true)
        val boardMatchMode = when (System.getenv("BA_GRID_PARITY_BOARD_MATCH_MODE").orEmpty().uppercase()) {
            "PRESET", "PRESET_ONLY" -> OfflinePresetBoardMatcher.Mode.PRESET_ONLY
            "FALLBACK", "FALLBACK_ONLY" -> OfflinePresetBoardMatcher.Mode.FALLBACK_ONLY
            else -> OfflinePresetBoardMatcher.Mode.AUTO
        }
        val previewRoot = System.getenv("BA_GRID_PARITY_PREVIEW_DIR").orEmpty()
            .takeIf { it.isNotBlank() }?.let(::File)
        val paths = File(input).readLines().filter { it.isNotBlank() }
        ItemTemplateStore.update(emptyList())
        val detector = GameVisionDetector()
        val eventTemplateRoot = File(repositoryRoot(), "offline_recognizer/event_templates")
        val eventTemplateMatcher = EventTemplateMatcher(
            File(eventTemplateRoot, "library.json").readText(Charsets.UTF_8),
            { relative -> readPatch(File(eventTemplateRoot, relative)) },
        )
        val presetBoardMatcher = OfflinePresetBoardMatcher(
            File(eventTemplateRoot, "library.json").readText(Charsets.UTF_8),
            { relative -> readPatch(File(eventTemplateRoot, relative)) },
            boardMatchMode,
        )
        val lines = paths.map { path ->
            if (!stateful) ItemTemplateStore.update(emptyList())
            val frame = readFrame(File(path))
            val initialDetected = detector.analyze(frame)
            if (initialDetected == null) return@map json(obj(
                "source" to path,
                "width" to frame.width,
                "height" to frame.height,
                "detected" to false,
            ))
            val phaseResult = if (phaseGuard) OfflineBoardPhaseCorrectorV2().correct(frame, detector, initialDetected)
                else OfflineBoardPhaseCorrectorV2.Result(initialDetected, null)
            val inventoryResult = if (inventoryRecovery) {
                OfflineInventoryRecognitionRecovery().recover(frame, phaseResult.detection)
            } else OfflineInventoryRecognitionRecovery.Result(
                phaseResult.detection,
                OfflineInventoryRecognitionRecovery.Diagnostic(
                    applied = false,
                    trayReplaced = false,
                    recoveredCards = emptyList(),
                    spriteAdjustedCards = emptyList(),
                    candidateCount = 0,
                    oldScore = 0.0,
                    newScore = 0.0,
                    reason = "offline inventory recovery disabled",
                ),
            )
            val cellRefiner = OfflineCellStateRefiner()
            val initialCellRefinement = cellRefiner.refine(frame, inventoryResult.detection)
            // Completed silhouettes are found before the final state decision. Their non-dark
            // pixels provide a board-local opened-background model for late-board ambiguities.
            val initialSilhouetteResult = if (silhouetteRecovery) {
                OfflineSilhouettePriorityRecovery().recover(frame, initialCellRefinement.detection)
            } else OfflineSilhouettePriorityRecovery.Result(initialCellRefinement.detection, emptyList())
            val silhouetteCells = initialSilhouetteResult.candidates
                .flatMapTo(mutableSetOf()) { it.cells }
            val backgroundRefinement = if (silhouetteRecovery) {
                cellRefiner.refineWithSilhouetteBackground(
                    frame, initialSilhouetteResult.detection, silhouetteCells)
            } else OfflineCellStateRefiner.Result(
                initialSilhouetteResult.detection,
                OfflineCellStateRefiner.Diagnostic(emptyList(), emptyList(), emptyList(), 0, 0.0, 0.0),
            )
            val cellRefinement = OfflineCellStateRefiner.Result(
                backgroundRefinement.detection,
                cellRefiner.mergeDiagnostics(initialCellRefinement.diagnostic,
                    backgroundRefinement.diagnostic),
            )
            val silhouetteResult = initialSilhouetteResult.copy(detection = cellRefinement.detection)
            val detected = silhouetteResult.detection
            val stable = ItemTemplateStore.recoverFinishedArtwork(detected.itemCards)
            val previews = TemplatePreviewNormalizer().preparePreviews(stable)
            val cards = stable.zip(previews) { card, preview -> card.copy(templatePreview = preview) }
            val previewFiles = exportPreviewFiles(path, cards, previewRoot)
            val eventTemplate = eventTemplateMatcher.match(cards)
            val scoredPresetBoard = presetBoardMatcher.match(
                frame, detected, cards, eventTemplate, silhouetteResult)
            val legacyCompletion = FragmentCompletionPlanner().analyze(frame,
                if (scoredPresetBoard.source == OfflinePresetBoardMatcher.Source.LIVE_LEGACY_FALLBACK) detected
                else scoredPresetBoard.detection, cards)
            val presetBoard = presetBoardMatcher.validateLiveAgainstLegacy(scoredPresetBoard, legacyCompletion, cards, detected)
            val templateDetected = presetBoard.detection
            val completion = presetBoardMatcher.applyToCompletion(legacyCompletion, cards, presetBoard)
            if (stateful) ItemTemplateStore.update(cards)
            encode(path, frame, templateDetected, cards, completion, phaseResult.diagnostic,
                silhouetteResult.candidates, silhouetteResult.proposals, silhouetteResult.debugMask,
                cellRefinement.diagnostic, inventoryResult.diagnostic, previewFiles, eventTemplate,
                presetBoard)
        }
        File(output).apply { parentFile?.mkdirs() }.writeText(lines.joinToString("\n"), Charsets.UTF_8)
    }

    private fun encode(
        path: String,
        frame: RgbaFrame,
        detected: GameVisionDetection,
        cards: List<ItemCardRecognition>,
        completion: FragmentCompletion,
        phaseDiagnostic: OfflineBoardPhaseCorrectorV2.Diagnostic?,
        silhouetteCandidates: List<OfflineSilhouettePriorityRecovery.Candidate>,
        silhouetteProposals: List<OfflineSilhouettePriorityRecovery.Candidate>,
        silhouetteDebugMask: OfflineSilhouettePriorityRecovery.DebugMask?,
        cellRefinement: OfflineCellStateRefiner.Diagnostic,
        inventoryDiagnostic: OfflineInventoryRecognitionRecovery.Diagnostic,
        previewFiles: List<PreviewFiles>,
        eventTemplate: EventTemplateRecognition,
        presetBoard: OfflinePresetBoardMatcher.Result,
    ): String {
        val board = detected.geometry.board
        return json(obj(
            "schema" to "app-cv-parity-v1",
            "source" to path,
            "width" to frame.width,
            "height" to frame.height,
            "detected" to true,
            "board" to obj(
                "region" to region(board.region),
                "rows" to board.rows,
                "columns" to board.columns,
                "confidence" to board.confidence,
                "subpixel" to board.subpixelGrid?.let { obj(
                    "origin_x" to it.originX,
                    "origin_y" to it.originY,
                    "cell_width" to it.cellSizePx,
                    "cell_height" to it.cellHeightPx,
                ) },
            ),
            "tray" to detected.geometry.itemTray?.let(::region),
            "detector_label" to detected.geometry.detectorLabel,
            "board_content_score" to detected.boardContentScore,
            "strict_square_fit" to obj(
                "used" to detected.strictSquareFitUsed,
                "confidence" to detected.strictSquareFitConfidence,
                "anchor_count" to detected.strictSquareAnchorCount,
            ),
            "offline_phase_correction" to phaseDiagnostic?.let { diagnostic -> obj(
                "applied" to diagnostic.applied,
                "phase_rows_from_raw" to diagnostic.phaseRowsFromRaw,
                "phase_columns_from_raw" to diagnostic.phaseColumnsFromRaw,
                "exposed_sides" to diagnostic.exposedSides,
                "original_region" to region(diagnostic.originalRegion),
                "raw_region" to region(diagnostic.rawRegion),
                "original_boundary_prominence" to diagnostic.originalEdges.boundaryProminence,
                "raw_boundary_prominence" to diagnostic.rawEdges.boundaryProminence,
                "original_cross_line_count" to diagnostic.originalEdges.crossLineCount,
                "raw_cross_line_count" to diagnostic.rawEdges.crossLineCount,
                "reason" to diagnostic.reason,
            ) },
            "offline_silhouette_recovery" to obj(
                "applied" to silhouetteCandidates.isNotEmpty(),
                "candidates" to silhouetteCandidates.map { candidate -> obj(
                    "rows" to candidate.rows,
                    "columns" to candidate.columns,
                    "cells" to candidate.cells.map(::cell).sorted(),
                    "mean_dark_ratio" to candidate.meanDarkRatio,
                    "mean_strict_dark_ratio" to candidate.meanStrictDarkRatio,
                    "minimum_expanded_dark_ratio" to candidate.minimumExpandedDarkRatio,
                    "maximum_third_colour_ratio" to candidate.maximumThirdColourRatio,
                    "mean_third_colour_ratio" to candidate.meanThirdColourRatio,
                    "connected_dark_ratio" to candidate.connectedDarkRatio,
                    "touched_cells" to candidate.touchedCells,
                    "outer_ring_dark_ratio" to candidate.outerRingDarkRatio,
                    "prior_open_evidence_cells" to candidate.priorOpenEvidenceCells,
                    "cell_expanded_ratios" to candidate.cellExpandedRatios,
                    "internal_segment_count" to candidate.internalSegmentCount,
                    "crossed_internal_segments" to candidate.crossedInternalSegments,
                    "reliable_gap_segments" to candidate.reliableGapSegments,
                    "unknown_internal_segments" to candidate.unknownInternalSegments,
                    "structure_score" to candidate.structureScore,
                    "soft_score" to candidate.softScore,
                    "negative_evidence" to candidate.negativeEvidence,
                    "score" to candidate.score,
                    "perimeter_segment_count" to candidate.perimeterSegmentCount,
                    "touched_perimeter_segments" to candidate.touchedPerimeterSegments,
                    "crossed_outside_segments" to candidate.crossedOutsideSegments,
                    "visible_internal_grid_segments" to candidate.visibleInternalGridSegments,
                    "confirmed_perimeter_grid_segments" to candidate.confirmedPerimeterGridSegments,
                    "accepted" to candidate.accepted,
                    "rejection_reason" to candidate.rejectionReason,
                ) },
                "proposals" to silhouetteProposals.map { candidate -> obj(
                    "rows" to candidate.rows,
                    "columns" to candidate.columns,
                    "cells" to candidate.cells.map(::cell).sorted(),
                    "mean_dark_ratio" to candidate.meanDarkRatio,
                    "mean_strict_dark_ratio" to candidate.meanStrictDarkRatio,
                    "minimum_expanded_dark_ratio" to candidate.minimumExpandedDarkRatio,
                    "maximum_third_colour_ratio" to candidate.maximumThirdColourRatio,
                    "mean_third_colour_ratio" to candidate.meanThirdColourRatio,
                    "connected_dark_ratio" to candidate.connectedDarkRatio,
                    "touched_cells" to candidate.touchedCells,
                    "outer_ring_dark_ratio" to candidate.outerRingDarkRatio,
                    "prior_open_evidence_cells" to candidate.priorOpenEvidenceCells,
                    "cell_expanded_ratios" to candidate.cellExpandedRatios,
                    "internal_segment_count" to candidate.internalSegmentCount,
                    "crossed_internal_segments" to candidate.crossedInternalSegments,
                    "reliable_gap_segments" to candidate.reliableGapSegments,
                    "unknown_internal_segments" to candidate.unknownInternalSegments,
                    "structure_score" to candidate.structureScore,
                    "soft_score" to candidate.softScore,
                    "negative_evidence" to candidate.negativeEvidence,
                    "score" to candidate.score,
                    "perimeter_segment_count" to candidate.perimeterSegmentCount,
                    "touched_perimeter_segments" to candidate.touchedPerimeterSegments,
                    "crossed_outside_segments" to candidate.crossedOutsideSegments,
                    "visible_internal_grid_segments" to candidate.visibleInternalGridSegments,
                    "confirmed_perimeter_grid_segments" to candidate.confirmedPerimeterGridSegments,
                    "accepted" to candidate.accepted,
                    "rejection_reason" to candidate.rejectionReason,
                ) },
                "debug_mask" to silhouetteDebugMask?.let { mask -> obj(
                    "width" to mask.width,
                    "height" to mask.height,
                    "strict_rows_rle" to mask.strictRowsRle,
                    "expanded_rows_rle" to mask.expandedRowsRle,
                    "relative_rows_rle" to mask.relativeRowsRle,
                    "third_colour_rows_rle" to mask.thirdColourRowsRle,
                    "scanned_shapes" to mask.scannedShapes,
                    "closed_twin_repairs" to mask.closedTwinRepairs,
                ) },
            ),
            "offline_cell_state_refinement" to obj(
                "selected_downgrades" to cellRefinement.selectedDowngrades,
                "closed_texture_repairs" to cellRefinement.closedTextureRepairs,
                "empty_texture_repairs" to cellRefinement.emptyTextureRepairs,
                "silhouette_background_repairs" to cellRefinement.silhouetteBackgroundRepairs,
                "silhouette_closed_repairs" to cellRefinement.silhouetteClosedRepairs,
                "silhouette_background_prototype_count" to cellRefinement.silhouetteBackgroundPrototypeCount,
                "multi_hypothesis_background_repairs" to cellRefinement.multiHypothesisBackgroundRepairs,
                "multi_hypothesis_closed_repairs" to cellRefinement.multiHypothesisClosedRepairs,
                "background_iteration_count" to cellRefinement.backgroundIterationCount,
                "closed_anchor_count" to cellRefinement.closedAnchorCount,
                "closed_gradient_density_median" to cellRefinement.closedGradientDensityMedian,
                "closed_gradient_p90_median" to cellRefinement.closedGradientP90Median,
            ),
            "offline_inventory_recovery" to obj(
                "applied" to inventoryDiagnostic.applied,
                "tray_replaced" to inventoryDiagnostic.trayReplaced,
                "recovered_cards" to inventoryDiagnostic.recoveredCards,
                "sprite_adjusted_cards" to inventoryDiagnostic.spriteAdjustedCards,
                "candidate_count" to inventoryDiagnostic.candidateCount,
                "old_score" to inventoryDiagnostic.oldScore,
                "new_score" to inventoryDiagnostic.newScore,
                "reason" to inventoryDiagnostic.reason,
            ),
            "cards" to cards.mapIndexed { cardIndex, card -> obj(
                "index" to card.index,
                "card_region" to region(card.cardRegion),
                "sprite_region" to region(card.spriteRegion),
                "footprint_region" to region(card.footprintRegion),
                "count_region" to region(card.countRegion),
                "shape" to card.shape?.let { shape -> obj(
                    "rows" to shape.rows,
                    "columns" to shape.columns,
                    "cell_count" to shape.cellCount,
                ) },
                "is_finished" to card.isFinished,
                "remaining_count" to card.remainingCount,
                "confidence" to card.confidence,
                "preview" to card.templatePreview?.let { preview -> obj(
                    "rows" to preview.rows,
                    "columns" to preview.columns,
                    "rotation_degrees" to preview.rotationDegrees,
                    "has_aligned_patch" to (preview.aligned != null),
                    "tile_count" to preview.tiles.size,
                    "aligned_path" to previewFiles.getOrNull(cardIndex)?.aligned,
                    "tile_paths" to (previewFiles.getOrNull(cardIndex)?.tiles ?: emptyList<String>()),
                    "explanation" to preview.explanation,
                ) },
            ) },
            "event_template" to obj(
                "status" to eventTemplate.status.name,
                "event_id" to eventTemplate.eventId,
                "event_name" to eventTemplate.eventName,
                "event_chinese_name" to eventTemplate.eventChineseName,
                "score" to eventTemplate.score,
                "margin" to eventTemplate.margin,
                "usable_cards" to eventTemplate.usableCards,
                "supporting_cards" to eventTemplate.supportingCards,
                "elapsed_ms" to eventTemplate.elapsedMs,
                "candidates" to eventTemplate.candidates.map { candidate -> obj(
                    "event_id" to candidate.eventId,
                    "event_name" to candidate.eventName,
                    "event_chinese_name" to candidate.eventChineseName,
                    "score" to candidate.score,
                    "supporting_cards" to candidate.supportingCards,
                ) },
                "cards" to eventTemplate.cards.map { card -> obj(
                    "card_index" to card.cardIndex,
                    "usable" to card.usable,
                    "best_score" to card.bestScore,
                    "best_margin" to card.bestMargin,
                    "assigned_item_index" to card.assignedItemIndex,
                    "assigned_item_name" to card.assignedItemName,
                    "inferred_from_event" to card.inferredFromEvent,
                    "candidates" to card.candidates.map { candidate -> obj(
                        "event_id" to candidate.eventId,
                        "event_chinese_name" to candidate.eventChineseName,
                        "score" to candidate.score,
                        "item_index" to candidate.itemIndex,
                        "item_name" to candidate.itemName,
                    ) },
                ) },
            ),
            "offline_preset_board_match" to obj(
                "source" to presetBoard.source.name,
                "event_id" to presetBoard.eventId,
                "event_name" to presetBoard.eventName,
                "explanation" to presetBoard.explanation,
                "accepted" to presetBoard.accepted.map(::presetCandidateJson),
                "candidates" to presetBoard.candidates.map(::presetCandidateJson),
                "fragment_foreground_mask" to presetBoard.fragmentForegroundMask?.let { mask -> obj(
                    "width" to mask.width,
                    "height" to mask.height,
                    "rows_rle" to mask.rowsRle,
                ) },
            ),
            "cells" to completion.boardCells.map { cell -> obj(
                "row" to cell.row,
                "column" to cell.column,
                "state" to cell.state.name,
                "presence" to cell.presence?.let { presence -> obj(
                    "chromatic_ratio" to presence.chromaticRatio,
                    "pale_ratio" to presence.paleRatio,
                    "connected_foreground_ratio" to presence.connectedForegroundRatio,
                    "opened_background_ratio" to presence.openedBackgroundRatio,
                    "unexplained_ratio" to presence.unexplainedRatio,
                    "explanation" to presence.explanation,
                ) },
                "classification" to cell.classification?.let { classification -> obj(
                    "closed_score" to classification.closedScore,
                    "empty_score" to classification.emptyScore,
                    "fragment_score" to classification.fragmentScore,
                ) },
            ) },
            "fragment_edges" to detected.fragmentEdges.map { edge -> obj(
                "row" to edge.cell.row,
                "column" to edge.cell.column,
                "raw" to listOf(edge.top, edge.right, edge.bottom, edge.left),
                "background" to listOf(edge.backgroundTop, edge.backgroundRight,
                    edge.backgroundBottom, edge.backgroundLeft),
                "assisted" to listOf(edge.assistedTop, edge.assistedRight,
                    edge.assistedBottom, edge.assistedLeft),
                "axis_hints" to listOf(edge.verticalHint, edge.horizontalHint),
                "occupancy" to listOf(edge.occupancy.top, edge.occupancy.right,
                    edge.occupancy.bottom, edge.occupancy.left).map { side -> obj(
                        "coverage" to side.coverage,
                        "longest_run" to side.longestRun,
                        "depth_persistence" to side.depthPersistence,
                        "score" to side.score,
                    ) },
            ) },
            "objects" to completion.objects.map(::objectJson),
            "recommendations" to completion.recommendations.map { recommendation -> obj(
                "row" to recommendation.row,
                "column" to recommendation.column,
                "miss_probability" to recommendation.missProbability,
                "strategy" to recommendation.strategy,
                "is_exploration" to recommendation.isExploration,
            ) },
            "full_completions" to completion.fullCompletions.map { planned -> obj(
                "object_id" to planned.objectId,
                "item_index" to planned.itemIndex,
                "footprints" to planned.footprints.map { footprint -> footprint.map(::cell).sorted() },
                "basis" to planned.basis,
            ) },
            "diagnostics" to completion.diagnosticNotes,
        ))
    }

    private fun objectJson(value: BoardObjectObservation) = obj(
        "id" to value.id,
        "phase" to value.phase.name,
        "observed_cells" to value.observedCells.map(::cell).sorted(),
        "possible_item_indices" to value.possibleItemIndices,
        "confidence" to value.confidence,
        "evidence" to value.evidence,
        "completion_evidence" to value.completionEvidence,
        "estimated_footprint" to value.estimatedFootprint.map(::cell).sorted(),
        "type_scores" to value.typeScores.map { score -> obj(
            "item_index" to score.itemIndex,
            "appearance_score" to score.appearanceScore,
            "retained" to score.retained,
        ) },
        "local_match" to value.localMatch?.let { match -> obj(
            "accepted" to match.accepted,
            "margin" to match.margin,
            "evidence" to match.evidence,
            "candidates" to match.candidates.map { candidate -> obj(
                "item_index" to candidate.itemIndex,
                "origin" to cell(candidate.origin),
                "rows" to candidate.rows,
                "columns" to candidate.columns,
                "rotation_degrees" to candidate.rotationDegrees,
                "similarity" to candidate.similarity,
                "mask_similarity" to candidate.maskSimilarity,
                "texture_similarity" to candidate.textureSimilarity,
                "pre_rotation_degrees" to candidate.preRotationDegrees,
                "cells" to candidate.cells.map(::cell).sorted(),
            ) },
        ) },
    )


    private fun presetCandidateJson(value: OfflinePresetBoardMatcher.Candidate) = obj(
        "phase" to value.phase.name,
        "event_id" to value.eventId,
        "item_index" to value.itemIndex,
        "item_name" to value.itemName,
        "origin" to cell(value.origin),
        "rows" to value.rows,
        "columns" to value.columns,
        "rotation_degrees" to value.rotationDegrees,
        "cells" to value.cells.map(::cell).sorted(),
        "observed_cells" to value.observedCells.map(::cell).sorted(),
        "mask_score" to value.maskScore,
        "colour_score" to value.colourScore,
        "texture_score" to value.textureScore,
        "contour_score" to value.contourScore,
        "contour_samples" to value.contourSamples,
        "gradient_score" to value.gradientScore,
        "wrong_colour_ratio" to value.wrongColourRatio,
        "extension_score" to value.extensionScore,
        "structure_score" to value.structureScore,
        "score" to value.score,
        "alignment_offset_x" to value.alignmentOffsetX,
        "alignment_offset_y" to value.alignmentOffsetY,
        "equivalent_rotations" to value.equivalentRotations,
        "ambiguity_margin" to value.ambiguityMargin,
        "accepted" to value.accepted,
        "rejection_reason" to value.rejectionReason,
        "tiles" to value.tileEvidence.map { tile -> obj(
            "cell" to cell(tile.cell),
            "template_row" to tile.templateRow,
            "template_column" to tile.templateColumn,
            "mask_score" to tile.maskScore,
            "colour_score" to tile.colourScore,
            "texture_score" to tile.textureScore,
            "texture_reliable" to tile.textureReliable,
            "contour_score" to tile.contourScore,
            "contour_samples" to tile.contourSamples,
            "gradient_score" to tile.gradientScore,
            "wrong_colour_ratio" to tile.wrongColourRatio,
            "extension_score" to tile.extensionScore,
            "extension_contradictions" to tile.extensionContradictions,
            "score" to tile.score,
        ) },
    )
    private data class PreviewFiles(val aligned: String?, val tiles: List<String>)

    private fun exportPreviewFiles(
        sourcePath: String,
        cards: List<ItemCardRecognition>,
        root: File?,
    ): List<PreviewFiles> {
        if (root == null) return emptyList()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(File(sourcePath).absolutePath.toByteArray(Charsets.UTF_8))
            .take(4).joinToString("") { "%02x".format(it) }
        val stem = File(sourcePath).nameWithoutExtension
            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
        val sample = File(root, "${stem}__${digest}").apply { mkdirs() }
        return cards.map { card ->
            val preview = card.templatePreview
            val aligned = preview?.aligned?.let { patch ->
                File(sample, "card${card.index + 1}-aligned.png").also { writePatch(patch, it) }
                    .absolutePath
            }
            val tiles = preview?.tiles.orEmpty().mapIndexed { tileIndex, patch ->
                File(sample, "card${card.index + 1}-tile-${tileIndex + 1}.png")
                    .also { writePatch(patch, it) }.absolutePath
            }
            PreviewFiles(aligned, tiles)
        }
    }

    private fun writePatch(patch: RgbaPatch, target: File) {
        val image = BufferedImage(patch.width, patch.height, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until patch.height) for (x in 0 until patch.width) {
            val offset = (y * patch.width + x) * 4
            val r = patch.rgba8888[offset].toInt() and 255
            val g = patch.rgba8888[offset + 1].toInt() and 255
            val b = patch.rgba8888[offset + 2].toInt() and 255
            val a = patch.rgba8888[offset + 3].toInt() and 255
            image.setRGB(x, y, (a shl 24) or (r shl 16) or (g shl 8) or b)
        }
        target.parentFile?.mkdirs()
        ImageIO.write(image, "png", target)
        image.flush()
    }


    private fun repositoryRoot(): File =
        generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, "offline_recognizer/event_templates/library.json").isFile }

    private fun readPatch(file: File): RgbaPatch? {
        val image = ImageIO.read(file) ?: return null
        return try {
            val bytes = ByteArray(image.width * image.height * 4)
            for (y in 0 until image.height) for (x in 0 until image.width) {
                val colour = image.getRGB(x, y)
                val offset = (y * image.width + x) * 4
                bytes[offset] = (colour shr 16).toByte()
                bytes[offset + 1] = (colour shr 8).toByte()
                bytes[offset + 2] = colour.toByte()
                bytes[offset + 3] = (colour ushr 24).toByte()
            }
            RgbaPatch(image.width, image.height, bytes)
        } finally {
            image.flush()
        }
    }
    private fun readFrame(file: File): RgbaFrame {
        val image = checkNotNull(ImageIO.read(file)) { "Cannot decode ${file.absolutePath}" }
        val bytes = ByteArray(image.width * image.height * 4)
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val rgb = image.getRGB(x, y)
            val offset = (y * image.width + x) * 4
            bytes[offset] = (rgb shr 16).toByte()
            bytes[offset + 1] = (rgb shr 8).toByte()
            bytes[offset + 2] = rgb.toByte()
            bytes[offset + 3] = 255.toByte()
        }
        val frame = RgbaFrame(image.width, image.height, image.width * 4, bytes, 0L)
        image.flush()
        return frame
    }

    private fun region(value: ScreenRegion) = obj(
        "left" to value.left,
        "top" to value.top,
        "right" to value.right,
        "bottom" to value.bottom,
    )

    private fun cell(value: GridCell) = "${('A'.code + value.column).toChar()}${value.row + 1}"

    private data class RawJson(val text: String)

    private fun obj(vararg fields: Pair<String, Any?>): RawJson = RawJson(
        fields.joinToString(",", "{", "}") { quote(it.first) + ":" + json(it.second) },
    )

    private fun json(value: Any?): String = when (value) {
        null -> "null"
        is RawJson -> value.text
        is String -> quote(value)
        is Boolean, is Int, is Long, is Float, is Double -> value.toString()
        is Iterable<*> -> value.joinToString(",", "[", "]") { json(it) }
        else -> error("Unsupported JSON type ${value.javaClass.name}")
    }

    private fun quote(value: String): String = buildString(value.length + 2) {
        append('"')
        value.forEach { character -> when (character) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (character.code < 0x20) append("\\u%04x".format(character.code)) else append(character)
        } }
        append('"')
    }
}
