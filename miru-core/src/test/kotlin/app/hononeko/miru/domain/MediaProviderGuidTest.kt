package app.hononeko.miru.domain

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class MediaProviderGuidTest :
    FunSpec({
        test("fromJellyfinProviderIds scopes tracks to recording/track MBIDs and excludes album/artist MBIDs") {
            val sharedAlbumAndArtistIds =
                mapOf(
                    "MusicBrainzAlbum" to "11111111-alb",
                    "MusicBrainzReleaseGroup" to "22222222-rg",
                    "MusicBrainzAlbumArtist" to "33333333-album-artist",
                    "MusicBrainzArtist" to "44444444-track-artist",
                    "Tmdb" to "999",
                )
            val track1Ids =
                sharedAlbumAndArtistIds +
                    mapOf(
                        "MusicBrainzRecording" to "zzzz-rec-1",
                        "MusicBrainzTrack" to "0000-trk-1",
                    )
            val track2Ids =
                sharedAlbumAndArtistIds +
                    mapOf(
                        "MusicBrainzRecording" to "zzzz-rec-2",
                        "MusicBrainzTrack" to "0000-trk-2",
                    )

            val track1Guids = MediaProviderGuid.fromJellyfinProviderIds(track1Ids, mediaType = "track")
            val track2Guids = MediaProviderGuid.fromJellyfinProviderIds(track2Ids, mediaType = "TRACK")

            track1Guids shouldContainExactly listOf("mbid://zzzz-rec-1", "mbid://0000-trk-1")
            track2Guids shouldContainExactly listOf("mbid://zzzz-rec-2", "mbid://0000-trk-2")
            // Tracks on the same album share zero entity GUIDs
            (track1Guids.toSet() intersect track2Guids.toSet()).shouldBeEmpty()
            // Recording MBID wins over Track MBID regardless of UUID alphabetical order
            MediaProviderGuid.selectPrimaryOrdered(track1Guids) shouldBe "mbid://zzzz-rec-1"
            MediaProviderGuid.selectPrimaryOrdered(track2Guids) shouldBe "mbid://zzzz-rec-2"

            // Track with ONLY album/artist MBIDs emits no track entity GUIDs (never collapses with siblings)
            MediaProviderGuid.fromJellyfinProviderIds(sharedAlbumAndArtistIds, mediaType = "track").shouldBeEmpty()
            MediaProviderGuid.selectPrimaryOrdered(emptyList()).shouldBeNull()

            // Grandparent artist extraction prefers MusicBrainzAlbumArtist over MusicBrainzArtist
            val artistGuids = MediaProviderGuid.extractJellyfinArtistGuids(track1Ids)
            artistGuids shouldContainExactly listOf("mbid://33333333-album-artist", "mbid://44444444-track-artist")
            MediaProviderGuid.selectPrimaryOrdered(artistGuids) shouldBe "mbid://33333333-album-artist"
            MediaProviderGuid.extractJellyfinArtistGuids(null).shouldBeEmpty()
        }

        test("fromJellyfinProviderIds scopes album, artist, video, and legacy null mediaType accurately") {
            val mixed =
                mapOf(
                    "Tmdb" to "27205",
                    "Tvdb" to "81189",
                    "Imdb" to "tt1375666",
                    "MusicBrainzRecording" to "rec-1",
                    "MusicBrainzTrack" to "trk-1",
                    "MusicBrainzAlbum" to "zzzz-alb-1",
                    "MusicBrainzReleaseGroup" to "0000-rg-1",
                    "MusicBrainzArtist" to "zzzz-art-1",
                    "MusicBrainzAlbumArtist" to "0000-alb-art-1",
                )

            val albumGuids = MediaProviderGuid.fromJellyfinProviderIds(mixed, mediaType = "album")
            albumGuids shouldContainExactly listOf("mbid://zzzz-alb-1", "mbid://0000-rg-1")
            MediaProviderGuid.selectPrimaryOrdered(albumGuids) shouldBe "mbid://zzzz-alb-1"

            val artistGuids = MediaProviderGuid.fromJellyfinProviderIds(mixed, mediaType = "artist")
            artistGuids shouldContainExactly listOf("mbid://zzzz-art-1", "mbid://0000-alb-art-1")
            MediaProviderGuid.selectPrimaryOrdered(artistGuids) shouldBe "mbid://zzzz-art-1"

            listOf("movie", "episode", "show", "season", "clip", "live_tv").forEach { videoType ->
                val videoGuids = MediaProviderGuid.fromJellyfinProviderIds(mixed, mediaType = videoType)
                videoGuids shouldContainExactly listOf("tmdb://27205", "tvdb://81189", "imdb://tt1375666")
                MediaProviderGuid.selectPrimaryOrdered(videoGuids) shouldBe "tmdb://27205"
            }

            // Legacy unscoped call (mediaType = null) keeps backward-compatible extraction across all schemes
            val legacyGuids =
                MediaProviderGuid.fromJellyfinProviderIds(
                    mapOf("Imdb" to "TT0211915", "Tmdb" to "194", "MusicBrainzTrack" to "trk-legacy"),
                )
            legacyGuids shouldContainExactly listOf("tmdb://194", "imdb://tt0211915", "mbid://trk-legacy")
        }
    })
