package app.hononeko.miru.http

import app.hononeko.miru.domain.MiruJson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
private data class PatchSampleDto(
    val nullableText: PatchField<String?> = PatchField.Absent,
    val requiredText: PatchField<String> = PatchField.Absent,
    val flag: PatchField<Boolean> = PatchField.Absent,
    val nullableInt: PatchField<Int?> = PatchField.Absent,
    val ratio: PatchField<Double?> = PatchField.Absent,
    val tags: PatchField<List<String>?> = PatchField.Absent,
)

class PatchFieldTest :
    FunSpec({
        test("distinguishes Absent, Present(null), Present(value), and Invalid under MiruJson explicitNulls = false") {
            val empty = MiruJson.decodeFromString<PatchSampleDto>("{}")
            empty.nullableText shouldBe PatchField.Absent
            empty.requiredText shouldBe PatchField.Absent
            empty.flag shouldBe PatchField.Absent
            empty.nullableInt shouldBe PatchField.Absent

            val nulls =
                MiruJson.decodeFromString<PatchSampleDto>(
                    """{"nullableText":null,"requiredText":null,"flag":null,"nullableInt":null}""",
                )
            nulls.nullableText shouldBe PatchField.Present(null)
            nulls.requiredText shouldBe PatchField.Invalid("must not be null")
            nulls.flag shouldBe PatchField.Invalid("must not be null")
            nulls.nullableInt shouldBe PatchField.Present(null)

            val values =
                MiruJson.decodeFromString<PatchSampleDto>(
                    """{"nullableText":"ok","requiredText":"slug","flag":true,"nullableInt":42,"ratio":1.5,"tags":["a","b"]}""",
                )
            values.nullableText shouldBe PatchField.Present("ok")
            values.requiredText shouldBe PatchField.Present("slug")
            values.flag shouldBe PatchField.Present(true)
            values.nullableInt shouldBe PatchField.Present(42)
            values.ratio shouldBe PatchField.Present(1.5)
            values.tags shouldBe PatchField.Present(listOf("a", "b"))

            val literalNullString = MiruJson.decodeFromString<PatchSampleDto>("""{"nullableText":"null"}""")
            literalNullString.nullableText shouldBe PatchField.Present("null")
        }

        test("rejects mismatched JSON types as PatchField.Invalid without throwing") {
            val wrong =
                MiruJson.decodeFromString<PatchSampleDto>(
                    """{"nullableText":42,"requiredText":["x"],"flag":"true","nullableInt":"10","ratio":"1.5","tags":"not-array"}""",
                )
            wrong.nullableText.shouldBeInstanceOf<PatchField.Invalid>().reason shouldBe "must be a string or null"
            wrong.requiredText.shouldBeInstanceOf<PatchField.Invalid>().reason shouldBe "must be a string"
            wrong.flag.shouldBeInstanceOf<PatchField.Invalid>().reason shouldBe "must be a boolean"
            wrong.nullableInt.shouldBeInstanceOf<PatchField.Invalid>().reason shouldBe "must be an integer or null"
            wrong.ratio.shouldBeInstanceOf<PatchField.Invalid>().reason shouldBe "must be a number or null"
            wrong.tags.shouldBeInstanceOf<PatchField.Invalid>().reason shouldBe "must be an array or null"

            val overflow = MiruJson.decodeFromString<PatchSampleDto>("""{"nullableInt":999999999999999}""")
            overflow.nullableInt.shouldBeInstanceOf<PatchField.Invalid>().reason shouldBe "must be an integer or null"
        }

        test("exposes inner value descriptor nullability and rejects encoding Absent or Invalid directly") {
            val descriptor = PatchSampleDto.serializer().descriptor
            descriptor.getElementDescriptor(0).isNullable shouldBe true
            descriptor.getElementDescriptor(1).isNullable shouldBe false
            descriptor.getElementDescriptor(2).isNullable shouldBe false
            descriptor.getElementDescriptor(3).isNullable shouldBe true

            val sparseJson = Json { encodeDefaults = false }
            sparseJson.encodeToString(PatchSampleDto(requiredText = PatchField.Present("home"))) shouldBe """{"requiredText":"home"}"""

            shouldThrow<SerializationException> {
                MiruJson.encodeToString(PatchSampleDto(requiredText = PatchField.Absent))
            }
            shouldThrow<SerializationException> {
                MiruJson.encodeToString(PatchSampleDto(requiredText = PatchField.Invalid("bad")))
            }
        }
    })
