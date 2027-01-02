package app.hononeko.miru.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class IssueTrackerMessageSanitizerTest :
    FunSpec({
        test("extracts reporter text from Silo composeTrackerMessage with version and reporter lines") {
            val composed =
                """
                test 2

                Video issue: Doctor Who (2005) (2005) S04E07 "The Doctor's Daughter" (TVDB numbering)
                Version: 1080p · H264
                Reported by vehkiya via Silo.
                Silo issue 01MB9YFW670Z09PW626920VHGQ
                """.trimIndent()

            extractTrackerReporterDescription(composed) shouldBe "test 2"
        }

        test("extracts multi-paragraph reporter text when At and Playback lines are present") {
            val composed =
                """
                Audio drops around 10 minutes in.

                Happens on Apple TV too.

                Audio issue: Inception (2010)
                Version: 4K · HEVC
                At: 10:15
                Playback: Direct Play on Silo Web 0.0.1
                Reported by Alex via Silo.
                Silo issue iss-42
                """.trimIndent()

            extractTrackerReporterDescription(composed) shouldBe
                """
                Audio drops around 10 minutes in.

                Happens on Apple TV too.
                """.trimIndent()
        }

        test("returns empty string when Silo message contains only generated metadata") {
            val composed =
                """
                Subtitle issue: Dune (2021)
                Version: 1080p · H264
                Reported via Silo.
                Silo issue iss-empty
                """.trimIndent()

            extractTrackerReporterDescription(composed) shouldBe ""
        }

        test("strips metadata block when plugin truncated inside metadata tail") {
            val truncated =
                """
                Subtitles are delayed by 2 seconds.

                Subtitle issue: Dune (2021)
                Version: 4K · HEVC
                Playback: Transcode on Silo Web…
                Silo issue iss-trunc-meta
                """.trimIndent()

            extractTrackerReporterDescription(truncated) shouldBe "Subtitles are delayed by 2 seconds."
        }

        test("strips trailing Silo issue marker when plugin truncated inside a long description") {
            val truncated = "Very long reporter description that exceeded two thousand units…\nSilo issue iss-trunc-body"

            extractTrackerReporterDescription(truncated) shouldBe
                "Very long reporter description that exceeded two thousand units…"
        }

        test("preserves plain non-Silo messages and user lines starting with Issue:") {
            extractTrackerReporterDescription("Audio cuts out at 14:22") shouldBe "Audio cuts out at 14:22"

            val withUserPrefix =
                """
                Issue: audio crackles during intro

                Audio issue: Severance (2022) S01E01
                Reported by Alice via Silo.
                Silo issue iss-prefix
                """.trimIndent()
            extractTrackerReporterDescription(withUserPrefix) shouldBe "Issue: audio crackles during intro"
        }
    })
