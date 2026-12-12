package com.wameed.vision.core.contracts.memory

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.Port
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.contracts.platform.MotionSample

/**
 * Landmark inside a known place region (`Phase 2`, Sec. 9.2).
 */
data class Landmark(
    val landmarkId: String,
    val label: String,
    val categoryHint: HazardCategoryHint,
    val descriptorVector: FloatArray? = null,
) : ContractPayload {
    override fun equals(other: Any?): Boolean =
        this === other || (other is Landmark && landmarkId == other.landmarkId && label == other.label)

    override fun hashCode(): Int = landmarkId.hashCode()
}

data class PlaceConnection(
    val fromRegionId: String,
    val toRegionId: String,
    val transitionHint: String,
) : ContractPayload

data class PlaceRegion(
    val regionId: String,
    val name: String,
    val landmarks: List<Landmark> = emptyList(),
) : ContractPayload

data class NavigationAnchor(
    val anchorId: String,
    val regionId: String,
    val poseHint: String,
) : ContractPayload

data class PlaceFingerprint(
    val fingerprintId: String,
    val visualDescriptor: FloatArray,
    val sensorSignature: MotionSample? = null,
    val lightingConditionTag: String,
) : ContractPayload {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is PlaceFingerprint &&
                fingerprintId == other.fingerprintId &&
                lightingConditionTag == other.lightingConditionTag &&
                visualDescriptor.contentEquals(other.visualDescriptor)
            )

    override fun hashCode(): Int = fingerprintId.hashCode()
}

data class PlaceMapVersion(
    val mapVersionId: String,
    val versionNumber: Int,
    val createdAtWallClockMs: Long,
) : ContractPayload

data class Place(
    val placeId: String,
    val profileId: UserProfileId,
    val name: String,
    val regions: List<PlaceRegion> = emptyList(),
    val connections: List<PlaceConnection> = emptyList(),
    val fingerprints: List<PlaceFingerprint> = emptyList(),
    val anchors: List<NavigationAnchor> = emptyList(),
    val currentMapVersion: PlaceMapVersion,
) : ContractPayload

data class RegisterPlaceRequest(
    val operationId: OperationId,
    val profileId: UserProfileId,
    val placeId: String,
    val name: String,
    val initialRegion: PlaceRegion,
    val initialFingerprint: PlaceFingerprint,
    val anchors: List<NavigationAnchor> = emptyList(),
) : ContractPayload

data class PlaceObservationUpdate(
    val profileId: UserProfileId,
    val placeId: String,
    val newRegion: PlaceRegion? = null,
    val newConnection: PlaceConnection? = null,
    val newFingerprint: PlaceFingerprint? = null,
    val newAnchors: List<NavigationAnchor> = emptyList(),
) : ContractPayload

data class PlaceRecognitionQuery(
    val profileId: UserProfileId,
    val queryVisualDescriptor: FloatArray,
    val sensorSample: MotionSample? = null,
    val observedLandmarks: List<String> = emptyList(),
    val lightingConditionTag: String = "STANDARD",
    val nowMonotonicMs: Long,
) : ContractPayload {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is PlaceRecognitionQuery &&
                profileId == other.profileId &&
                lightingConditionTag == other.lightingConditionTag &&
                nowMonotonicMs == other.nowMonotonicMs &&
                queryVisualDescriptor.contentEquals(other.queryVisualDescriptor)
            )

    override fun hashCode(): Int = profileId.hashCode() * 31 + lightingConditionTag.hashCode()
}

data class PlaceMatchOutcome(
    val matchedPlace: Place?,
    val matchState: RetrievalMatchState,
    val confidence: DomainConfidence,
    val validity: EvidenceValidity,
    val ambiguityNote: String? = null,
) : ContractPayload {
    init {
        require(confidence.evidenceType == ConfidenceEvidenceType.PLACE_RECOGNITION) {
            "PlaceMatchOutcome confidence must be PLACE_RECOGNITION"
        }
    }
}

/**
 * Place Memory & incremental exploration contract (`FR-032..037`, `SC-08`, `SC-09`, `AT-05`).
 */
interface PlaceMemoryPort : Port {
    fun registerPlace(request: RegisterPlaceRequest): OperationOutcome<Place>

    fun addIncrementalObservation(update: PlaceObservationUpdate): AppResult<Place>

    fun recognizePlace(query: PlaceRecognitionQuery): AppResult<PlaceMatchOutcome>
}
