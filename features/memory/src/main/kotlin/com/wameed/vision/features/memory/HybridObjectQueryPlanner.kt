package com.wameed.vision.features.memory

import com.wameed.vision.core.contracts.memory.ObjectSearchQuery
import com.wameed.vision.core.contracts.memory.PersonalObject
import com.wameed.vision.core.contracts.memory.RetrievalChannel
import com.wameed.vision.core.contracts.persistence.VectorSearchHit

/**
 * Planned weighted channels selected dynamically for a query (`Phase 2`, Sec. 9.3).
 */
data class PlannedChannelWeights(
    val weightsByChannel: Map<RetrievalChannel, Float>,
)

/**
 * Scored single personal-object candidate produced by [HybridObjectQueryPlanner].
 */
data class ScoredObjectCandidate(
    val personalObject: PersonalObject,
    val normalizedScore: Float,
    val channelScores: Map<RetrievalChannel, Float>,
    val bestVisualSimilarity: Float,
    val inCurrentLiveScene: Boolean,
)

/**
 * Hybrid multi-channel Query Planner & Calibrated Scorer (`FR-020..022`, `P2-INT-022`, `P3-OD-03`).
 *
 * Explicitly avoids naive unweighted averaging across channels and enforces hard-negative
 * visual/corroboration floors so similar unregistered items never claim personal ownership.
 */
class HybridObjectQueryPlanner {

    fun planChannels(query: ObjectSearchQuery): PlannedChannelWeights {
        val rawWeights = LinkedHashMap<RetrievalChannel, Float>()
        if (RetrievalChannel.VISUAL in query.requestedChannels && query.queryVisualVector != null) {
            rawWeights[RetrievalChannel.VISUAL] = WEIGHT_VISUAL
        }
        if (RetrievalChannel.SEMANTIC in query.requestedChannels && query.queryLabel.isNotBlank()) {
            rawWeights[RetrievalChannel.SEMANTIC] = WEIGHT_SEMANTIC
        }
        if (RetrievalChannel.OCR in query.requestedChannels && query.liveOcrSnippets.isNotEmpty()) {
            rawWeights[RetrievalChannel.OCR] = WEIGHT_OCR
        }
        if (RetrievalChannel.COLOR in query.requestedChannels && query.queryAttributes.containsKey("color")) {
            rawWeights[RetrievalChannel.COLOR] = WEIGHT_COLOR
        }
        val hasNonColorAttrs = query.queryAttributes.keys.any { it != "color" }
        if (RetrievalChannel.ATTRIBUTES in query.requestedChannels && hasNonColorAttrs) {
            rawWeights[RetrievalChannel.ATTRIBUTES] = WEIGHT_ATTRIBUTES
        }
        if (RetrievalChannel.LOCATION_CONTEXT in query.requestedChannels &&
            query.liveFrameDetections.isNotEmpty()
        ) {
            rawWeights[RetrievalChannel.LOCATION_CONTEXT] = WEIGHT_LOCATION
        }
        val total = rawWeights.values.sum().coerceAtLeast(MIN_WEIGHT_SUM)
        return PlannedChannelWeights(rawWeights.mapValues { (_, w) -> w / total })
    }

    fun scoreCandidate(
        candidate: PersonalObject,
        query: ObjectSearchQuery,
        plan: PlannedChannelWeights,
        vectorHit: VectorSearchHit?,
    ): ScoredObjectCandidate {
        val scores = LinkedHashMap<RetrievalChannel, Float>()
        val bestVisual = computeVisualScore(candidate, query, vectorHit)
        if (RetrievalChannel.VISUAL in plan.weightsByChannel) {
            scores[RetrievalChannel.VISUAL] = bestVisual
        }
        if (RetrievalChannel.SEMANTIC in plan.weightsByChannel) {
            scores[RetrievalChannel.SEMANTIC] = computeSemanticScore(candidate, query.queryLabel)
        }
        if (RetrievalChannel.OCR in plan.weightsByChannel) {
            scores[RetrievalChannel.OCR] = computeOcrScore(candidate, query.liveOcrSnippets)
        }
        if (RetrievalChannel.COLOR in plan.weightsByChannel) {
            scores[RetrievalChannel.COLOR] = computeColorScore(candidate, query.queryAttributes["color"].orEmpty())
        }
        if (RetrievalChannel.ATTRIBUTES in plan.weightsByChannel) {
            scores[RetrievalChannel.ATTRIBUTES] = computeAttributeScore(candidate, query.queryAttributes)
        }
        val liveMatch = isObservedInLiveScene(candidate, query)
        if (RetrievalChannel.LOCATION_CONTEXT in plan.weightsByChannel) {
            scores[RetrievalChannel.LOCATION_CONTEXT] = if (liveMatch) 1.0f else LOCATION_FALLBACK_SCORE
        }

        val weightedSum = plan.weightsByChannel.entries.sumOf { (ch, weight) ->
            ((scores[ch] ?: 0f) * weight).toDouble()
        }.toFloat().coerceIn(0f, 1f)

        return ScoredObjectCandidate(
            personalObject = candidate,
            normalizedScore = weightedSum,
            channelScores = scores,
            bestVisualSimilarity = bestVisual,
            inCurrentLiveScene = liveMatch,
        )
    }

