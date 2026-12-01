package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Instant
import java.time.ZoneId

class MetadataDetectorsTest :
    FunSpec({
        fun moviePlay(
            ratingKey: String,
            title: String,
            year: Int = 2020,
            isoStopped: String = "2025-05-01T20:00:00Z",
            serverId: String = "srv-1",
            isWatched: Boolean = true,
            watchedDurationSec: Int = 7_000,
        ): PersonalPatternPlayRow {
            val stopped = Instant.parse(isoStopped).toEpochMilli()
            return PersonalPatternPlayRow(
                serverId = serverId,
                ratingKey = ratingKey,
                mediaType = "movie",
                title = title,
                parentTitle = null,
                grandparentTitle = null,
                parentIndex = null,
                mediaIndex = null,
                year = year,
                thumbPath = "/thumb/$ratingKey",
                durationMs = 7_200_000L,
                watchedDurationSec = watchedDurationSec,
                pausedDurationSec = 0,
                completionPercent = if (isWatched) 97.0 else 20.0,
                isWatched = isWatched,
                bandwidthKbps = 12_000,
                startedAtMs = stopped - 7_200_000L,
                stoppedAtMs = stopped,
            )
        }

        fun episodePlay(
            ratingKey: String,
            showTitle: String,
            grandparentRatingKey: String?,
            isoStopped: String = "2025-05-02T20:00:00Z",
            serverId: String = "srv-1",
        ): PersonalPatternPlayRow {
            val stopped = Instant.parse(isoStopped).toEpochMilli()
            return PersonalPatternPlayRow(
                serverId = serverId,
                ratingKey = ratingKey,
                mediaType = "episode",
                title = "Episode 1",
                parentTitle = "Season 1",
                grandparentTitle = showTitle,
                parentIndex = 1,
                mediaIndex = 1,
                year = 2024,
                thumbPath = "/thumb/$ratingKey",
                durationMs = 3_000_000L,
                watchedDurationSec = 2_900,
                pausedDurationSec = 0,
                completionPercent = 96.0,
                isWatched = true,
                bandwidthKbps = 8_000,
                startedAtMs = stopped - 3_000_000L,
                stoppedAtMs = stopped,
                grandparentRatingKey = grandparentRatingKey,
            )
        }

        test("DirectorObsessionDetector requires >= 3 distinct completed movies and ignores incomplete plays") {
            val playsTwo =
                listOf(
                    moviePlay("m1", "Dune", 2021, "2025-01-10T20:00:00Z"),
                    moviePlay("m2", "Arrival", 2016, "2025-02-10T20:00:00Z"),
                    moviePlay("m3", "Blade Runner 2049", 2017, "2025-03-10T20:00:00Z", isWatched = false, watchedDurationSec = 600),
                )
            val meta =
                mapOf(
                    MediaItemKey("srv-1", "m1") to EnrichedMediaMetadata(directors = listOf("Denis Villeneuve")),
                    MediaItemKey("srv-1", "m2") to EnrichedMediaMetadata(directors = listOf("Denis Villeneuve")),
                    MediaItemKey("srv-1", "m3") to EnrichedMediaMetadata(directors = listOf("Denis Villeneuve")),
                    MediaItemKey("srv-1", "m4") to EnrichedMediaMetadata(directors = listOf("Denis Villeneuve")),
                )

            DirectorObsessionDetector
                .detect(WrappedPatternContext(year = 2025, timeZone = ZoneId.of("UTC"), plays = playsTwo, enrichedMetadata = meta))
                .shouldBeEmpty()

            val playsThree =
                listOf(
                    moviePlay("m1", "Dune", 2021, "2025-01-10T20:00:00Z"),
                    moviePlay("m2", "Arrival", 2016, "2025-02-10T20:00:00Z"),
                    moviePlay("m4", "Sicario", 2015, "2025-03-10T20:00:00Z"),
                )
            val cards =
                DirectorObsessionDetector.detect(
                    WrappedPatternContext(year = 2025, timeZone = ZoneId.of("UTC"), plays = playsThree, enrichedMetadata = meta),
                )
            cards shouldHaveSize 1
            val card = cards.single()
            card.kind shouldBe "director_obsession"
            card.family shouldBe PatternFamily.LIBRARY_ERA
            card.headline shouldBe "Director Spotlight: Denis Villeneuve"
            card.metricLabel shouldBe "3 films"
            card.subtitle shouldContain "Denis Villeneuve"
            card.mediaRef.shouldNotBeNull().ratingKey shouldBe "m2"
        }

        test("SignatureGenreDetector fires on >= 5 completed titles across movies and shows using grandparent metadata") {
            val plays =
                listOf(
                    moviePlay("m1", "Dune", 2021, "2025-01-01T20:00:00Z"),
                    moviePlay("m2", "Arrival", 2016, "2025-01-02T20:00:00Z"),
                    moviePlay("m3", "Interstellar", 2014, "2025-01-03T20:00:00Z"),
                    episodePlay("ep1", "Severance", grandparentRatingKey = "show-sev", isoStopped = "2025-01-04T20:00:00Z"),
                    episodePlay("ep2", "Dark", grandparentRatingKey = null, isoStopped = "2025-01-05T20:00:00Z"),
                )
            val meta =
                mapOf(
                    MediaItemKey("srv-1", "m1") to EnrichedMediaMetadata(genres = listOf("Sci-Fi", "Drama")),
                    MediaItemKey("srv-1", "m2") to EnrichedMediaMetadata(genres = listOf("Sci-Fi")),
                    MediaItemKey("srv-1", "m3") to EnrichedMediaMetadata(genres = listOf("Sci-Fi")),
                    MediaItemKey("srv-1", "show-sev") to EnrichedMediaMetadata(genres = listOf("Sci-Fi", "Thriller")),
                    MediaItemKey("srv-1", "ep2") to EnrichedMediaMetadata(genres = listOf("Sci-Fi")),
                )

            // Only 4 titles -> below threshold
            SignatureGenreDetector
                .detect(WrappedPatternContext(year = 2025, timeZone = ZoneId.of("UTC"), plays = plays.take(4), enrichedMetadata = meta))
                .shouldBeEmpty()

            val cards =
                SignatureGenreDetector.detect(
                    WrappedPatternContext(year = 2025, timeZone = ZoneId.of("UTC"), plays = plays, enrichedMetadata = meta),
                )
            cards shouldHaveSize 1
            val card = cards.single()
            card.kind shouldBe "signature_genre"
            card.family shouldBe PatternFamily.LIBRARY_ERA
            card.headline shouldBe "Signature Genre: Sci-Fi"
            card.metricLabel shouldBe "Sci-Fi • 5 titles"
            card.subtitle shouldContain "5 of your 5 genre-tagged titles were Sci-Fi (100%)"
        }

        test("SignatureGenreDetector upgrades to genre_shift when prior-year dominant genre differs significantly") {
            val currentPlays =
                (1..5).map { idx ->
                    moviePlay("c$idx", "SciFi $idx", 2020 + idx, "2025-02-0${idx}T20:00:00Z")
                }
            val priorPlays =
                (1..5).map { idx ->
                    PriorMediaPlayRow(
                        mediaType = "movie",
                        title = "Comedy $idx",
                        grandparentTitle = null,
                        year = 2015 + idx,
                        parentIndex = null,
                        mediaIndex = null,
                        durationMs = 6_000_000L,
                        watchedDurationSec = 5_900,
                        isWatched = true,
                        stoppedAtMs = Instant.parse("2024-03-0${idx}T20:00:00Z").toEpochMilli(),
                        serverId = "srv-1",
                        ratingKey = "p$idx",
                    )
                }
            val meta =
                buildMap {
                    (1..5).forEach { idx ->
                        put(MediaItemKey("srv-1", "c$idx"), EnrichedMediaMetadata(genres = listOf("Sci-Fi")))
                        put(MediaItemKey("srv-1", "p$idx"), EnrichedMediaMetadata(genres = listOf("Comedy")))
                    }
                }

            val cards =
                SignatureGenreDetector.detect(
                    WrappedPatternContext(
                        year = 2025,
                        timeZone = ZoneId.of("UTC"),
                        plays = currentPlays,
                        priorPlays = priorPlays,
                        enrichedMetadata = meta,
                    ),
                )
            cards shouldHaveSize 1
            val card = cards.single()
            card.kind shouldBe "genre_shift"
            card.family shouldBe PatternFamily.MULTI_YEAR
            card.headline shouldBe "Genre Shift: Sci-Fi"
            card.metricLabel shouldBe "Comedy → Sci-Fi"
            card.subtitle shouldContain "Shifted from Comedy in prior years to Sci-Fi"
        }

        test("FrequentFaceDetector requires >= 4 distinct completed movies featuring the same cast member") {
            val plays =
                (1..4).map { idx ->
                    moviePlay("a$idx", "Film $idx", 2018 + idx, "2025-04-0${idx}T20:00:00Z")
                }
            val meta =
                (1..4).associate { idx ->
                    MediaItemKey("srv-1", "a$idx") to EnrichedMediaMetadata(cast = listOf("Timothée Chalamet", "Other Actor $idx"))
                }

            FrequentFaceDetector
                .detect(WrappedPatternContext(year = 2025, timeZone = ZoneId.of("UTC"), plays = plays.take(3), enrichedMetadata = meta))
                .shouldBeEmpty()

            val cards =
                FrequentFaceDetector.detect(
                    WrappedPatternContext(year = 2025, timeZone = ZoneId.of("UTC"), plays = plays, enrichedMetadata = meta),
                )
            cards shouldHaveSize 1
            val card = cards.single()
            card.kind shouldBe "frequent_face"
            card.family shouldBe PatternFamily.LIBRARY_ERA
            card.headline shouldBe "Frequent Face: Timothée Chalamet"
            card.metricLabel shouldBe "4 movies"
        }

        test("StudioAffinityDetector requires >= 4 distinct completed titles from the same studio") {
            val plays =
                listOf(
                    moviePlay("s1", "Moonlight", 2016, "2025-06-01T20:00:00Z"),
                    moviePlay("s2", "Past Lives", 2023, "2025-06-02T20:00:00Z"),
                    moviePlay("s3", "Hereditary", 2018, "2025-06-03T20:00:00Z"),
                    episodePlay("ep-beef", "Beef", grandparentRatingKey = "show-beef", isoStopped = "2025-06-04T20:00:00Z"),
                )
            val meta =
                mapOf(
                    MediaItemKey("srv-1", "s1") to EnrichedMediaMetadata(studio = "A24"),
                    MediaItemKey("srv-1", "s2") to EnrichedMediaMetadata(studio = "A24"),
                    MediaItemKey("srv-1", "s3") to EnrichedMediaMetadata(studio = "A24"),
                    MediaItemKey("srv-1", "show-beef") to EnrichedMediaMetadata(studio = "A24"),
                )

            StudioAffinityDetector
                .detect(WrappedPatternContext(year = 2025, timeZone = ZoneId.of("UTC"), plays = plays.take(3), enrichedMetadata = meta))
                .shouldBeEmpty()

            val cards =
                StudioAffinityDetector.detect(
                    WrappedPatternContext(year = 2025, timeZone = ZoneId.of("UTC"), plays = plays, enrichedMetadata = meta),
                )
            cards shouldHaveSize 1
            val card = cards.single()
            card.kind shouldBe "studio_affinity"
            card.family shouldBe PatternFamily.LIBRARY_ERA
            card.headline shouldBe "Studio Affinity: A24"
            card.metricLabel shouldBe "4 titles"
        }

        test("WrappedPatternEngine includes registered metadata detectors and bumps CURRENT_DETECTOR_VERSION to 2") {
            CURRENT_DETECTOR_VERSION shouldBe 2
            val plays =
                (1..4).map { idx ->
                    moviePlay("e$idx", "Villeneuve Film $idx", 2015 + idx, "2025-07-0${idx}T20:00:00Z")
                }
            val meta =
                (1..4).associate { idx ->
                    MediaItemKey("srv-1", "e$idx") to
                        EnrichedMediaMetadata(
                            directors = listOf("Denis Villeneuve"),
                            cast = listOf("Rebecca Ferguson"),
                            studio = "Warner Bros.",
                        )
                }

            val selected =
                WrappedPatternEngine().evaluate(
                    WrappedPatternContext(year = 2025, timeZone = ZoneId.of("UTC"), plays = plays, enrichedMetadata = meta),
                )
            selected.map { it.kind } shouldContain "director_obsession"
            selected.count { it.family == PatternFamily.LIBRARY_ERA } shouldBe 2
        }
    })
