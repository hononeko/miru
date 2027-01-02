package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookServerScope
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.WebhookDeliveryRepository
import app.hononeko.miru.persistence.repository.WebhookTargetRepository
import app.hononeko.miru.webhook.WebhookTestDispatcher
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk

class WebhookServiceFeatureGatingTest :
    FunSpec({
        val admin = MiruPrincipal(accountId = "admin-1", username = "admin", role = MiruRole.ADMIN)
        val plexServer =
            MediaServerRecord(
                id = "srv-plex",
                slug = "plex",
                name = "Plex",
                serverType = "plex",
                machineId = "mach-plex",
                baseUrl = "http://plex:32400",
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )
        val subsonicServer =
            MediaServerRecord(
                id = "srv-music",
                slug = "music",
                name = "Navidrome",
                serverType = "navidrome",
                machineId = "mach-music",
                baseUrl = "http://navidrome:4533",
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )
        val dispatcharrServer =
            MediaServerRecord(
                id = "srv-tv",
                slug = "tv",
                name = "Dispatcharr",
                serverType = "dispatcharr",
                machineId = "mach-tv",
                baseUrl = "http://dispatcharr:9191",
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )

        fun buildService(): Pair<WebhookService, MutableMap<String, WebhookTargetRecord>> {
            val store = LinkedHashMap<String, WebhookTargetRecord>()
            val targetRepo =
                mockk<WebhookTargetRepository>(relaxed = true).apply {
                    coEvery { findAll() } answers { store.values.toList().right() }
                    coEvery { findById(any()) } answers { store[firstArg()].right() }
                    coEvery { insert(any()) } answers {
                        val rec = firstArg<WebhookTargetRecord>()
                        store[rec.id] = rec
                        rec.right()
                    }
                    coEvery { update(any()) } answers {
                        val rec = firstArg<WebhookTargetRecord>()
                        store[rec.id] = rec
                        true.right()
                    }
                }
            val deliveryRepo = mockk<WebhookDeliveryRepository>(relaxed = true)
            val dispatcher = mockk<WebhookTestDispatcher>(relaxed = true)
            val serverRepo =
                mockk<MediaServerRepository>(relaxed = true).apply {
                    coEvery { findAll() } returns listOf(plexServer, subsonicServer, dispatcharrServer).right()
                }
            val service =
                WebhookService(
                    targetRepository = targetRepo,
                    deliveryRepository = deliveryRepo,
                    dispatcher = dispatcher,
                    encryptionKey = null,
                    mediaServerRepository = serverRepo,
                    enabledFeatures = emptySet(),
                    clock = { 10_000L },
                )
            return service to store
        }

        test(
            "rejects disabled feature events and disabled-feature servers on create while allowing legacy retention or removal on update",
        ) {
            val (service, store) = buildService()

            // Disabled MEDIA_REQUESTS event rejected with 409
            service
                .createTarget(
                    admin,
                    CreateWebhookTargetCommand(
                        name = "Req Hook",
                        url = "https://hooks.example.com/a",
                        subscribedEvents = listOf("media_request.created"),
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Disabled REPORTED_ISSUES event rejected with 409
            service
                .createTarget(
                    admin,
                    CreateWebhookTargetCommand(
                        name = "Issue Hook",
                        url = "https://hooks.example.com/b",
                        subscribedEvents = listOf("media.issue_reported"),
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Disabled MUSIC / LIVE_TV servers rejected with 409 on SELECTED scope
            service
                .createTarget(
                    admin,
                    CreateWebhookTargetCommand(
                        name = "Music Hook",
                        url = "https://hooks.example.com/c",
                        subscribedEvents = listOf("playback.started"),
                        serverScope = WebhookServerScope.SELECTED,
                        serverIds = listOf("srv-music"),
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            service
                .createTarget(
                    admin,
                    CreateWebhookTargetCommand(
                        name = "Live TV Hook",
                        url = "https://hooks.example.com/d",
                        subscribedEvents = listOf("playback.started"),
                        serverScope = WebhookServerScope.SELECTED,
                        serverIds = listOf("srv-tv"),
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Valid enabled event + enabled server succeeds
            val created =
                service
                    .createTarget(
                        admin,
                        CreateWebhookTargetCommand(
                            name = "Plex Hook",
                            url = "https://hooks.example.com/ok",
                            subscribedEvents = listOf("playback.started"),
                            serverScope = WebhookServerScope.SELECTED,
                            serverIds = listOf("srv-plex"),
                        ),
                    ).shouldBeRight()
            created.serverIds shouldContainExactly listOf("srv-plex")

            // Seed a legacy target created before flags were disabled
            val legacy =
                WebhookTargetRecord(
                    id = "wh-legacy",
                    name = "Legacy Hook",
                    url = "https://hooks.example.com/legacy",
                    enabled = true,
                    subscribedEvents = listOf(WebhookEventType.MEDIA_REQUEST_CREATED),
                    serverScope = WebhookServerScope.SELECTED,
                    serverIds = listOf("srv-music"),
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            store[legacy.id] = legacy

            // Updating name while retaining legacy event + server succeeds
            val kept =
                service
                    .updateTarget(
                        admin,
                        legacy.id,
                        UpdateWebhookTargetCommand(
                            name = "Legacy Hook (Renamed)",
                            subscribedEvents = listOf("media_request.created"),
                            serverScope = WebhookServerScope.SELECTED,
                            serverIds = listOf("srv-music"),
                        ),
                    ).shouldBeRight()
            kept.name shouldBe "Legacy Hook (Renamed)"

            // Adding a NEW disabled event or NEW disabled server fails with 409
            service
                .updateTarget(
                    admin,
                    legacy.id,
                    UpdateWebhookTargetCommand(
                        subscribedEvents = listOf("media_request.created", "media.issue_reported"),
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            service
                .updateTarget(
                    admin,
                    legacy.id,
                    UpdateWebhookTargetCommand(
                        serverScope = WebhookServerScope.SELECTED,
                        serverIds = listOf("srv-music", "srv-tv"),
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Cleaning up legacy selections to enabled-only succeeds
            val cleaned =
                service
                    .updateTarget(
                        admin,
                        legacy.id,
                        UpdateWebhookTargetCommand(
                            subscribedEvents = listOf("playback.started"),
                            serverScope = WebhookServerScope.SELECTED,
                            serverIds = listOf("srv-plex"),
                        ),
                    ).shouldBeRight()
            cleaned.subscribedEvents shouldContainExactly listOf("playback.started")
            cleaned.serverIds shouldContainExactly listOf("srv-plex")
        }
    })
