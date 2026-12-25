package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.FullMediaServerAdapter
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.artwork.ArtworkKind
import app.hononeko.miru.artwork.AvatarImageValidator
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscoder
import app.hononeko.miru.artwork.TranscodedImage
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.MediaRouteDeps

private data class TranscodeCall(
    val inputSize: Int,
    val maxWidth: Int?,
    val maxHeight: Int?,
    val format: ImageOutputFormat,
    val quality: Int,
)

private class RecordingTranscoder(
    private val respondWith: (TranscodeCall) -> Either<MiruError, TranscodedImage>,
) : ImageTranscoder {
    override val isAvailable: Boolean = true
    val calls = mutableListOf<TranscodeCall>()

    override suspend fun transcode(
        input: ByteArray,
        maxWidth: Int?,
        maxHeight: Int?,
        format: ImageOutputFormat,
        quality: Int,
    ): Either<MiruError, TranscodedImage> {
        val call = TranscodeCall(input.size, maxWidth, maxHeight, format, quality)
        calls += call
        return respondWith(call)
    }
}

private val testAdmin =
    MiruPrincipal(
        accountId = "acc-admin",
        username = "admin",
        email = null,
        role = MiruRole.ADMIN,
        linkedMediaUserIds = emptySet(),
        authSource = AuthSource.API_KEY,
    )

