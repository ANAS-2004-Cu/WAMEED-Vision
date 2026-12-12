package com.wameed.vision.features.navigation

import com.wameed.vision.core.contracts.memory.Place
import com.wameed.vision.core.contracts.memory.PlaceConnection
import com.wameed.vision.core.contracts.navigation.GuidanceActionType
import com.wameed.vision.core.contracts.navigation.NavigationStep

/**
 * Shortest-path graph routing outcome over a known [Place].
 */
data class RoutePlanResult(
    val reachable: Boolean,
    val arrived: Boolean,
    val steps: List<NavigationStep>,
)

/**
 * Computes shortest valid region-to-region paths across saved [Place.regions] and
 * [Place.connections], dynamically rerouting around blocked regions (`FR-013`, `FR-014`, `FR-017`).
 */
class KnownPlaceGraphRouter {

    fun computeRoute(
        place: Place,
        startRegionId: String,
        destinationRegionId: String,
        blockedRegionIds: Set<String> = emptySet(),
    ): RoutePlanResult {
        val knownRegionIds = place.regions.mapTo(HashSet()) { it.regionId }
        val validInputs = startRegionId in knownRegionIds &&
            destinationRegionId in knownRegionIds &&
            destinationRegionId !in blockedRegionIds
        return when {
            startRegionId == destinationRegionId -> RoutePlanResult(
                reachable = true,
                arrived = true,
                steps = emptyList(),
            )
            !validInputs -> RoutePlanResult(reachable = false, arrived = false, steps = emptyList())
            else -> buildRoutePlan(place, startRegionId, destinationRegionId, blockedRegionIds)
        }
    }

    private fun buildRoutePlan(
        place: Place,
        startRegionId: String,
        destinationRegionId: String,
        blockedRegionIds: Set<String>,
    ): RoutePlanResult {
        val edgePath = shortestEdgePath(place, startRegionId, destinationRegionId, blockedRegionIds)
            ?: return RoutePlanResult(reachable = false, arrived = false, steps = emptyList())

        val regionById = place.regions.associateBy { it.regionId }
        val steps = edgePath.mapIndexed { idx, edge ->
            val landmarkLabel = regionById[edge.toRegionId]?.landmarks?.firstOrNull()?.label
            NavigationStep(
                stepIndex = idx,
                fromRegionId = edge.fromRegionId,
                toRegionId = edge.toRegionId,
                targetLandmarkLabel = landmarkLabel,
                transitionHint = edge.transitionHint,
                proposedAction = inferAction(edge.transitionHint, idx == edgePath.lastIndex),
            )
        }
        return RoutePlanResult(reachable = true, arrived = false, steps = steps)
    }

    private fun shortestEdgePath(
        place: Place,
        startRegionId: String,
        destinationRegionId: String,
        blockedRegionIds: Set<String>,
    ): List<PlaceConnection>? {
        val outgoing = place.connections.groupBy { it.fromRegionId }
        val queue = ArrayDeque<String>()
        val parentEdge = HashMap<String, PlaceConnection>()
        val visited = HashSet<String>().apply { add(startRegionId) }
        queue.addLast(startRegionId)

        var found = false
        while (queue.isNotEmpty() && !found) {
            val current = queue.removeFirst()
            val neighbors = outgoing[current].orEmpty().filter {
                it.toRegionId !in blockedRegionIds && visited.add(it.toRegionId)
            }
            for (edge in neighbors) {
                parentEdge[edge.toRegionId] = edge
                if (edge.toRegionId == destinationRegionId) {
                    found = true
                    break
                }
                queue.addLast(edge.toRegionId)
            }
        }
        return if (found) reconstructPath(startRegionId, destinationRegionId, parentEdge) else null
    }

    private fun reconstructPath(
        startRegionId: String,
        destinationRegionId: String,
        parentEdge: Map<String, PlaceConnection>,
    ): List<PlaceConnection> {
        val reversed = mutableListOf<PlaceConnection>()
        var cursor = destinationRegionId
        while (cursor != startRegionId) {
            val edge = parentEdge[cursor] ?: break
            reversed.add(edge)
            cursor = edge.fromRegionId
        }
        return reversed.asReversed()
    }

    private fun inferAction(transitionHint: String, isLastStep: Boolean): GuidanceActionType {
        val hintUpper = transitionHint.uppercase()
        return when {
            "LEFT" in hintUpper -> GuidanceActionType.TURN_LEFT_AT_LANDMARK
            "RIGHT" in hintUpper -> GuidanceActionType.TURN_RIGHT_AT_LANDMARK
            isLastStep -> GuidanceActionType.APPROACHING_DESTINATION
            else -> GuidanceActionType.CONTINUE_STRAIGHT_IN_CORRIDOR
        }
    }
}
