package io.yuanbao.memory.longterm.room

import io.yuanbao.memory.api.Episode
import io.yuanbao.memory.api.Fact
import io.yuanbao.memory.api.FactKind
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.Role
import org.json.JSONArray
import org.json.JSONObject

private fun List<String>.toJson(): String = JSONArray().apply { forEach { put(it) } }.toString()

private fun String.toStringList(): List<String> = try {
    JSONArray(this).let { arr -> (0 until arr.length()).map { arr.getString(it) } }
} catch (e: Exception) {
    emptyList()
}

private fun Map<String, String>.toJsonObject(): String = JSONObject().apply {
    forEach { (k, v) -> put(k, v) }
}.toString()

private fun String.toStringMap(): Map<String, String> = try {
    JSONObject(this).let { obj ->
        obj.keys().asSequence().associateWith { obj.optString(it) }
    }
} catch (e: Exception) {
    emptyMap()
}

fun Interaction.toEntity(): InteractionEntity = InteractionEntity(
    id = id,
    scope = scope.namespace,
    appName = scope.appName,
    userId = scope.userId,
    sessionId = sessionId,
    role = role.name,
    text = text,
    timestampMillis = timestampMillis,
    tokenEstimate = tokenEstimate,
    metadataJson = metadata.toJsonObject()
)

fun InteractionEntity.toModel(): Interaction = Interaction(
    id = id,
    scope = MemoryScope(appName, userId),
    sessionId = sessionId,
    role = runCatching { Role.valueOf(role) }.getOrDefault(Role.AGENT),
    text = text,
    timestampMillis = timestampMillis,
    metadata = metadataJson.toStringMap(),
    tokenEstimate = tokenEstimate
)

fun Fact.toEntity(): FactEntity = FactEntity(
    id = id,
    scope = scope.namespace,
    appName = scope.appName,
    userId = scope.userId,
    key = key,
    statement = statement,
    kind = kind.name,
    confidence = confidence,
    salience = salience,
    createdAtMillis = createdAtMillis,
    updatedAtMillis = updatedAtMillis,
    lastAccessedAtMillis = lastAccessedAtMillis,
    accessCount = accessCount,
    evidenceJson = evidenceIds.toJson(),
    revision = revision,
    supersededBy = supersededBy,
    embeddingSignature = embeddingSignature
)

fun FactEntity.toModel(): Fact = Fact(
    id = id,
    scope = MemoryScope(appName, userId),
    key = key,
    statement = statement,
    kind = runCatching { FactKind.valueOf(kind) }.getOrDefault(FactKind.ENTITY),
    confidence = confidence,
    salience = salience,
    createdAtMillis = createdAtMillis,
    updatedAtMillis = updatedAtMillis,
    lastAccessedAtMillis = lastAccessedAtMillis,
    accessCount = accessCount,
    evidenceIds = evidenceJson.toStringList(),
    revision = revision,
    supersededBy = supersededBy,
    embeddingSignature = embeddingSignature
)

fun Episode.toEntity(): EpisodeEntity = EpisodeEntity(
    id = id,
    scope = scope.namespace,
    appName = scope.appName,
    userId = scope.userId,
    sessionId = sessionId,
    summary = summary,
    createdAtMillis = createdAtMillis,
    interactionIdsJson = interactionIds.toJson(),
    factIdsJson = factIds.toJson()
)

fun EpisodeEntity.toModel(): Episode = Episode(
    id = id,
    scope = MemoryScope(appName, userId),
    sessionId = sessionId,
    summary = summary,
    createdAtMillis = createdAtMillis,
    interactionIds = interactionIdsJson.toStringList(),
    factIds = factIdsJson.toStringList()
)
