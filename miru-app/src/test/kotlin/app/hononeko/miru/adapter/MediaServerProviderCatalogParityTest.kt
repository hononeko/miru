package app.hononeko.miru.adapter

import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.providers.createBuiltInMediaServerProviders
import app.hononeko.miru.adapter.silo.SiloMediaServerProvider
import app.hononeko.miru.adapter.silo.createSiloWebSocketClient
import app.hononeko.miru.artwork.runtime.ArtworkProxyService
import app.hononeko.miru.artwork.runtime.AvatarTarget
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.repository.UserRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.pluginOrNull
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.concurrent.atomic.AtomicInteger

class MediaServerProviderCatalogParityTest :
    FunSpec({
        test("createBuiltInMediaServerProviders has exact 1:1 metadata and capability parity with MediaServerProviderCatalog") {
            SharedMediaServerHttpEngine().use { engine ->
                val providers = createBuiltInMediaServerProviders(sharedHttpEngine = engine)
                val descriptors = MediaServerProviderCatalog.DESCRIPTORS

                providers.keys.toList() shouldContainExactly descriptors.map { it.serverType }
                providers.keys shouldBe MediaServerProviderCatalog.ALL_SERVER_TYPES

                for (descriptor in descriptors) {
                    val provider = providers.getValue(descriptor.serverType)
                    provider.serverType shouldBe descriptor.serverType
                    provider.displayName shouldBe descriptor.displayName
                    provider.category shouldBe descriptor.category
                    provider.requiredFeature shouldBe descriptor.requiredFeature
                    provider.supportedAuthMethods shouldBe descriptor.supportedAuthMethods
                    provider.capabilities shouldBe descriptor.capabilities
                    provider.sortOrder shouldBe descriptor.sortOrder
                    provider.supportsTautulliCompat shouldBe descriptor.supportsTautulliCompat
                    provider.supportsSelfLinking shouldBe descriptor.supportsSelfLinking
                    provider.localOwnerPolicy shouldBe descriptor.localOwnerPolicy
                }

                // Feature-gated filtering matches MediaServerProviderCatalog.enabledServerTypes
                createBuiltInMediaServerProviders(engine, enabledFeatures = emptySet()).keys shouldBe
                    MediaServerProviderCatalog.enabledServerTypes(emptySet())
                createBuiltInMediaServerProviders(engine, enabledFeatures = setOf(MiruFeature.MUSIC)).keys shouldBe
                    MediaServerProviderCatalog.enabledServerTypes(setOf(MiruFeature.MUSIC))
                createBuiltInMediaServerProviders(engine, enabledFeatures = setOf(MiruFeature.LIVE_TV)).keys shouldBe
                    MediaServerProviderCatalog.enabledServerTypes(setOf(MiruFeature.LIVE_TV))
                createBuiltInMediaServerProviders(
                    engine,
                    enabledFeatures = setOf(MiruFeature.MUSIC, MiruFeature.LIVE_TV),
                ).keys shouldBe MediaServerProviderCatalog.ALL_SERVER_TYPES
            }
        }

        test("createSiloWebSocketClient omits HttpTimeout and SiloMediaServerProvider mints WS tickets via REST client") {
            createSiloWebSocketClient().use { wsClient ->
                wsClient.pluginOrNull(HttpTimeout).shouldBeNull()
            }

            val restHits = AtomicInteger(0)
            val restEngine =
                MockEngine { request ->
                    if (request.url.encodedPath == "/api/v2/events/ws-ticket") {
                        restHits.incrementAndGet()
                        respond(
                            content = """{"detail":"scoped key missing admin:monitor:read"}""",
                            status = HttpStatusCode.Forbidden,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    } else {
                        respond("{}", HttpStatusCode.NotFound)
                    }
                }
            val wsClientHits = AtomicInteger(0)
            val wsEngine =
                MockEngine {
                    wsClientHits.incrementAndGet()
                    respond("should not be used for ticket minting", HttpStatusCode.InternalServerError)
                }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val provider =
                SiloMediaServerProvider(
                    httpClientEngineFactory = { restEngine },
                    wsClientFactory = { createSiloWebSocketClient(engine = wsEngine) },
                )
            val opened =
                provider.openConnection(
                    config =
                        ServerInstanceConnectionConfig(
                            baseUrl = "http://silo.local:8080",
                            credentials = ServerCredentials.Token(TestCredentials.siloApiKey("silo-ticket-rest")),
                            pollIntervalSeconds = 15,
                            websocketEnabled = true,
                        ),
                    pipelineScope = scope,
                )
            try {
                val listener = opened.notificationSource!!
                listener.start()
                kotlinx.coroutines.withTimeout(3_000L) {
                    while (restHits.get() == 0) {
                        kotlinx.coroutines.delay(10L)
                    }
                }
                restHits.get() shouldBe 1
                wsClientHits.get() shouldBe 0
                listener.stop()
            } finally {
                opened.onClose()
                scope.cancel()
            }
        }

        test("ArtworkProxyService enforces provider-scoped relative avatar paths for Silo, Navidrome, OpenSubsonic, and Dispatcharr") {
            val adapter = mockk<MediaServerAdapter>(relaxed = true)
            val userRepo = mockk<UserRepository>(relaxed = true)
            val service =
                ArtworkProxyService(
                    adapterResolver = ServerAdapterResolver.single(adapter = adapter),
                    userRepository = userRepo,
                )

            service.validateAvatarTarget("/avatars/presets/fox.png", serverType = "silo").shouldBeRight() shouldBe
                AvatarTarget.ServerPath("/avatars/presets/fox.png")
            service.validateAvatarTarget("/api/v2/item-posters/mov-1", serverType = "silo").shouldBeRight() shouldBe
                AvatarTarget.ServerPath("/api/v2/item-posters/mov-1")
            service.validateAvatarTarget("/rest/getCoverArt/ar-12", serverType = "navidrome").shouldBeRight() shouldBe
                AvatarTarget.ServerPath("/rest/getCoverArt/ar-12")
            service.validateAvatarTarget("/rest/getCoverArt/al-99", serverType = "opensubsonic").shouldBeRight() shouldBe
                AvatarTarget.ServerPath("/rest/getCoverArt/al-99")
            service.validateAvatarTarget("/api/channels/logos/7/cache", serverType = "dispatcharr").shouldBeRight() shouldBe
                AvatarTarget.ServerPath("/api/channels/logos/7/cache")

            // Cross-provider relative paths are rejected when serverType is scoped
            service.validateAvatarTarget("/Users/u1/Images/Primary", serverType = "plex")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            service.validateAvatarTarget("/library/metadata/42/thumb", serverType = "silo")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            service.validateAvatarTarget("/avatars/presets/fox.png", serverType = "navidrome")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
        }
    })
