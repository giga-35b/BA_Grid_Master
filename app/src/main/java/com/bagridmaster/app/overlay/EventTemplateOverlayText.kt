package com.bagridmaster.app.overlay

import com.bagridmaster.app.analysis.AnalysisResult
import com.bagridmaster.app.analysis.EventTemplateStatus
import com.bagridmaster.app.analysis.ItemCardRecognition
import kotlin.math.roundToInt

/** Four stable lines shared by exported annotations and the live screen overlay. */
fun AnalysisResult.eventTemplateOverlayLines(): List<String> {
    val recognition = eventTemplateRecognition
    val knownRecognition = recognition?.takeIf { it.status == EventTemplateStatus.KNOWN_EVENT && it.eventId != null }
    val firstLine = if (knownRecognition != null) {
        val name = knownRecognition.eventChineseName?.takeIf { it.isNotBlank() }
            ?: knownRecognition.eventName?.takeIf { it.isNotBlank() }
            ?: "未知活动"
        "活动模板：$name  置信度：${confidenceText(knownRecognition.score)}"
    } else {
        val candidate = recognition?.candidates?.firstOrNull()
        val candidateName = candidate?.eventChineseName?.takeIf { it.isNotBlank() }
            ?: candidate?.eventName?.takeIf { it.isNotBlank() }
            ?: "无"
        "未匹配到已有活动  （潜在备选：$candidateName  置信度：${confidenceText(candidate?.score ?: recognition?.score ?: 0.0)}）"
    }
    val cardLines = (0..2).map { index ->
        val card = inventory.firstOrNull { it.index == index }
        val match = recognition?.cards?.firstOrNull { it.cardIndex == index }
        val name = if (knownRecognition != null) {
            match?.assignedItemName?.takeIf { it.isNotBlank() } ?: "未知物品"
        } else {
            itemRomanName(card)
        }
        val confidenceSuffix = if (knownRecognition != null) {
            val selectedScore = match?.candidates
                ?.firstOrNull { it.eventId == knownRecognition.eventId }
                ?.score
            "  置信度：${selectedScore?.let(::confidenceText) ?: "?"}"
        } else {
            ""
        }
        "物品${('a'.code + index).toChar()}：$name  尺寸：${shapeText(card)}  剩余数量：${card?.remainingCount ?: "?"}$confidenceSuffix"
    }
    return listOf(firstLine, *cardLines.toTypedArray())
}

private fun shapeText(card: ItemCardRecognition?): String = card?.shape?.let { shape ->
    "${maxOf(shape.rows, shape.columns)}×${minOf(shape.rows, shape.columns)}"
} ?: "?"

private fun itemRomanName(card: ItemCardRecognition?): String = when (shapeText(card)) {
    "2×1" -> "ItemI"
    "3×1" -> "ItemII"
    "4×1" -> "ItemIII"
    "2×2" -> "ItemIV"
    "3×2" -> "ItemV"
    "4×2" -> "ItemVI"
    "3×3" -> "ItemVII"
    else -> "Item?"
}

private fun confidenceText(value: Double): String =
    "${(value.coerceIn(0.0, 1.0) * 100).roundToInt()}%"
