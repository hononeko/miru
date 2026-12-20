package app.hononeko.miru.persistence.model

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class PlaybackWriteEnricherAndAuthModelsTest :
    FunSpec({
        context("PlaybackWriteEnricher") {
            test("normalizes blank/whitespace media, player, and streamTech fields and classifies transcode causes") {
                val blankRecord =
                    PlaybackHistoryRecord(
                        id = "h-1",
                        serverId = "srv-1",
                        userId = "u-1",
                        media =
                            MediaMetadataRecord(
                                ratingKey = " rk-1 ",
                                mediaType = "   ",
                                title = " My Title ",
                                parentTitle = "  ",
                                grandparentTitle = " ",
                                thumbPath = " ",
                                librarySectionKey = " ",
                                durationMs = -50L,
                                providerGuid = null,
                                grandparentProviderGuid = null,
                            ),
                        player =
                            PlayerRecord(
                                playerName = " ",
                                playerPlatform = " ",
                                playerProduct = " ",
                                playerMachineId = " ",
                                ipAddress = " ",
                                location = " ",
                            ),
                        streamTech =
                            StreamTechRecord(
                                streamDecision = "direct_play",
                                subtitleDecision = " ",
                                subtitleCodec = " ",
                                serverTranscodeReasons = null,
                            ),
                        viewOffsetMs = 0L,
                        watchedDurationSec = 10,
                        pausedDurationSec = 0,
                        completionPercent = 0.0,
                        isWatched = false,
                        startedAtMs = 1_000L,
                        stoppedAtMs = 2_000L,
                    )

                val enrichedBlank = PlaybackWriteEnricher.enrich(blankRecord)
                enrichedBlank.media.ratingKey shouldBe "rk-1"
                enrichedBlank.media.mediaType shouldBe "unknown"
                enrichedBlank.media.title shouldBe "My Title"
                enrichedBlank.media.parentTitle.shouldBeNull()
                enrichedBlank.media.grandparentTitle.shouldBeNull()
                enrichedBlank.media.thumbPath.shouldBeNull()
                enrichedBlank.media.librarySectionKey.shouldBeNull()
                enrichedBlank.media.durationMs shouldBe 0L
                enrichedBlank.player.playerName.shouldBeNull()
                enrichedBlank.player.playerProduct.shouldBeNull()
                enrichedBlank.player.playerMachineId.shouldBeNull()
                enrichedBlank.player.ipAddress.shouldBeNull()
                enrichedBlank.player.location.shouldBeNull()
                enrichedBlank.streamTech.subtitleDecision.shouldBeNull()
                enrichedBlank.streamTech.subtitleCodec.shouldBeNull()

                val fullRecord =
                    blankRecord.copy(
                        media =
                            blankRecord.media.copy(
                                mediaType = " MOVIE ",
                                parentTitle = " Collection ",
                                grandparentTitle = " Franchise ",
                                thumbPath = " /thumb/1 ",
                                librarySectionKey = " sec-1 ",
                                durationMs = 7_200_000L,
                                providerGuid = "tmdb://12345",
                                grandparentProviderGuid = "imdb://tt1234567",
                            ),
                        player =
                            PlayerRecord(
                                playerName = " Living Room TV ",
                                playerPlatform = " tvOS ",
                                playerProduct = " Plex for Apple TV ",
                                playerMachineId = " mach-1 ",
                                ipAddress = " 192.168.1.5 ",
                                location = " LAN ",
                            ),
                        streamTech =
                            StreamTechRecord(
                                streamDecision = "transcode",
                                videoDecision = "transcode",
                                subtitleDecision = " BURN ",
                                subtitleCodec = " pgs ",
                                serverTranscodeReasons = "VideoCodecNotSupported",
                            ),
                    )
                val enrichedFull = PlaybackWriteEnricher.enrich(fullRecord, playerPlatformVersion = "17.4")
                enrichedFull.media.mediaType shouldBe "movie"
                enrichedFull.media.parentTitle shouldBe "Collection"
                enrichedFull.media.grandparentTitle shouldBe "Franchise"
                enrichedFull.media.thumbPath shouldBe "/thumb/1"
                enrichedFull.media.librarySectionKey shouldBe "sec-1"
                enrichedFull.player.playerName shouldBe "Living Room TV"
                enrichedFull.player.playerProduct shouldBe "Plex for Apple TV"
                enrichedFull.player.playerMachineId shouldBe "mach-1"
                enrichedFull.player.ipAddress shouldBe "192.168.1.5"
                enrichedFull.player.location shouldBe "lan"
                enrichedFull.streamTech.subtitleDecision shouldBe "burn"
                enrichedFull.primaryTranscodeCause shouldNotBe null
            }
        }

        context("AuthPersistenceModels equality, hashCode, redaction, and flags") {
            test("AuthAccountRecord, AuthAccountAvatarRecord, AvatarMutation.Set, AuthSessionRecord, and ApiKeyRecord") {
                val base =
                    AuthAccountRecord(
                        id = "acc-1",
                        username = "alice",
                        usernameNormalized = "alice",
                        email = "alice@example.com",
                        passwordHash = "argon2-secret-hash",
                        role = "ADMIN",
                        disabled = false,
                        authProvider = "LOCAL",
                        externalSubject = "sub-1",
                        mediaUserLinkMode = "AUTO",
                        roleMode = "MANUAL",
                        emailVerified = true,
                        displayName = "Alice",
                        avatarBytes = byteArrayOf(1, 2, 3),
                        avatarContentType = "image/png",
                        avatarSourceServerId = "srv-1",
                        avatarUpdatedAtMs = 5_000L,
                        createdAtMs = 1_000L,
                        updatedAtMs = 2_000L,
                    )
                val identical = base.copy(avatarBytes = byteArrayOf(1, 2, 3))
                base shouldBe base
                base shouldBe identical
                base.hashCode() shouldBe identical.hashCode()
                base.equals("other") shouldBe false
                base.hasCustomAvatar shouldBe true
                base.isLoginAccount() shouldBe true
                base.toString() shouldNotContain "argon2-secret-hash"
                base.toString() shouldContain "<3 bytes>"

                val minimal =
                    AuthAccountRecord(
                        id = "acc-2",
                        username = "unclaimed",
                        usernameNormalized = "unclaimed",
                        passwordHash = "",
                        role = "USER",
                        authProvider = PROVIDER_UNCLAIMED,
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    )
                minimal.hasCustomAvatar shouldBe false
                minimal.isUnclaimed() shouldBe true
                minimal.isLoginAccount() shouldBe false
                minimal.hashCode() shouldNotBe base.hashCode()
                minimal.toString() shouldContain "avatarBytes=null"

                // Every field inequality branch on AuthAccountRecord.equals
                val diffs =
                    listOf(
                        base.copy(id = "x"),
                        base.copy(username = "x"),
                        base.copy(usernameNormalized = "x"),
                        base.copy(email = "x"),
                        base.copy(passwordHash = "x"),
                        base.copy(role = "USER"),
                        base.copy(disabled = true),
                        base.copy(authProvider = PROVIDER_NONE),
                        base.copy(externalSubject = "x"),
                        base.copy(mediaUserLinkMode = "MANUAL"),
                        base.copy(roleMode = "AUTO"),
                        base.copy(emailVerified = false),
                        base.copy(displayName = "x"),
                        base.copy(avatarBytes = byteArrayOf(9)),
                        base.copy(avatarContentType = "image/webp"),
                        base.copy(avatarSourceServerId = "srv-2"),
                        base.copy(avatarUpdatedAtMs = 9L),
                        base.copy(createdAtMs = 9L),
                        base.copy(updatedAtMs = 9L),
                    )
                for (diff in diffs) {
                    (base == diff) shouldBe false
                }
                base.copy(authProvider = PROVIDER_NONE).isNoAuth() shouldBe true
                base.copy(authProvider = PROVIDER_NONE).isLoginAccount() shouldBe false
                base.copy(avatarUpdatedAtMs = null, avatarBytes = byteArrayOf(1)).hasCustomAvatar shouldBe true

                // AuthAccountAvatarRecord
                val av1 = AuthAccountAvatarRecord("acc-1", byteArrayOf(1, 2), "image/png", "srv-1", 10L)
                val av2 = AuthAccountAvatarRecord("acc-1", byteArrayOf(1, 2), "image/png", "srv-1", 10L)
                av1 shouldBe av1
                av1 shouldBe av2
                av1.hashCode() shouldBe av2.hashCode()
                av1.equals("nope") shouldBe false
                (av1 == av1.copy(accountId = "x")) shouldBe false
                (av1 == av1.copy(bytes = byteArrayOf(9))) shouldBe false
                (av1 == av1.copy(contentType = "image/jpeg")) shouldBe false
                (av1 == av1.copy(sourceServerId = null)) shouldBe false
                (av1 == av1.copy(updatedAtMs = 99L)) shouldBe false
                av1.copy(sourceServerId = null).hashCode() shouldNotBe av1.hashCode()
                av1.toString() shouldContain "<2 bytes>"

                // AvatarMutation.Set
                val mut1 = AvatarMutation.Set(byteArrayOf(4, 5), "image/webp", "srv-1", 20L)
                val mut2 = AvatarMutation.Set(byteArrayOf(4, 5), "image/webp", "srv-1", 20L)
                mut1 shouldBe mut1
                mut1 shouldBe mut2
                mut1.hashCode() shouldBe mut2.hashCode()
                mut1.equals("nope") shouldBe false
                (mut1 == mut1.copy(bytes = byteArrayOf(9))) shouldBe false
                (mut1 == mut1.copy(contentType = "image/png")) shouldBe false
                (mut1 == mut1.copy(sourceServerId = null)) shouldBe false
                (mut1 == mut1.copy(avatarUpdatedAtMs = 99L)) shouldBe false
                mut1.copy(sourceServerId = null).hashCode() shouldNotBe mut1.hashCode()
                mut1.toString() shouldContain "<2 bytes>"

                AuthAccountProfileRecord("a", "u", avatarUpdatedAtMs = 1L).hasCustomAvatar shouldBe true
                AuthAccountProfileRecord("a", "u", avatarUpdatedAtMs = null).hasCustomAvatar shouldBe false

                val sess = AuthSessionRecord("s1", "a1", "secret-token-hash", 1L, 2L, 3L)
                sess.toString() shouldNotContain "secret-token-hash"

                val key = ApiKeyRecord("k1", "a1", "CI", "miru_", "secret-key-hash", "ADMIN", createdAtMs = 1L)
                key.toString() shouldNotContain "secret-key-hash"
            }
        }
    })
