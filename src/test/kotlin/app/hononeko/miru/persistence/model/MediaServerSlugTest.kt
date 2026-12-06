package app.hononeko.miru.persistence.model

import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe

class MediaServerSlugTest :
    FunSpec({
        test("validate accepts canonical slugs, trims whitespace, and lowercases ASCII letters") {
            MediaServerSlug.validate("a").shouldBeRight() shouldBe "a"
            MediaServerSlug.validate("1").shouldBeRight() shouldBe "1"
            MediaServerSlug.validate("plex").shouldBeRight() shouldBe "plex"
            MediaServerSlug.validate("plex-main").shouldBeRight() shouldBe "plex-main"
            MediaServerSlug.validate("  Home-Jellyfin-4K  ").shouldBeRight() shouldBe "home-jellyfin-4k"

            val maxLenSlug = "a".repeat(MediaServerSlug.MAX_LENGTH)
            MediaServerSlug.validate(maxLenSlug).shouldBeRight() shouldBe maxLenSlug
        }

        test("validate rejects null, blank, invalid characters, edge hyphens, control characters, and overlong slugs") {
            val invalidInputs =
                listOf(
                    null,
                    "",
                    "   ",
                    "-plex",
                    "plex-",
                    "-",
                    "my plex",
                    "plex_main",
                    "plex.main",
                    "plex/main",
                    "café",
                    "日本語",
                    "plex\nmain",
                    "plex\u0000",
                    "a".repeat(MediaServerSlug.MAX_LENGTH + 1),
                )

            for (raw in invalidInputs) {
                val err = MediaServerSlug.validate(raw).shouldBeLeft()
                err.fieldErrors shouldContainKey MediaServerSlug.FIELD_NAME
            }
        }

        test("validate rejects all reserved path segments case-insensitively") {
            for (reserved in MediaServerSlug.RESERVED_SLUGS) {
                val lowerErr = MediaServerSlug.validate(reserved).shouldBeLeft()
                lowerErr.fieldErrors shouldContainKey MediaServerSlug.FIELD_NAME

                val upperErr = MediaServerSlug.validate("  ${reserved.uppercase()}  ").shouldBeLeft()
                upperErr.fieldErrors shouldContainKey MediaServerSlug.FIELD_NAME
            }
        }

        test("baseSlug normalizes names, handles non-ASCII and reserved fallbacks, and enforces max length") {
            MediaServerSlug.baseSlug("  Home Plex!! (4K)  ", "PLEX") shouldBe "home-plex-4k"
            MediaServerSlug.baseSlug("Café Plex", "PLEX") shouldBe "caf-plex"
            MediaServerSlug.baseSlug("日本語サーバー", "PLEX") shouldBe "plex"
            MediaServerSlug.baseSlug("🎬🍿", "JELLYFIN") shouldBe "jellyfin"
            MediaServerSlug.baseSlug("   ---   ", "   ") shouldBe "server"
            MediaServerSlug.baseSlug(null, null) shouldBe "server"
            MediaServerSlug.baseSlug("Admin", "PLEX") shouldBe "admin-server"
            MediaServerSlug.baseSlug("Default", "JELLYFIN") shouldBe "default-server"
            MediaServerSlug.baseSlug("Tautulli", "PLEX") shouldBe "tautulli-server"

            val overlongWithTrailingDash = "a".repeat(62) + "-extra"
            MediaServerSlug.baseSlug(overlongWithTrailingDash, "PLEX") shouldBe "a".repeat(62)

            val overlongPlain = "x".repeat(80)
            MediaServerSlug.baseSlug(overlongPlain, "PLEX") shouldBe "x".repeat(MediaServerSlug.MAX_LENGTH)
        }

        test("generateUnique appends deterministic numeric suffixes and skips pre-existing colliding suffixes") {
            MediaServerSlug.generateUnique("Home Plex", "PLEX", emptySet()) shouldBe "home-plex"
            MediaServerSlug.generateUnique("Home Plex", "PLEX", setOf("home-plex")) shouldBe "home-plex-2"
            MediaServerSlug.generateUnique("Home Plex", "PLEX", setOf("home-plex", "home-plex-2")) shouldBe "home-plex-3"

            val maxBase = "a".repeat(MediaServerSlug.MAX_LENGTH)
            val collided = MediaServerSlug.generateUnique(maxBase, "PLEX", setOf(maxBase))
            collided shouldBe "${"a".repeat(61)}-2"
            collided.length shouldBe MediaServerSlug.MAX_LENGTH
            MediaServerSlug.validate(collided).shouldBeRight() shouldBe collided

            val dashedAtBoundary = "a".repeat(60) + "-xy"
            val collidedDashed = MediaServerSlug.generateUnique(dashedAtBoundary, "PLEX", setOf(dashedAtBoundary))
            collidedDashed shouldBe "${"a".repeat(60)}-2"
            MediaServerSlug.validate(collidedDashed).shouldBeRight() shouldBe collidedDashed
        }
    })
