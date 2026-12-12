package com.wameed.vision.features.memory

import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.memory.Landmark
import com.wameed.vision.core.contracts.memory.NavigationAnchor
import com.wameed.vision.core.contracts.memory.ObjectAlias
import com.wameed.vision.core.contracts.memory.ObjectAttribute
import com.wameed.vision.core.contracts.memory.ObjectEmbedding
import com.wameed.vision.core.contracts.memory.ObjectImageReference
import com.wameed.vision.core.contracts.memory.ObjectLocationObservation
import com.wameed.vision.core.contracts.memory.PersonalObject
import com.wameed.vision.core.contracts.memory.Place
import com.wameed.vision.core.contracts.memory.PlaceConnection
import com.wameed.vision.core.contracts.memory.PlaceFingerprint
import com.wameed.vision.core.contracts.memory.PlaceMapVersion
import com.wameed.vision.core.contracts.memory.PlaceRegion
import com.wameed.vision.core.contracts.memory.RegisteredPersonProfile
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.persistence.ConsentRecord
import com.wameed.vision.core.contracts.persistence.ConsentScope
import com.wameed.vision.core.contracts.persistence.ConsentStatus
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.contracts.spatial.ProximityBand
import com.wameed.vision.core.contracts.spatial.RelativeDirection
import com.wameed.vision.core.contracts.voice.SpeechLanguageTag
import java.util.Base64
import kotlin.math.sqrt

/**
 * Pure JVM lossless encoder/decoder for encrypted memory domain records without relying on `org.json`
 * (keeping `:features:memory` 100% pure Kotlin JVM with zero Android SDK dependencies).
 */
internal object MemoryPayloadCodec {

