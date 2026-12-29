package app.hononeko.miru.http

import arrow.core.Either
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Tri-state wrapper for JSON PATCH/PUT request fields that must distinguish omitted keys from
 * explicit JSON `null` under `MiruJson` (`explicitNulls = false`).
 *
 * Always declare the enclosing DTO property as **non-nullable** with default [Absent] (e.g.
 * `val displayName: PatchField<String?> = PatchField.Absent`) so `kotlinx.serialization` leaves
 * omitted keys as [Absent] and invokes [PatchFieldSerializer] when the key is present (including
 * explicit `null`).
 */
@Serializable(with = PatchFieldSerializer::class)
sealed interface PatchField<out T> {
    data object Absent : PatchField<Nothing>

    data class Present<T>(
        val value: T,
    ) : PatchField<T>

    data class Invalid(
        val reason: String,
    ) : PatchField<Nothing>
}

class PatchFieldSerializer<T>(
    private val valueSerializer: KSerializer<T>,
) : KSerializer<PatchField<T>> {
    override val descriptor: SerialDescriptor = valueSerializer.descriptor

    @OptIn(ExperimentalSerializationApi::class)
    override fun deserialize(decoder: Decoder): PatchField<T> {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            if (element is JsonNull) {
                return if (valueSerializer.descriptor.isNullable) {
                    @Suppress("UNCHECKED_CAST")
                    PatchField.Present(null as T)
                } else {
                    PatchField.Invalid("must not be null")
                }
            }
            if (!matchesExpectedJsonKind(element, valueSerializer.descriptor)) {
                return PatchField.Invalid(expectedTypeMessage(valueSerializer.descriptor))
            }
            return Either
                .catch { decoder.json.decodeFromJsonElement(valueSerializer, element) }
                .fold(
                    ifLeft = { PatchField.Invalid(expectedTypeMessage(valueSerializer.descriptor)) },
                    ifRight = { PatchField.Present(it) },
                )
        }

        return PatchField.Present(valueSerializer.deserialize(decoder))
    }

    override fun serialize(
        encoder: Encoder,
        value: PatchField<T>,
    ) {
        when (value) {
            PatchField.Absent ->
                throw SerializationException("PatchField.Absent cannot be serialized; omit absent fields or set encodeDefaults = false")
            is PatchField.Invalid ->
                throw SerializationException("PatchField.Invalid cannot be serialized: ${value.reason}")
            is PatchField.Present -> valueSerializer.serialize(encoder, value.value)
        }
    }
}

@OptIn(ExperimentalSerializationApi::class)
private fun matchesExpectedJsonKind(
    element: kotlinx.serialization.json.JsonElement,
    descriptor: SerialDescriptor,
): Boolean =
    when (descriptor.kind) {
        PrimitiveKind.STRING, SerialKind.ENUM -> element is JsonPrimitive && element.isString
        PrimitiveKind.BOOLEAN -> element is JsonPrimitive && !element.isString && element.booleanOrNull != null
        PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG ->
            element is JsonPrimitive && !element.isString && element.longOrNull != null
        PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE ->
            element is JsonPrimitive && !element.isString && element.doubleOrNull != null
        StructureKind.LIST -> element is JsonArray
        StructureKind.CLASS, StructureKind.OBJECT, StructureKind.MAP -> element is JsonObject
        else -> true
    }

@OptIn(ExperimentalSerializationApi::class)
private fun expectedTypeMessage(descriptor: SerialDescriptor): String {
    val base =
        when (descriptor.kind) {
            PrimitiveKind.STRING, SerialKind.ENUM -> "a string"
            PrimitiveKind.BOOLEAN -> "a boolean"
            PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG -> "an integer"
            PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> "a number"
            StructureKind.LIST -> "an array"
            StructureKind.CLASS, StructureKind.OBJECT, StructureKind.MAP -> "an object"
            else -> "a valid value"
        }
    return if (descriptor.isNullable) "must be $base or null" else "must be $base"
}
