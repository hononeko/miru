package app.hononeko.miru.adapter

import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.UserRecord
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf

class MediaServerProviderDescriptorTest :
    FunSpec({
        test("MediaServerProviderCatalog derives all sets and lookups from canonical DESCRIPTORS") {
            val descriptors = MediaServerProviderCatalog.DESCRIPTORS
            descriptors.map { it.serverType } shouldContainExactly
                listOf("plex", "jellyfin", "silo", "navidrome", "opensubsonic", "dispatcharr")
            MediaServerProviderCatalog.ALL_SERVER_TYPES shouldContainExactly descriptors.map { it.serverType }
            MediaServerProviderCatalog.BUILT_IN_SERVER_TYPES shouldContainExactly
                descriptors.filter { it.isBuiltIn }.map { it.serverType }

            for (descriptor in descriptors) {
                MediaServerProviderCatalog.descriptorFor(descriptor.serverType) shouldBe descriptor
                MediaServerProviderCatalog.descriptorFor(" ${descriptor.serverType.uppercase()} ") shouldBe descriptor
                MediaServerProviderCatalog.isKnownServerType(descriptor.serverType) shouldBe true
                MediaServerProviderCatalog.displayNameFor(descriptor.serverType) shouldBe descriptor.displayName
                MediaServerProviderCatalog.categoryFor(descriptor.serverType) shouldBe descriptor.category
                MediaServerProviderCatalog.requiredFeatureFor(descriptor.serverType) shouldBe descriptor.requiredFeature
                MediaServerProviderCatalog.supportedAuthMethodsFor(descriptor.serverType) shouldBe descriptor.supportedAuthMethods
                MediaServerProviderCatalog.supportsTautulliCompat(descriptor.serverType) shouldBe descriptor.supportsTautulliCompat
                MediaServerProviderCatalog.localOwnerPolicyFor(descriptor.serverType) shouldBe descriptor.localOwnerPolicy
            }

            MediaServerProviderCatalog.descriptorFor(null).shouldBeNull()
            MediaServerProviderCatalog.descriptorFor("custom_provider").shouldBeNull()
            MediaServerProviderCatalog.displayNameFor("custom") shouldBe "Custom"
            MediaServerProviderCatalog.enabledServerTypes(setOf(MiruFeature.MUSIC, MiruFeature.LIVE_TV)) shouldContainExactly
                descriptors.map { it.serverType }
        }

        test("Tautulli compatibility flag is enabled exclusively on Plex") {
            MediaServerProviderCatalog.supportsTautulliCompat("plex") shouldBe true
            MediaServerProviderCatalog.supportsTautulliCompat("PLEX") shouldBe true
            listOf("jellyfin", "silo", "navidrome", "opensubsonic", "dispatcharr", "unknown").forEach { type ->
                MediaServerProviderCatalog.supportsTautulliCompat(type) shouldBe false
            }
        }

        test("LocalOwnerPolicy resolves Plex placeholder owner 1 while non-Plex providers have no local owner policy") {
            val plexPolicy = MediaServerProviderCatalog.localOwnerPolicyFor("plex").shouldNotBeNull()
            plexPolicy.isPlaceholder("1") shouldBe true
            plexPolicy.isPlaceholder("42") shouldBe false
            listOf("jellyfin", "silo", "navidrome", "opensubsonic", "dispatcharr", null).forEach { type ->
                MediaServerProviderCatalog.localOwnerPolicyFor(type).shouldBeNull()
            }

            fun user(
                id: String,
                extId: String,
                username: String,
                displayName: String? = null,
                isAdmin: Boolean = false,
                deactivatedAtMs: Long? = null,
            ) = UserRecord(
                id = id,
                serverId = "srv-1",
                externalUserId = extId,
                username = username,
                displayName = displayName,
                isAdmin = isAdmin,
                deactivatedAtMs = deactivatedAtMs,
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )

            val ignoredLocal = user("u0", "0", "Local", isAdmin = true)
            val placeholder = user("u1", "1", "Owner", isAdmin = true)
            val resolvedAdmin = user("u-admin", "18475316", "vehkiya", displayName = "Vehkiya", isAdmin = true)
            val regular = user("u-bob", "999", "bob", isAdmin = false)
            val deactivatedAdmin = user("u-old", "888", "oldadmin", isAdmin = true, deactivatedAtMs = 100L)

            plexPolicy.hasResolvedAdmin(listOf(placeholder, deactivatedAdmin, regular)) shouldBe false
            plexPolicy.hasResolvedAdmin(listOf(placeholder, resolvedAdmin, regular)) shouldBe true

            plexPolicy.isExemptFromDeactivation(placeholder, skippedPlaceholderFallback = false) shouldBe true
            plexPolicy.isExemptFromDeactivation(resolvedAdmin, skippedPlaceholderFallback = false) shouldBe false
            plexPolicy.isExemptFromDeactivation(resolvedAdmin, skippedPlaceholderFallback = true) shouldBe true
            plexPolicy.isExemptFromDeactivation(regular, skippedPlaceholderFallback = true) shouldBe false

            plexPolicy.findFallbackOwner(listOf(ignoredLocal, placeholder, resolvedAdmin, regular), "Vehkiya") shouldBe resolvedAdmin
            plexPolicy.findFallbackOwner(listOf(ignoredLocal, placeholder, resolvedAdmin, regular), "other") shouldBe resolvedAdmin
            plexPolicy.findFallbackOwner(listOf(ignoredLocal, placeholder, regular), "bob") shouldBe regular
            plexPolicy.findFallbackOwner(listOf(ignoredLocal, placeholder, regular), "nobody").shouldBeNull()
        }

        test("history user ID normalization, fidelity notices, and ordering hints delegate to descriptors") {
            MediaServerProviderCatalog.normalizeHistoryUserId("jellyfin", " 550E8400-E29B-41D4-A716-446655440000 ") shouldBe
                "550e8400e29b41d4a716446655440000"
            MediaServerProviderCatalog.normalizeHistoryUserId("plex", " 12345-ABC ") shouldBe "12345-ABC"
            MediaServerProviderCatalog.normalizeHistoryUserId("unknown", "  u-1  ") shouldBe "u-1"

            MediaServerProviderCatalog.historyFidelityNoticeFor("plex", HistoryExportMode.PER_PLAY_LOG) shouldContain "Plex"
            MediaServerProviderCatalog.historyFidelityNoticeFor("silo", HistoryExportMode.PER_PLAY_LOG) shouldContain "profile store"
            MediaServerProviderCatalog.historyFidelityNoticeFor("jellyfin", HistoryExportMode.LAST_PLAYED_ONLY) shouldContain "most recent"
            MediaServerProviderCatalog.historyFidelityNoticeFor("custom", HistoryExportMode.LAST_PLAYED_ONLY) shouldContain "most recent"
            MediaServerProviderCatalog.historyFidelityNoticeFor("custom", HistoryExportMode.PER_PLAY_LOG) shouldContain "dated play logs"

            val plexMulti =
                MediaServerProviderCatalog.historyOrderingHintsFor(
                    "plex",
                    HistoryImportContext("Home Plex", HistoryExportMode.PER_PLAY_LOG, multiServerContext = true, hasUnlinkedUsers = false),
                )
            plexMulti shouldHaveSize 2
            plexMulti[0] shouldContain "Tautulli"
            plexMulti[1] shouldContain "Home Plex"

            val siloMultiUnlinked =
                MediaServerProviderCatalog.historyOrderingHintsFor(
                    "silo",
                    HistoryImportContext("Silo", HistoryExportMode.PER_PLAY_LOG, multiServerContext = true, hasUnlinkedUsers = true),
                )
            siloMultiUnlinked shouldHaveSize 2
            siloMultiUnlinked[0] shouldContain "Silo"
            siloMultiUnlinked[1] shouldContain "sub-profiles"

            val siloSingle =
                MediaServerProviderCatalog.historyOrderingHintsFor(
                    "silo",
                    HistoryImportContext("Silo", HistoryExportMode.PER_PLAY_LOG, multiServerContext = false, hasUnlinkedUsers = true),
                )
            siloSingle shouldHaveSize 0
        }

        test("relative avatar path allowlists cover all providers and enforce per-provider scoping") {
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/users/101/avatar", "plex") shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/photo/:/transcode", "plex") shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/photo/:/transcodeEvil", "plex") shouldBe false
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/avatars/presets/fox.png", "plex") shouldBe false

            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/Users/u1/Images/Primary", "jellyfin") shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/Items/i1/Images/Primary/0", "jellyfin") shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/Users/u1/Policy", "jellyfin") shouldBe false

            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/avatars/presets/fox.png", "silo") shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/api/v2/item-posters/mov-1", "silo") shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath(
                "/api/v2/profile-avatars/farm-cow.5d41402abc4b2a76b9719d911017c592.png",
                "silo",
            ) shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath(
                "/api/v2/profile-avatars/farm-cow.5d41402abc4b2a76b9719d911017c592.png?exp=1767225600&sig=abc_123",
                "silo",
            ) shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath(
                "/api/v2/profile-avatars/farm-cow.5d41402abc4b2a76b9719d911017c592.png?sig=abc_123&exp=1767225600",
                "silo",
            ) shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath(
                "/api/v2/profile-avatars/farm-cow.5d41402abc4b2a76b9719d911017c592.png?exp=1767225600&sig=abc&extra=1",
                "silo",
            ) shouldBe false
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/avatars/presets/fox.png?evil=1", "silo") shouldBe false
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/photo/:/transcode?url=evil", "plex") shouldBe false
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/api/v2/admin/users", "silo") shouldBe false

            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/rest/getCoverArt/ar-1", "navidrome") shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/rest/getCoverArt/al-2", "opensubsonic") shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/api/user", "navidrome") shouldBe false

            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/api/channels/logos/42/cache", "dispatcharr") shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/api/channels/channels/", "dispatcharr") shouldBe false

            // Wildcard lookup when serverType is null accepts any known provider's safe path and rejects arbitrary endpoints
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/rest/getCoverArt/ar-1", null) shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/avatars/dad.png", null) shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/api/channels/logos/9/cache", null) shouldBe true
            MediaServerProviderCatalog.isAllowedRelativeAvatarPath("/status/sessions", null) shouldBe false
        }

        test("DelegatingMediaServerAdapter defaults to provider-neutral unknown serverType") {
            val adapter = DelegatingMediaServerAdapter()
            adapter.serverType shouldBe "unknown"
            adapter.localOwnerPolicy.shouldBeNull()

            val err = adapter.checkHealth().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            err.provider shouldBe "unknown"
            err.message shouldBe "Media server (unknown) is not configured"

            val catalog = adapter.libraryCatalog.shouldNotBeNull()
            catalog.fetchSectionCounts(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE))
                .shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>().reason shouldBe
                app.hononeko.miru.domain.error.UpstreamFailureReason.NOT_CONFIGURED
            catalog.fetchLibraryItemsPage("1", cursor = "bad", size = 10)
                .shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>().reason shouldBe
                app.hononeko.miru.domain.error.UpstreamFailureReason.NOT_CONFIGURED
            catalog.fetchRecentLibraryItemsPage("1", cursor = "bad", size = 10)
                .shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>().reason shouldBe
                app.hononeko.miru.domain.error.UpstreamFailureReason.NOT_CONFIGURED
        }

        test("fallbackCapabilitiesFor preserves descriptor identity/access semantics and buildThumbUrl maps Dispatcharr VOD logos") {
            val dispFallback = MediaServerProviderCatalog.fallbackCapabilitiesFor("dispatcharr")
            dispFallback.supportsUserIdentity shouldBe true
            dispFallback.supportsLibraryAccess shouldBe false
            dispFallback.supportsRealtime shouldBe false
            dispFallback.supportsTermination shouldBe false
            dispFallback.supportedMediaTypes shouldBe MediaServerProviderCatalog.DISPATCHARR_DESCRIPTOR.capabilities.supportedMediaTypes

            val unknownFallback = MediaServerProviderCatalog.fallbackCapabilitiesFor("unknown-provider")
            unknownFallback.supportsUserIdentity shouldBe false
            unknownFallback.supportsLibraryAccess shouldBe true

            app.hononeko.miru.domain.buildThumbUrl(
                ratingKey = "vod:movie:abc",
                thumbPath = "/api/vod/vodlogos/42/cache",
                serverId = "srv-disp",
            ) shouldBe "/api/v1/media/vodlogo:42/thumb?serverId=srv-disp"
        }
    })