    private fun computeVisualScore(
        candidate: PersonalObject,
        query: ObjectSearchQuery,
        vectorHit: VectorSearchHit?,
    ): Float {
        val qVec = query.queryVisualVector ?: return 0f
        val maxEmbeddingCos = candidate.embeddings.maxOfOrNull { emb ->
            MemoryPayloadCodec.cosineSimilarity(qVec, emb.vector)
        } ?: 0f
        val indexScore = vectorHit?.similarityScore ?: 0f
        return maxOf(maxEmbeddingCos, indexScore).coerceIn(0f, 1f)
    }

    private fun computeSemanticScore(candidate: PersonalObject, queryLabel: String): Float {
        val normQ = queryLabel.trim().lowercase()
        val exactMatch = candidate.primaryLabel.equals(normQ, ignoreCase = true) ||
            candidate.aliases.any { it.alias.equals(normQ, ignoreCase = true) }
        val categoryMatch = candidate.categoryLabel.equals(normQ, ignoreCase = true) ||
            candidate.primaryLabel.lowercase().contains(normQ)
        return when {
            exactMatch -> 1.0f
            categoryMatch -> CATEGORY_MATCH_SCORE
            else -> 0f
        }
    }

    private fun computeOcrScore(candidate: PersonalObject, liveOcr: List<String>): Float {
        if (candidate.ocrTokens.isEmpty() || liveOcr.isEmpty()) return 0f
        val normalizedLive = liveOcr.joinToString(" ").lowercase()
        val matched = candidate.ocrTokens.count { tok -> normalizedLive.contains(tok.lowercase()) }
        return (matched.toFloat() / candidate.ocrTokens.size.toFloat()).coerceIn(0f, 1f)
    }

    private fun computeColorScore(candidate: PersonalObject, queryColor: String): Float {
        val objColor = candidate.attributes.firstOrNull { it.key.equals("color", ignoreCase = true) }?.value
        return when {
            objColor == null || queryColor.isBlank() -> 0f
            objColor.equals(queryColor, ignoreCase = true) -> 1.0f
            else -> 0f
        }
    }

    private fun computeAttributeScore(candidate: PersonalObject, queryAttrs: Map<String, String>): Float {
        val filtered = queryAttrs.filterKeys { !it.equals("color", ignoreCase = true) }
        if (filtered.isEmpty()) return 0f
        val matched = filtered.count { (k, v) ->
            candidate.attributes.any { attr ->
                attr.key.equals(k, ignoreCase = true) && attr.value.equals(v, ignoreCase = true)
            }
        }
        return (matched.toFloat() / filtered.size.toFloat()).coerceIn(0f, 1f)
    }

    private fun isObservedInLiveScene(candidate: PersonalObject, query: ObjectSearchQuery): Boolean {
        if (query.liveFrameDetections.isEmpty()) return false
        val labelsMatch = query.liveFrameDetections.any { det ->
            det.label.equals(candidate.primaryLabel, ignoreCase = true) ||
                det.label.equals(candidate.categoryLabel, ignoreCase = true) ||
                candidate.aliases.any { it.alias.equals(det.label, ignoreCase = true) }
        }
        return if (!labelsMatch) {
            false
        } else if (query.queryVisualVector != null && candidate.embeddings.isNotEmpty()) {
            computeVisualScore(candidate, query, null) >= MIN_VISUAL_INSTANCE_SIMILARITY
        } else {
            true
        }
    }

    companion object {
        const val MIN_ACCEPT_COMPOSITE_SCORE = 0.72f
        const val MIN_VISUAL_INSTANCE_SIMILARITY = 0.80f
        const val AMBIGUITY_MARGIN = 0.08f
        private const val WEIGHT_VISUAL = 0.45f
        private const val WEIGHT_SEMANTIC = 0.18f
        private const val WEIGHT_OCR = 0.15f
        private const val WEIGHT_COLOR = 0.10f
        private const val WEIGHT_ATTRIBUTES = 0.07f
        private const val WEIGHT_LOCATION = 0.05f
        private const val CATEGORY_MATCH_SCORE = 0.65f
        private const val LOCATION_FALLBACK_SCORE = 0.30f
        private const val MIN_WEIGHT_SUM = 1e-6f
    }
}