class ArtworkLocalTranscodingTest :
    FunSpec({
        test("media artwork fetches upstream original, transcodes locally per Accept format, caches per format, and emits Vary: Accept") {
            val dir = Files.createTempDirectory("miru-local-transcode-")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf",
                            name = "Jellyfin",
                            serverType = "JELLYFIN",
                            machineId = "jf-mach-1",
                            baseUrl = "http://jellyfin.local:8096",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                val userRepo = ExposedUserRepository(handle)
                val libraryRepo = ExposedLibraryRepository(handle)
                val authConfig =
                    AuthConfig(
                        mode = AuthMode.LOCAL,
                        sessionSecret = "local-transcode-test-session-secret-32-chars",
                    )
                val authService =
                    AuthService(
                        accountRepository = ExposedAuthAccountRepository(handle),
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = userRepo,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                    )
                val admin = authService.setupInitialAdmin("admin", "Admin-password-1234").shouldBeRight()
                val apiKey =
                    authService
                        .createApiKey(admin.principal.accountId, "k", MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey

                val rawPoster = ByteArray(12_000) { 0x42 }
                val webpBytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 1, 2, 3, 4, 0x57, 0x45, 0x42, 0x50)
                val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())

                val jellyfinAdapter = mockk<MediaServerAdapter>(relaxed = true)
                every { jellyfinAdapter.serverType } returns "jellyfin"
                every { jellyfinAdapter.mediaArtworkPath("jf-42", false) } returns "/Items/jf-42/Images/Primary"
                coEvery { jellyfinAdapter.fetchArtwork("/Items/jf-42/Images/Primary", null, null) } returns
                    ArtworkData(rawPoster, "image/png").right()

                val transcoder =
                    RecordingTranscoder { call ->
                        when (call.format) {
                            ImageOutputFormat.WEBP -> TranscodedImage(webpBytes, "image/webp", 320, 480).right()
                            ImageOutputFormat.JPEG -> TranscodedImage(jpegBytes, "image/jpeg", 320, 480).right()
                        }
                    }

                val service =
                    ArtworkProxyService(
                        adapterResolver =
                            ServerAdapterResolver.single(
                                adapter = jellyfinAdapter,
                                serverId = "srv-jf",
                            ),
                        userRepository = userRepo,
                        libraryRepository = libraryRepo,
                        imageTranscoder = transcoder,
                    )

                val appConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 8080),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = authConfig,
                    )

                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            auth = AuthRouteDeps(authService = authService),
                            media = MediaRouteDeps(artworkProxyService = service),
                        )
                    }

                    val webpResp =
                        client.get("/api/v1/media/jf-42/thumb?w=320") {
                            header("X-Api-Key", apiKey)
                            header(HttpHeaders.Accept, "image/avif,image/webp,*/*;q=0.8")
                        }
                    webpResp.status shouldBe HttpStatusCode.OK
                    webpResp.headers[HttpHeaders.ContentType] shouldBe "image/webp"
                    webpResp.headers[HttpHeaders.Vary] shouldBe HttpHeaders.Accept
                    webpResp.bodyAsBytes() shouldBe webpBytes

                    // Repeat WebP request serves from cache without re-transcoding
                    val webpCached =
                        client.get("/api/v1/media/jf-42/thumb?w=320") {
                            header("X-Api-Key", apiKey)
                            header(HttpHeaders.Accept, "image/webp")
                            header(HttpHeaders.IfNoneMatch, webpResp.headers[HttpHeaders.ETag]!!)
                        }
                    webpCached.status shouldBe HttpStatusCode.NotModified
                    webpCached.headers[HttpHeaders.Vary] shouldBe HttpHeaders.Accept
                    transcoder.calls shouldHaveSize 1
                    transcoder.calls.single().quality shouldBe 78

                    // Legacy client without image/webp gets JPEG under distinct cache entry
                    val jpegResp =
                        client.get("/api/v1/media/jf-42/thumb?w=320") {
                            header("X-Api-Key", apiKey)
                            header(HttpHeaders.Accept, "image/jpeg")
                        }
                    jpegResp.status shouldBe HttpStatusCode.OK
                    jpegResp.headers[HttpHeaders.ContentType] shouldBe "image/jpeg"
                    jpegResp.headers[HttpHeaders.Vary] shouldBe HttpHeaders.Accept
                    jpegResp.bodyAsBytes() shouldBe jpegBytes
                    transcoder.calls shouldHaveSize 2
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test(
            "falls back to upstream scaled fetch when original exceeds limit, " +
                "and passes through when transcoder rejects unsupported format",
        ) {
            val dir = Files.createTempDirectory("miru-local-fallback-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf",
                            name = "Jellyfin",
                            serverType = "JELLYFIN",
                            machineId = "jf-mach-1",
                            baseUrl = "http://jellyfin.local:8096",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                val userRepo = ExposedUserRepository(handle)
                val adapter = mockk<FullMediaServerAdapter>(relaxed = true)
                every { adapter.serverType } returns "jellyfin"
                every { adapter.imageScaling } returns adapter
                every { adapter.supportsServerSideScaling } returns true
                every { adapter.mediaArtworkPath("big-backdrop", true) } returns "/Items/big-backdrop/Images/Backdrop"
                every { adapter.mediaArtworkPath("svg-item", false) } returns "/Items/svg-item/Images/Primary"

                coEvery { adapter.fetchArtwork("/Items/big-backdrop/Images/Backdrop", null, null) } returns
                    MiruError
                        .UpstreamUnavailable(
                            provider = "jellyfin",
                            message = "too large",
                            reason = UpstreamFailureReason.PAYLOAD_TOO_LARGE,
                        ).left()
                coEvery { adapter.fetchArtwork("/Items/big-backdrop/Images/Backdrop", 960, null) } returns
                    ArtworkData(ByteArray(5_000) { 1 }, "image/jpeg").right()
                coEvery { adapter.fetchArtwork("/Items/svg-item/Images/Primary", null, null) } returns
                    ArtworkData("<svg/>".toByteArray(), "image/svg+xml").right()

                val webpBackdrop = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0x57, 0x45, 0x42, 0x50)
                val transcoder =
                    RecordingTranscoder { call ->
                        if (call.inputSize == 5_000) {
                            TranscodedImage(webpBackdrop, "image/webp", 960, 540).right()
                        } else {
                            MiruError.ValidationError("unsupported format").left()
                        }
                    }

                val service =
                    ArtworkProxyService(
                        adapter = adapter,
                        userRepository = userRepo,
                        imageTranscoder = transcoder,
                    )

                val backdrop =
                    service
                        .getMediaArtwork(
                            principal = testAdmin,
                            ratingKey = "big-backdrop",
                            kind = ArtworkKind.ART,
                            width = 960,
                            preferredFormat = ImageOutputFormat.WEBP,
                        ).shouldBeRight()
                backdrop.bytes shouldBe webpBackdrop
                backdrop.contentType shouldBe "image/webp"
                transcoder.calls.first().quality shouldBe 82

                val svgFallback =
                    service
                        .getMediaArtwork(
                            principal = testAdmin,
                            ratingKey = "svg-item",
                            kind = ArtworkKind.THUMB,
                            preferredFormat = ImageOutputFormat.WEBP,
                        ).shouldBeRight()
                svgFallback.contentType shouldBe "application/octet-stream"
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("Jellyfin oversized user avatar is downscaled locally on import and live proxy without relying on Plex fetchScaledImage") {
            val dir = Files.createTempDirectory("miru-jf-avatar-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf",
                            name = "Jellyfin",
                            serverType = "JELLYFIN",
                            machineId = "jf-mach-1",
                            baseUrl = "http://jellyfin.local:8096",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                val userRepo = ExposedUserRepository(handle)
                val jfUser =
                    UserRecord(
                        id = "u-jf-1",
                        serverId = "srv-jf",
                        externalUserId = "jf-user-1",
                        username = "kai",
                        thumbUrl = "/Users/jf-user-1/Images/Primary",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                userRepo.upsert(jfUser).shouldBeRight()

                val hugePng = ByteArray(1_500_000) { 0x11 }
                val tinyWebp = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x10, 0, 0, 0, 0x57, 0x45, 0x42, 0x50, 0x56, 0x50, 0x38, 0x20)

                val adapter = mockk<FullMediaServerAdapter>(relaxed = true)
                every { adapter.serverType } returns "jellyfin"
                every { adapter.imageScaling } returns adapter
                coEvery { adapter.fetchArtwork("/Users/jf-user-1/Images/Primary", null, null) } returns
                    ArtworkData(hugePng, "image/png").right()
                coEvery { adapter.fetchScaledImage(any(), any()) } returns
                    MiruError.UpstreamUnavailable("jellyfin", "Jellyfin cannot scale user images").left()

                val transcodeCount = AtomicInteger(0)
                val transcoder =
                    RecordingTranscoder {
                        transcodeCount.incrementAndGet()
                        TranscodedImage(tinyWebp, "image/webp", 256, 256).right()
                    }

                val service =
                    ArtworkProxyService(
                        adapterResolver = ServerAdapterResolver.single(adapter = adapter, serverId = "srv-jf"),
                        userRepository = userRepo,
                        imageTranscoder = transcoder,
                    )

                // 1. Account avatar import shrinks 1.5 MiB Jellyfin PNG locally to tiny 256x256 WebP
                val imported =
                    service
                        .fetchMediaUserAvatarFromSource(jfUser, preferredMaxBytes = AvatarImageValidator.MAX_AVATAR_BYTES)
                        .shouldBeRight()
                imported.bytes shouldBe tinyWebp
                imported.contentType shouldBe "image/webp"
                coVerify(exactly = 0) { adapter.fetchScaledImage(any(), any()) }

                // 2. Live proxied avatar with Accept: image/webp also downscales locally to 256x256 WebP
                val proxied =
                    service
                        .getUserAvatar(testAdmin, "u-jf-1", preferredFormat = ImageOutputFormat.WEBP)
                        .shouldBeRight()
                proxied.bytes shouldBe tinyWebp
                proxied.contentType shouldBe "image/webp"
                transcoder.calls.last().let { call ->
                    call.maxWidth shouldBe 256
                    call.maxHeight shouldBe 256
                    call.format shouldBe ImageOutputFormat.WEBP
                    call.quality shouldBe 80
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