    private const val MIN_NORM_EPSILON = 1e-9

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom <= MIN_NORM_EPSILON) 0f else (dot / denom).toFloat().coerceIn(-1f, 1f)
    }

    fun encodeObject(obj: PersonalObject): String = encodeMap(
        buildMap {
            put("objectId", obj.objectId)
            put("profileId", obj.profileId.value)
            put("primaryLabel", obj.primaryLabel)
            put("categoryLabel", obj.categoryLabel)
            put("createdMs", obj.createdAtWallClockMs.toString())
            put("ocrTokens", obj.ocrTokens.joinToString(",") { b64(it) })
            put("aliases", obj.aliases.joinToString(",") { "${b64(it.alias)}:${it.language.name}" })
            put(
                "attrs",
                obj.attributes.joinToString(",") {
                    "${b64(it.key)}:${b64(it.value)}:${it.confidence.score}"
                },
            )
            put(
                "imgRefs",
                obj.imageReferences.joinToString(",") { ref ->
                    val ts = ref.capturedAtMonotonicMs
                    "${b64(ref.imageRefId)}:${b64(ref.viewAngleTag)}:$ts:${b64(ref.encryptedBlobKey)}"
                },
            )
            put(
                "embs",
                obj.embeddings.joinToString(",") { e ->
                    val vecStr = e.vector.joinToString(";") { it.toString() }
                    "${b64(e.embeddingId)}:${b64(e.modelId)}:${b64(e.viewAngleTag)}:${b64(vecStr)}"
                },
            )
            obj.lastSeenObservation?.let { obs ->
                put("obsId", obs.observationId)
                put("obsDir", obs.relativeDirection.name)
                put("obsProx", obs.proximityBand.name)
                obs.placeId?.let { put("obsPlace", it) }
                put("obsMono", obs.observedAtMonotonicMs.toString())
                put("obsWall", obs.observedAtWallClockMs.toString())
                put("obsFresh", obs.validity.freshness.name)
                put("obsComp", obs.validity.completeness.name)
                obs.validity.validUntilMonotonicMs?.let { put("obsValidUntil", it.toString()) }
            }
        },
    )

    fun decodeObject(raw: String): PersonalObject {
        val m = decodeMap(raw)
        val ocrTokens = splitList(m["ocrTokens"]).map(::unb64).toSet()
        val aliases = splitList(m["aliases"]).map { entry ->
            val p = entry.split(':')
            ObjectAlias(unb64(p[0]), SpeechLanguageTag.valueOf(p[1]))
        }
        val attrs = splitList(m["attrs"]).map { entry ->
            val p = entry.split(':')
            ObjectAttribute(
                key = unb64(p[0]),
                value = unb64(p[1]),
                confidence = DomainConfidence(ConfidenceEvidenceType.OBJECT_RETRIEVAL, p[2].toDouble()),
            )
        }
        val imgRefs = splitList(m["imgRefs"]).map { entry ->
            val p = entry.split(':')
            ObjectImageReference(unb64(p[0]), unb64(p[1]), p[2].toLong(), unb64(p[3]))
        }
        val embs = splitList(m["embs"]).map { entry ->
            val p = entry.split(':')
            val vec = unb64(p[3]).split(';').filter { it.isNotBlank() }.map { it.toFloat() }.toFloatArray()
            ObjectEmbedding(unb64(p[0]), unb64(p[1]), vec, unb64(p[2]))
        }
        val lastSeen = m["obsId"]?.let { obsId ->
            ObjectLocationObservation(
                observationId = obsId,
                relativeDirection = RelativeDirection.valueOf(m.getValue("obsDir")),
                proximityBand = ProximityBand.valueOf(m.getValue("obsProx")),
                placeId = m["obsPlace"],
                observedAtMonotonicMs = m.getValue("obsMono").toLong(),
                observedAtWallClockMs = m.getValue("obsWall").toLong(),
                validity = EvidenceValidity(
                    freshness = Freshness.valueOf(m.getValue("obsFresh")),
                    completeness = EvidenceCompleteness.valueOf(m.getValue("obsComp")),
                    captureTimeMonotonicMs = m.getValue("obsMono").toLong(),
                    validUntilMonotonicMs = m["obsValidUntil"]?.toLong(),
                ),
            )
        }
        return PersonalObject(
            objectId = m.getValue("objectId"),
            profileId = UserProfileId(m.getValue("profileId")),
            primaryLabel = m.getValue("primaryLabel"),
            categoryLabel = m.getValue("categoryLabel"),
            aliases = aliases,
            attributes = attrs,
            imageReferences = imgRefs,
            embeddings = embs,
            lastSeenObservation = lastSeen,
            createdAtWallClockMs = m.getValue("createdMs").toLong(),
            ocrTokens = ocrTokens,
        )
    }

    fun encodePerson(person: RegisteredPersonProfile): String = encodeMap(
        mapOf(
            "personId" to person.personId,
            "profileId" to person.profileId.value,
            "displayName" to person.displayName,
            "consentSubj" to person.consentRecord.subjectId,
            "consentScope" to person.consentRecord.scope.name,
            "consentStatus" to person.consentRecord.status.name,
            "consentWall" to person.consentRecord.updatedAtWallClockMs.toString(),
            "consentMono" to person.consentRecord.updatedAtMonotonicMs.toString(),
            "consentNote" to person.consentRecord.purposeNote,
            "regWall" to person.registeredAtWallClockMs.toString(),
            "embs" to person.faceEmbeddings.joinToString(",") { vec ->
                b64(vec.joinToString(";") { it.toString() })
            },
        ),
    )

    fun decodePerson(raw: String): RegisteredPersonProfile {
        val m = decodeMap(raw)
        val embs = splitList(m["embs"]).map { tok ->
            unb64(tok).split(';').filter { it.isNotBlank() }.map { it.toFloat() }.toFloatArray()
        }
        return RegisteredPersonProfile(
            personId = m.getValue("personId"),
            profileId = UserProfileId(m.getValue("profileId")),
            displayName = m.getValue("displayName"),
            consentRecord = ConsentRecord(
                profileId = UserProfileId(m.getValue("profileId")),
                subjectId = m.getValue("consentSubj"),
                scope = ConsentScope.valueOf(m.getValue("consentScope")),
                status = ConsentStatus.valueOf(m.getValue("consentStatus")),
                updatedAtWallClockMs = m.getValue("consentWall").toLong(),
                updatedAtMonotonicMs = m.getValue("consentMono").toLong(),
                purposeNote = m.getValue("consentNote"),
            ),
            faceEmbeddings = embs,
            registeredAtWallClockMs = m.getValue("regWall").toLong(),
        )
    }

    fun encodePlace(place: Place): String = encodeMap(
        mapOf(
            "placeId" to place.placeId,
            "profileId" to place.profileId.value,
            "name" to place.name,
            "mapId" to place.currentMapVersion.mapVersionId,
            "mapNum" to place.currentMapVersion.versionNumber.toString(),
            "mapWall" to place.currentMapVersion.createdAtWallClockMs.toString(),
            "regions" to place.regions.joinToString(",") { r ->
                val lms = r.landmarks.joinToString("|") { l ->
                    "${b64(l.landmarkId)}~${b64(l.label)}~${l.categoryHint.name}"
                }
                "${b64(r.regionId)}:${b64(r.name)}:${b64(lms)}"
            },
            "conns" to place.connections.joinToString(",") { c ->
                "${b64(c.fromRegionId)}:${b64(c.toRegionId)}:${b64(c.transitionHint)}"
            },
            "fps" to place.fingerprints.joinToString(",") { f ->
                val vec = f.visualDescriptor.joinToString(";") { it.toString() }
                "${b64(f.fingerprintId)}:${b64(vec)}:${b64(f.lightingConditionTag)}"
            },
            "anchors" to place.anchors.joinToString(",") { a ->
                "${b64(a.anchorId)}:${b64(a.regionId)}:${b64(a.poseHint)}"
            },
        ),
    )

    fun decodePlace(raw: String): Place {
        val m = decodeMap(raw)
        val regions = splitList(m["regions"]).map { entry ->
            val p = entry.split(':')
            val lms = unb64(p[2]).split('|').filter { it.isNotBlank() }.map { l ->
                val lp = l.split('~')
                Landmark(unb64(lp[0]), unb64(lp[1]), HazardCategoryHint.valueOf(lp[2]))
            }
            PlaceRegion(unb64(p[0]), unb64(p[1]), lms)
        }
        val conns = splitList(m["conns"]).map { entry ->
            val p = entry.split(':')
            PlaceConnection(unb64(p[0]), unb64(p[1]), unb64(p[2]))
        }
        val fps = splitList(m["fps"]).map { entry ->
            val p = entry.split(':')
            val vec = unb64(p[1]).split(';').filter { it.isNotBlank() }.map { it.toFloat() }.toFloatArray()
            PlaceFingerprint(unb64(p[0]), vec, null, unb64(p[2]))
        }
        val anchors = splitList(m["anchors"]).map { entry ->
            val p = entry.split(':')
            NavigationAnchor(unb64(p[0]), unb64(p[1]), unb64(p[2]))
        }
        return Place(
            placeId = m.getValue("placeId"),
            profileId = UserProfileId(m.getValue("profileId")),
            name = m.getValue("name"),
            regions = regions,
            connections = conns,
            fingerprints = fps,
            anchors = anchors,
            currentMapVersion = PlaceMapVersion(
                m.getValue("mapId"),
                m.getValue("mapNum").toInt(),
                m.getValue("mapWall").toLong(),
            ),
        )
    }

    private fun encodeMap(map: Map<String, String>): String =
        map.entries.joinToString("\n") { (k, v) -> "${b64(k)}=${b64(v)}" }

    private fun decodeMap(raw: String): Map<String, String> =
        raw.lineSequence()
            .filter { it.contains('=') }
            .associate { line ->
                val idx = line.indexOf('=')
                unb64(line.substring(0, idx)) to unb64(line.substring(idx + 1))
            }

    private fun splitList(raw: String?): List<String> =
        raw?.split(',')?.filter { it.isNotBlank() }.orEmpty()

    private fun b64(s: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.UTF_8))

    private fun unb64(s: String): String =
        String(Base64.getUrlDecoder().decode(s), Charsets.UTF_8)
}
