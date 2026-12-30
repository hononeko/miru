package app.hononeko.miru.importer.jellystat

import app.hononeko.miru.importer.port.MAX_JELLYSTAT_IMPORT_WARNINGS
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Locale

internal const val MAX_JELLYSTAT_USERS = 10_000
internal const val MAX_JELLYSTAT_METADATA_ENTRIES = 500_000
internal const val MAX_JELLYSTAT_FIELD_LENGTH = 4_096

internal val JELLYSTAT_JSON =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

internal fun normalizeJellyfinId(raw: String?): String? =
    raw
        ?.trim()
        ?.replace("-", "")
        ?.lowercase(Locale.ROOT)
        ?.takeIf { it.isNotEmpty() }

internal fun boundJellystatField(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (trimmed.length > MAX_JELLYSTAT_FIELD_LENGTH) {
        trimmed.substring(0, MAX_JELLYSTAT_FIELD_LENGTH)
    } else {
        trimmed
    }
}

internal fun MutableList<String>.addJellystatWarning(message: String) {
    if (size < MAX_JELLYSTAT_IMPORT_WARNINGS) {
        add(message)
    }
}

internal data class JellystatUserMeta(
    val id: String,
    val name: String,
    val isAdmin: Boolean,
)

internal data class JellystatItemMeta(
    val id: String,
    val name: String,
    val type: String?,
    val productionYear: Int?,
    val runTimeTicks: Long?,
    val parentId: String?,
)

internal data class JellystatSeasonMeta(
    val id: String,
    val seriesId: String?,
    val name: String?,
    val indexNumber: Int?,
)

internal data class JellystatEpisodeMeta(
    val compositeId: String,
    val episodeId: String,
    val seriesId: String?,
    val seasonId: String?,
    val name: String?,
    val indexNumber: Int?,
    val parentIndexNumber: Int?,
    val runTimeTicks: Long?,
)

internal class JellystatMetadataIndex(
    val usersById: Map<String, JellystatUserMeta> = emptyMap(),
    val itemsById: Map<String, JellystatItemMeta> = emptyMap(),
    val seasonsById: Map<String, JellystatSeasonMeta> = emptyMap(),
    val episodesByEpisodeId: Map<String, JellystatEpisodeMeta> = emptyMap(),
    val episodesByCompositeId: Map<String, JellystatEpisodeMeta> = emptyMap(),
    val seenSourceServerIds: Set<String> = emptySet(),
)

internal fun JsonObject.stringOrNull(key: String): String? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    return boundJellystatField(primitive.content)
}

internal fun JsonObject.longOrNull(key: String): Long? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    primitive.longOrNull?.let { return it }
    val text = primitive.content.trim().takeIf { it.isNotEmpty() } ?: return null
    text.toLongOrNull()?.let { return it }
    return text.toDoubleOrNull()?.takeIf { it.isFinite() }?.toLong()
}

internal fun JsonObject.intOrNull(key: String): Int? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    primitive.intOrNull?.let { return it }
    val text = primitive.content.trim().takeIf { it.isNotEmpty() } ?: return null
    text.toIntOrNull()?.let { return it }
    return text.toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()
}

internal fun JsonObject.booleanOrNull(key: String): Boolean? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    primitive.booleanOrNull?.let { return it }
    return when (primitive.content.trim().lowercase(Locale.ROOT)) {
        "true", "1", "yes" -> true
        "false", "0", "no" -> false
        else -> null
    }
}

internal fun JsonObject.jsonObjectOrNull(key: String): JsonObject? =
    when (val element: JsonElement? = this[key]) {
        null, is JsonNull -> null
        is JsonObject -> element
        is JsonPrimitive -> {
            if (!element.isString) return null
            val raw = element.content.trim().takeIf { it.startsWith('{') } ?: return null
            arrow.core.Either
                .catch { JELLYSTAT_JSON.parseToJsonElement(raw) as? JsonObject }
                .getOrNull()
        }
        else -> null
    }

internal fun JsonObject.jsonArrayOrNull(key: String): JsonArray? =
    when (val element: JsonElement? = this[key]) {
        null, is JsonNull -> null
        is JsonArray -> element
        is JsonPrimitive -> {
            if (!element.isString) return null
            val raw = element.content.trim().takeIf { it.startsWith('[') } ?: return null
            arrow.core.Either
                .catch { JELLYSTAT_JSON.parseToJsonElement(raw) as? JsonArray }
                .getOrNull()
        }
        else -> null
    }
