package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.FullMediaServerAdapter
import app.hononeko.miru.adapter.ImageScaleMode
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.artwork.ArtworkCacheLookupResult
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.ArtworkKind
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscodeFailureReason
import app.hononeko.miru.artwork.ImageTranscodeMetricsListener
import app.hononeko.miru.artwork.ImageTranscoder
import app.hononeko.miru.artwork.TranscodedImage
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.ArtworkCacheConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.MediaSectionAccessChecker
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val artworkAdmin =
    MiruPrincipal(
        accountId = "acc-admin",
        username = "admin",
        email = null,
        role = MiruRole.ADMIN,
        linkedMediaUserIds = emptySet(),
        authSource = AuthSource.API_KEY,
    )

class ArtworkDecompositionAndTranscodeTelemetryTest :
    FunSpec({
        test("MediaArtworkProxy reuses cached source original across multiple width buckets and formats with 1 upstream fetch") {
            val rawOriginal = ByteArray(4_096) { 0x33 }
            val upstreamFetches = AtomicInteger(0)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()

            val adapter = mockk<FullMediaServerAdapter>(relaxed = true)
            every { adapter.serverType } returns "jellyfin"
            every { adapter.imageScaling } returns adapter
            every { adapter.mediaArtworkPath("jf-reuse", false) } returns "/Items/jf-reuse/Images/Primary"
            coEvery { adapter.fetchArtwork("/Items/jf-reuse/Images/Primary", null, null) } coAnswers {
                if (upstreamFetches.incrementAndGet() == 1) {
                    entered.complete(Unit)
                    release.await()
                }
                ArtworkData(rawOriginal, "image/jpeg").right()
            }

            val transcodeCalls = AtomicInteger(0)
            val transcoder =
                object : ImageTranscoder {
                    override val isAvailable: Boolean = true

                    override suspend fun transcode(
                        input: ByteArray,
                        maxWidth: Int?,
                        maxHeight: Int?,
                        format: ImageOutputFormat,
                        quality: Int,
                    ): Either<MiruError, TranscodedImage> {
                        transcodeCalls.incrementAndGet()
                        val bytes = "${format.cacheKeyToken}:${maxWidth ?: 0}".toByteArray()
                        return TranscodedImage(bytes, format.contentType, maxWidth ?: 800, 600).right()
                    }
                }

            val service =
                ArtworkProxyService(
                    adapterResolver = ServerAdapterResolver.single(adapter, serverId = "srv-jf"),
                    userRepository = mockk<UserRepository>(relaxed = true),
                    imageTranscoder = transcoder,
                )
            try {
                // Concurrent requests across 3 distinct width/format variants coalesce onto ONE upstream original fetch
                val concurrentResults =
                    coroutineScope {
                        val r160Webp =
                            async {
                                service.getMediaArtwork(
                                    principal = artworkAdmin,
                                    ratingKey = "jf-reuse",
                                    kind = ArtworkKind.THUMB,
                                    width = 160,
                                    serverId = "srv-jf",
                                    preferredFormat = ImageOutputFormat.WEBP,
                                )
                            }
                        entered.await()
                        val r640Webp =
                            async {
                                service.getMediaArtwork(
                                    principal = artworkAdmin,
                                    ratingKey = "jf-reuse",
                                    kind = ArtworkKind.THUMB,
                                    width = 640,
                                    serverId = "srv-jf",
                                    preferredFormat = ImageOutputFormat.WEBP,
                                )
                            }
                        val r320Jpeg =
                            async {
                                service.getMediaArtwork(
                                    principal = artworkAdmin,
                                    ratingKey = "jf-reuse",
                                    kind = ArtworkKind.THUMB,
                                    width = 320,
                                    serverId = "srv-jf",
                                    preferredFormat = ImageOutputFormat.JPEG,
                                )
                            }
                        release.complete(Unit)
                        awaitAll(r160Webp, r640Webp, r320Jpeg)
                    }.map { it.shouldBeRight() }

                concurrentResults shouldHaveSize 3
                upstreamFetches.get() shouldBe 1

                // Subsequent distinct buckets/formats also reuse the cached full-resolution original without hitting upstream
                service
                    .getMediaArtwork(
                        principal = artworkAdmin,
                        ratingKey = "jf-reuse",
                        kind = ArtworkKind.THUMB,
                        width = 960,
                        serverId = "srv-jf",
                        preferredFormat = ImageOutputFormat.WEBP,
                    ).shouldBeRight()
                service
                    .getMediaArtwork(
                        principal = artworkAdmin,
                        ratingKey = "jf-reuse",
                        kind = ArtworkKind.THUMB,
                        width = 1280,
                        serverId = "srv-jf",
                        preferredFormat = ImageOutputFormat.JPEG,
                    ).shouldBeRight()

                upstreamFetches.get() shouldBe 1
                transcodeCalls.get() shouldBe 5
            } finally {
                service.close()
            }
        }

        test("MediaArtworkProxy uses typed UpstreamFailureReason and ImageScalingCapability instead of regex for resized fallback") {
            val transcoder =
                object : ImageTranscoder {
                    override val isAvailable: Boolean = true

                    override suspend fun transcode(
                        input: ByteArray,
                        maxWidth: Int?,
                        maxHeight: Int?,
                        format: ImageOutputFormat,
                        quality: Int,
                    ): Either<MiruError, TranscodedImage> =
                        TranscodedImage(byteArrayOf(1, 2, 3), format.contentType, 320, 480).right()
                }

            // 1. TIMEOUT / NETWORK_ERROR / RATE_LIMITED / SERVER_ERROR never trigger a second resized upstream request
            val nonRetryableReasons =
                listOf(
                    UpstreamFailureReason.TIMEOUT,
                    UpstreamFailureReason.NETWORK_ERROR,
                    UpstreamFailureReason.RATE_LIMITED,
                    UpstreamFailureReason.SERVER_ERROR,
                )
            for (reason in nonRetryableReasons) {
                val adapter = mockk<FullMediaServerAdapter>(relaxed = true)
                every { adapter.serverType } returns "plex"
                every { adapter.imageScaling } returns adapter
                every { adapter.mediaArtworkPath("rk-1", false) } returns "/library/metadata/rk-1/thumb"
                coEvery { adapter.fetchArtwork("/library/metadata/rk-1/thumb", null, null) } returns
                    MiruError.UpstreamUnavailable("plex", "upstream timeout", reason = reason).left()

                val svc =
                    ArtworkProxyService(
                        adapterResolver = ServerAdapterResolver.single(adapter, serverId = "srv-1"),
                        userRepository = mockk(relaxed = true),
                        imageTranscoder = transcoder,
                    )
                try {
                    svc
                        .getMediaArtwork(
                            principal = artworkAdmin,
                            ratingKey = "rk-1",
                            kind = ArtworkKind.THUMB,
                            width = 320,
                            serverId = "srv-1",
                            preferredFormat = ImageOutputFormat.WEBP,
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    coVerify(exactly = 1) { adapter.fetchArtwork("/library/metadata/rk-1/thumb", null, null) }
                    coVerify(exactly = 0) { adapter.fetchArtwork("/library/metadata/rk-1/thumb", 320, any()) }
                } finally {
                    svc.close()
                }
            }

            // 2. PAYLOAD_TOO_LARGE on an adapter WITHOUT ImageScalingCapability (e.g. Silo) does NOT retry resized
            val noScaleAdapter = mockk<MediaServerAdapter>(relaxed = true)
            every { noScaleAdapter.serverType } returns "silo"
            every { noScaleAdapter.imageScaling } returns null
            every { noScaleAdapter.mediaArtworkPath("silo-big", false) } returns "/api/v2/item-posters/silo-big"
            coEvery { noScaleAdapter.fetchArtwork("/api/v2/item-posters/silo-big", null, null) } returns
                MiruError.UpstreamUnavailable("silo", "too big", reason = UpstreamFailureReason.PAYLOAD_TOO_LARGE).left()

            val noScaleSvc =
                ArtworkProxyService(
                    adapterResolver = ServerAdapterResolver.single(noScaleAdapter, serverId = "srv-silo"),
                    userRepository = mockk(relaxed = true),
                    imageTranscoder = transcoder,
                )
            try {
                noScaleSvc
                    .getMediaArtwork(
                        principal = artworkAdmin,
                        ratingKey = "silo-big",
                        kind = ArtworkKind.THUMB,
                        width = 320,
                        serverId = "srv-silo",
                        preferredFormat = ImageOutputFormat.WEBP,
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                coVerify(exactly = 0) { noScaleAdapter.fetchArtwork("/api/v2/item-posters/silo-big", 320, any()) }
            } finally {
                noScaleSvc.close()
            }

            // 3. PAYLOAD_TOO_LARGE on an adapter WITH ImageScalingCapability DOES fall back to server-scaled fetch
            val scaleAdapter = mockk<FullMediaServerAdapter>(relaxed = true)
            every { scaleAdapter.serverType } returns "plex"
            every { scaleAdapter.imageScaling } returns scaleAdapter
            every { scaleAdapter.scaleMode } returns ImageScaleMode.TRANSCODE_PROXY
            every { scaleAdapter.mediaArtworkPath("plex-big", false) } returns "/library/metadata/plex-big/thumb"
            coEvery { scaleAdapter.fetchArtwork("/library/metadata/plex-big/thumb", null, null) } returns
                MiruError.UpstreamUnavailable("plex", "exceeds 8MB", reason = UpstreamFailureReason.PAYLOAD_TOO_LARGE).left()
            coEvery { scaleAdapter.fetchArtwork("/library/metadata/plex-big/thumb", 320, null) } returns
                ArtworkData(byteArrayOf(9, 8, 7), "image/jpeg").right()

            val scaleSvc =
                ArtworkProxyService(
                    adapterResolver = ServerAdapterResolver.single(scaleAdapter, serverId = "srv-plex"),
                    userRepository = mockk(relaxed = true),
                    imageTranscoder = transcoder,
                )
            try {
                scaleSvc
                    .getMediaArtwork(
                        principal = artworkAdmin,
                        ratingKey = "plex-big",
                        kind = ArtworkKind.THUMB,
                        width = 320,
                        serverId = "srv-plex",
                        preferredFormat = ImageOutputFormat.WEBP,
                    ).shouldBeRight()
                coVerify(exactly = 1) { scaleAdapter.fetchArtwork("/library/metadata/plex-big/thumb", 320, null) }
            } finally {
                scaleSvc.close()
            }
        }

        test("supervised ArtworkSingleflight isolates caller disconnect from coalesced peers and closes cleanly") {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val fetchCalls = AtomicInteger(0)

            val adapter = mockk<MediaServerAdapter>(relaxed = true)
            every { adapter.serverType } returns "plex"
            every { adapter.mediaArtworkPath("rk-sf", false) } returns "/library/metadata/rk-sf/thumb"
            coEvery { adapter.fetchArtwork("/library/metadata/rk-sf/thumb", 320, null) } coAnswers {
                fetchCalls.incrementAndGet()
                entered.complete(Unit)
                release.await()
                ArtworkData(byteArrayOf(5, 6, 7), "image/jpeg").right()
            }

            val service =
                ArtworkProxyService(
                    adapterResolver = ServerAdapterResolver.single(adapter, serverId = "srv-1"),
                    userRepository = mockk(relaxed = true),
                    cache = BoundedArtworkCache(),
                )
            service.isSingleflightScopeActive.shouldBeTrue()

            coroutineScope {
                val callerA =
                    async {
                        service.getMediaArtwork(artworkAdmin, "rk-sf", ArtworkKind.THUMB, width = 320, serverId = "srv-1")
                    }
                withTimeout(2.seconds) { entered.await() }
                val callerB =
                    async {
                        service.getMediaArtwork(artworkAdmin, "rk-sf", ArtworkKind.THUMB, width = 320, serverId = "srv-1")
                    }

                // Caller A disconnects mid-flight; supervised scope keeps upstream fetch alive for Caller B
                callerA.cancelAndJoin()
                release.complete(Unit)

                val peerResult = withTimeout(2.seconds) { callerB.await() }.shouldBeRight()
                peerResult.bytes shouldBe byteArrayOf(5, 6, 7)
                fetchCalls.get() shouldBe 1
            }

            service.close()
            service.isSingleflightScopeActive.shouldBeFalse()
        }

        test("NativeImageTranscoder emits structured panic and pixel-bomb logs and bounded ImageTranscodeMetricsListener events") {
            val logbackLogger = LoggerFactory.getLogger(NativeImageTranscoder::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logbackLogger.addAppender(appender)

            val recordedSuccess = CopyOnWriteArrayList<ImageOutputFormat>()
            val recordedFailures = CopyOnWriteArrayList<Pair<ImageOutputFormat, ImageTranscodeFailureReason>>()
            val metrics =
                object : ImageTranscodeMetricsListener {
                    override fun onSuccess(
                        format: ImageOutputFormat,
                        durationNanos: Long,
                    ) {
                        recordedSuccess += format
                    }

                    override fun onFailure(
                        format: ImageOutputFormat,
                        reason: ImageTranscodeFailureReason,
                        durationNanos: Long,
                    ) {
                        recordedFailures += format to reason
                    }
                }

            try {
                // 1. Success
                val okTranscoder =
                    NativeImageTranscoder(
                        kernel = NativeResizeKernel { NativeResizeOutcome.Success(byteArrayOf(1, 2, 3), 100, 100) },
                        metricsListener = metrics,
                    )
                okTranscoder.transcode(byteArrayOf(9), 100, 100, ImageOutputFormat.WEBP, 80).shouldBeRight()
                recordedSuccess shouldBe listOf(ImageOutputFormat.WEBP)

                // 2. Pixel bomb (NATIVE_ERR_DIMENSIONS_EXCEEDED) -> WARN log + DIMENSIONS_EXCEEDED metric
                val bombTranscoder =
                    NativeImageTranscoder(
                        kernel = NativeResizeKernel { NativeResizeOutcome.Failure(NATIVE_ERR_DIMENSIONS_EXCEEDED) },
                        metricsListener = metrics,
                    )
                bombTranscoder
                    .transcode(byteArrayOf(9), 100, 100, ImageOutputFormat.WEBP, 80)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                // 3. Internal panic (NATIVE_ERR_INTERNAL_PANIC) -> ERROR log + INTERNAL_PANIC metric
                val panicTranscoder =
                    NativeImageTranscoder(
                        kernel = NativeResizeKernel { NativeResizeOutcome.Failure(NATIVE_ERR_INTERNAL_PANIC) },
                        metricsListener = metrics,
                    )
                panicTranscoder
                    .transcode(byteArrayOf(9), 100, 100, ImageOutputFormat.JPEG, 80)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.InternalError>()

                // 4. Thrown native exception -> ERROR log + INTERNAL_PANIC metric
                val throwTranscoder =
                    NativeImageTranscoder(
                        kernel = NativeResizeKernel { throw IllegalStateException("ffi crash") },
                        metricsListener = metrics,
                    )
                throwTranscoder
                    .transcode(byteArrayOf(9), 100, 100, ImageOutputFormat.WEBP, 80)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.InternalError>()

                // 5. Decode / resize / encode / corrupt / invalid_args / unexpected errors
                val errorCodes =
                    listOf(
                        NATIVE_ERR_INVALID_ARGS to ImageTranscodeFailureReason.INVALID_ARGS,
                        NATIVE_ERR_UNSUPPORTED_OR_CORRUPT to ImageTranscodeFailureReason.CORRUPT_OR_UNSUPPORTED,
                        NATIVE_ERR_DECODE_FAILED to ImageTranscodeFailureReason.DECODE_FAILED,
                        NATIVE_ERR_RESIZE_FAILED to ImageTranscodeFailureReason.RESIZE_FAILED,
                        NATIVE_ERR_ENCODE_FAILED to ImageTranscodeFailureReason.ENCODE_FAILED,
                        -99 to ImageTranscodeFailureReason.UNEXPECTED_ERROR,
                    )
                for ((code, _) in errorCodes) {
                    NativeImageTranscoder(
                        kernel = NativeResizeKernel { NativeResizeOutcome.Failure(code) },
                        metricsListener = metrics,
                    ).transcode(byteArrayOf(9), 100, 100, ImageOutputFormat.WEBP, 80).shouldBeLeft()
                }

                val reasons = recordedFailures.map { it.second }
                reasons shouldContain ImageTranscodeFailureReason.DIMENSIONS_EXCEEDED
                reasons shouldContain ImageTranscodeFailureReason.INTERNAL_PANIC
                reasons shouldContain ImageTranscodeFailureReason.INVALID_ARGS
                reasons shouldContain ImageTranscodeFailureReason.CORRUPT_OR_UNSUPPORTED
                reasons shouldContain ImageTranscodeFailureReason.DECODE_FAILED
                reasons shouldContain ImageTranscodeFailureReason.RESIZE_FAILED
                reasons shouldContain ImageTranscodeFailureReason.ENCODE_FAILED
                reasons shouldContain ImageTranscodeFailureReason.UNEXPECTED_ERROR

                val errorLogs = appender.list.filter { it.level == Level.ERROR }
                val warnLogs = appender.list.filter { it.level == Level.WARN }
                errorLogs.any { it.formattedMessage.contains("panicked") }.shouldBeTrue()
                errorLogs.any { it.formattedMessage.contains("threw unexpected exception") }.shouldBeTrue()
                warnLogs.any { it.formattedMessage.contains("pixel bomb") }.shouldBeTrue()
            } finally {
                logbackLogger.detachAppender(appender)
                appender.stop()
            }
        }

        test("L4: ArtworkSingleflight does not spin-retry when fetch fails with TimeoutCancellationException") {
            val cache = TieredArtworkCache(l1 = BoundedArtworkCache())
            val singleflight = ArtworkSingleflight(tieredCache = cache)
            val fetchAttempts = AtomicInteger(0)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()

            try {
                // Coalesced owner + waiter both receive TimeoutCancellationException after a single fetch attempt
                coroutineScope {
                    val owner =
                        async {
                            shouldThrow<TimeoutCancellationException> {
                                singleflight.coalesceOriginal("orig:timeout") {
                                    fetchAttempts.incrementAndGet()
                                    entered.complete(Unit)
                                    release.await()
                                    withTimeout(15.milliseconds) {
                                        delay(5.seconds)
                                    }
                                    ArtworkData(byteArrayOf(1), "image/jpeg").right()
                                }
                            }
                        }
                    withTimeout(2.seconds) { entered.await() }
                    val waiter =
                        async {
                            shouldThrow<TimeoutCancellationException> {
                                singleflight.coalesceOriginal("orig:timeout") {
                                    fetchAttempts.incrementAndGet()
                                    ArtworkData(byteArrayOf(2), "image/jpeg").right()
                                }
                            }
                        }
                    delay(20.milliseconds)
                    release.complete(Unit)
                    owner.await()
                    waiter.await()
                }
                fetchAttempts.get() shouldBe 1

                // Cached path also propagates TimeoutCancellationException without spin-retrying
                val cachedAttempts = AtomicInteger(0)
                shouldThrow<TimeoutCancellationException> {
                    singleflight.coalesceCached(
                        key = "cache:timeout",
                        notFoundResource = "Artwork",
                        notFoundId = "rk-timeout",
                    ) {
                        cachedAttempts.incrementAndGet()
                        withTimeout(10.milliseconds) {
                            delay(5.seconds)
                        }
                        error("unreachable")
                    }
                }
                cachedAttempts.get() shouldBe 1
            } finally {
                singleflight.close()
                cache.close()
            }
        }

        test("ARTWORK_CACHE_MAX_MB=0 disables both tieredCache L1 and originalCache, and scales/caps when > 0") {
            val disabledCfg = ArtworkCacheConfig(maxMegabytes = 0, diskMaxMegabytes = 0)
            val appConfig =
                AppConfig(
                    server = ServerConfig(host = "127.0.0.1", port = 8080),
                    database = DatabaseConfig.Sqlite(":memory:"),
                    session = SessionConfig(),
                    auth = AuthConfig(),
                    artworkCache = disabledCfg,
                )
            val tiered = TieredArtworkCache.fromConfig(appConfig)
            val runtimeOpts = ArtworkProxyRuntimeOptions.fromConfig(disabledCfg)

            tiered.l1.maxBytes shouldBe 0L
            runtimeOpts.originalCache.maxBytes shouldBe 0L

            // Proportional/capped sizing when > 0
            ArtworkProxyRuntimeOptions.fromConfig(ArtworkCacheConfig(maxMegabytes = 4)).originalCache.maxBytes shouldBe
                BoundedArtworkCache.megabytes(4)
            ArtworkProxyRuntimeOptions.fromConfig(ArtworkCacheConfig(maxMegabytes = 16)).originalCache.maxBytes shouldBe
                BoundedArtworkCache.megabytes(16)
            ArtworkProxyRuntimeOptions.fromConfig(ArtworkCacheConfig(maxMegabytes = 128)).originalCache.maxBytes shouldBe
                BoundedArtworkCache.megabytes(16)

            val rawOriginal = ByteArray(1_024) { 0x22 }
            val upstreamFetches = AtomicInteger(0)
            val adapter = mockk<FullMediaServerAdapter>(relaxed = true)
            every { adapter.serverType } returns "jellyfin"
            every { adapter.imageScaling } returns adapter
            every { adapter.mediaArtworkPath("rk-nocache", false) } returns "/Items/rk-nocache/Images/Primary"
            coEvery { adapter.fetchArtwork("/Items/rk-nocache/Images/Primary", null, null) } coAnswers {
                upstreamFetches.incrementAndGet()
                ArtworkData(rawOriginal, "image/jpeg").right()
            }
            val transcoder =
                object : ImageTranscoder {
                    override val isAvailable: Boolean = true

                    override suspend fun transcode(
                        input: ByteArray,
                        maxWidth: Int?,
                        maxHeight: Int?,
                        format: ImageOutputFormat,
                        quality: Int,
                    ): Either<MiruError, TranscodedImage> =
                        TranscodedImage("out-${maxWidth ?: 0}".toByteArray(), format.contentType, maxWidth ?: 320, 480).right()
                }
            val service =
                ArtworkProxyService(
                    adapterResolver = ServerAdapterResolver.single(adapter, serverId = "srv-jf"),
                    userRepository = mockk(relaxed = true),
                    imageTranscoder = transcoder,
                    tieredCache = tiered,
                    runtimeOptions = runtimeOpts,
                )
            try {
                service.originalCacheMaxBytes shouldBe 0L
                service
                    .getMediaArtwork(
                        principal = artworkAdmin,
                        ratingKey = "rk-nocache",
                        kind = ArtworkKind.THUMB,
                        width = 160,
                        serverId = "srv-jf",
                        preferredFormat = ImageOutputFormat.WEBP,
                    ).shouldBeRight()
                service
                    .getMediaArtwork(
                        principal = artworkAdmin,
                        ratingKey = "rk-nocache",
                        kind = ArtworkKind.THUMB,
                        width = 640,
                        serverId = "srv-jf",
                        preferredFormat = ImageOutputFormat.WEBP,
                    ).shouldBeRight()

                // Neither tiered L1 nor originalCache retained anything -> 2 upstream fetches
                tiered.l1.entryCount() shouldBe 0
                service.originalCacheEntryCount shouldBe 0
                upstreamFetches.get() shouldBe 2
            } finally {
                service.close()
                tiered.close()
            }
        }

        test("ArtworkSingleflight isolates follower cancellation, propagates leader errors/cancellations, and cleans up inFlight") {
            val cache = TieredArtworkCache(l1 = BoundedArtworkCache())
            val singleflight = ArtworkSingleflight(tieredCache = cache)
            try {
                // 1. Follower cancellation does not cancel leader or sibling follower
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val fetchCalls = AtomicInteger(0)
                coroutineScope {
                    val leader =
                        async {
                            singleflight.coalesceOriginal("orig:follower-cancel") {
                                fetchCalls.incrementAndGet()
                                entered.complete(Unit)
                                release.await()
                                ArtworkData(byteArrayOf(7, 8, 9), "image/jpeg").right()
                            }
                        }
                    withTimeout(2.seconds) { entered.await() }
                    val cancelledFollower =
                        async {
                            singleflight.coalesceOriginal("orig:follower-cancel") {
                                fetchCalls.incrementAndGet()
                                ArtworkData(byteArrayOf(0), "image/jpeg").right()
                            }
                        }
                    val survivingFollower =
                        async {
                            singleflight.coalesceOriginal("orig:follower-cancel") {
                                fetchCalls.incrementAndGet()
                                ArtworkData(byteArrayOf(0), "image/jpeg").right()
                            }
                        }
                    delay(20.milliseconds)
                    cancelledFollower.cancelAndJoin()
                    release.complete(Unit)

                    leader.await().shouldBeRight().bytes shouldBe byteArrayOf(7, 8, 9)
                    survivingFollower.await().shouldBeRight().bytes shouldBe byteArrayOf(7, 8, 9)
                }
                fetchCalls.get() shouldBe 1
                singleflight.inFlightCount() shouldBe 0

                // 2. Leader runtime exception propagates to both leader and follower without hanging and cleans up slot
                val errEntered = CompletableDeferred<Unit>()
                val errRelease = CompletableDeferred<Unit>()
                coroutineScope {
                    val leader =
                        async {
                            shouldThrow<IllegalStateException> {
                                singleflight.coalesceOriginal("orig:leader-boom") {
                                    errEntered.complete(Unit)
                                    errRelease.await()
                                    throw IllegalStateException("upstream boom")
                                }
                            }
                        }
                    withTimeout(2.seconds) { errEntered.await() }
                    val follower =
                        async {
                            shouldThrow<IllegalStateException> {
                                singleflight.coalesceOriginal("orig:leader-boom") {
                                    ArtworkData(byteArrayOf(1), "image/jpeg").right()
                                }
                            }
                        }
                    delay(20.milliseconds)
                    errRelease.complete(Unit)
                    leader.await().message shouldBe "upstream boom"
                    follower.await().message shouldBe "upstream boom"
                }
                singleflight.inFlightCount() shouldBe 0

                // Subsequent request on same key succeeds after leader failure cleanup
                val recovered =
                    singleflight
                        .coalesceOriginal("orig:leader-boom") {
                            ArtworkData(byteArrayOf(4, 2), "image/jpeg").right()
                        }.shouldBeRight()
                recovered.bytes shouldBe byteArrayOf(4, 2)
                singleflight.inFlightCount() shouldBe 0

                // 3. Leader internal CancellationException while scope active lets follower retry cleanly
                val cancelEntered = CompletableDeferred<Unit>()
                val cancelRelease = CompletableDeferred<Unit>()
                val attempts = AtomicInteger(0)
                coroutineScope {
                    val leader =
                        async {
                            shouldThrow<CancellationException> {
                                singleflight.coalesceOriginal("orig:inner-cancel") {
                                    attempts.incrementAndGet()
                                    cancelEntered.complete(Unit)
                                    cancelRelease.await()
                                    throw CancellationException("transient inner cancel")
                                }
                            }
                        }
                    withTimeout(2.seconds) { cancelEntered.await() }
                    val follower =
                        async {
                            singleflight.coalesceOriginal("orig:inner-cancel") {
                                attempts.incrementAndGet()
                                ArtworkData(byteArrayOf(9, 9), "image/jpeg").right()
                            }
                        }
                    delay(20.milliseconds)
                    cancelRelease.complete(Unit)
                    leader.await()
                    follower.await().shouldBeRight().bytes shouldBe byteArrayOf(9, 9)
                }
                attempts.get() shouldBe 2
                singleflight.inFlightCount() shouldBe 0

                // 4. Closing singleflight cancels active flights and wakes waiting followers cleanly
                val closeEntered = CompletableDeferred<Unit>()
                coroutineScope {
                    val leader =
                        async {
                            shouldThrow<CancellationException> {
                                singleflight.coalesceOriginal("orig:close-flight") {
                                    closeEntered.complete(Unit)
                                    CompletableDeferred<Unit>().await()
                                    ArtworkData(byteArrayOf(1), "image/jpeg").right()
                                }
                            }
                        }
                    withTimeout(2.seconds) { closeEntered.await() }
                    val follower =
                        async {
                            shouldThrow<CancellationException> {
                                singleflight.coalesceOriginal("orig:close-flight") {
                                    ArtworkData(byteArrayOf(2), "image/jpeg").right()
                                }
                            }
                        }
                    delay(20.milliseconds)
                    singleflight.close()
                    withTimeout(2.seconds) {
                        leader.await()
                        follower.await()
                    }
                }
                singleflight.inFlightCount() shouldBe 0

                // Calling on already-closed singleflight fails fast without hanging or leaking inFlight
                shouldThrow<CancellationException> {
                    withTimeout(2.seconds) {
                        singleflight.coalesceOriginal("orig:after-close") {
                            ArtworkData(byteArrayOf(1), "image/jpeg").right()
                        }
                    }
                }
                singleflight.inFlightCount() shouldBe 0
            } finally {
                singleflight.close()
                cache.close()
            }
        }

        test("MediaArtworkProxy multi-server L1 warm hit enforces unique ownership, RBAC, and duplicate ratingKey disambiguation") {
            val tempDir = Files.createTempDirectory("miru-mru350-multiserver-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(tempDir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(db)
                val userRepo = ExposedUserRepository(db)
                val rawLibraryRepo = ExposedLibraryRepository(db)
                val dbSectionLookups = AtomicInteger(0)
                val countingLibraryRepo =
                    object : LibraryRepository by rawLibraryRepo {
                        override suspend fun findSectionKeysByRatingKey(ratingKey: String) =
                            rawLibraryRepo.findSectionKeysByRatingKey(ratingKey).also { dbSectionLookups.incrementAndGet() }
                    }

                serverRepo
                    .upsert(MediaServerRecord("srv-1", "Plex 1", "plex", "m-1", "http://plex1:32400", createdAtMs = 1L, updatedAtMs = 1L))
                    .shouldBeRight()
                serverRepo
                    .upsert(MediaServerRecord("srv-2", "Plex 2", "plex", "m-2", "http://plex2:32400", createdAtMs = 1L, updatedAtMs = 1L))
                    .shouldBeRight()
                userRepo.upsert(UserRecord("u-alice", "srv-1", "ext-alice", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                userRepo.upsert(UserRecord("u-bob", "srv-2", "ext-bob", "bob", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()

                rawLibraryRepo
                    .upsertSection(LibrarySectionRecord("srv-1", "sec-1", "Movies 1", "movie", 1, updatedAtMs = 1L))
                    .shouldBeRight()
                rawLibraryRepo
                    .upsertSection(LibrarySectionRecord("srv-2", "sec-2", "Movies 2", "movie", 1, updatedAtMs = 1L))
                    .shouldBeRight()
                rawLibraryRepo
                    .replaceUserLibraryAccess(
                        "srv-1",
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-1",
                                externalUserId = "ext-alice",
                                allLibraries = false,
                                sectionKeys = setOf("sec-1"),
                                updatedAtMs = 1L,
                            ),
                        ),
                    ).shouldBeRight()
                rawLibraryRepo
                    .replaceUserLibraryAccess(
                        "srv-2",
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-2",
                                externalUserId = "ext-bob",
                                allLibraries = false,
                                sectionKeys = setOf("sec-2"),
                                updatedAtMs = 1L,
                            ),
                        ),
                    ).shouldBeRight()

                // rk-only-2 lives uniquely on srv-2; 12345 exists on BOTH srv-1 and srv-2
                rawLibraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord("srv-2", "rk-only-2", "sec-2", "movie", "Only On 2", addedAtMs = 1L, updatedAtMs = 1L),
                            MediaItemCacheRecord("srv-1", "12345", "sec-1", "movie", "Movie One", addedAtMs = 1L, updatedAtMs = 1L),
                            MediaItemCacheRecord("srv-2", "12345", "sec-2", "movie", "Movie Two", addedAtMs = 1L, updatedAtMs = 1L),
                        ),
                    ).shouldBeRight()

                val srv1Bytes = "srv1-artwork".toByteArray()
                val srv2Bytes = "srv2-artwork".toByteArray()
                val srv2UniqueBytes = "srv2-unique-artwork".toByteArray()
                val srv1Fetches = AtomicInteger(0)
                val srv2Fetches = AtomicInteger(0)

                val adapter1 = mockk<MediaServerAdapter>(relaxed = true)
                every { adapter1.serverType } returns "plex"
                every { adapter1.mediaArtworkPath(any(), any()) } answers { "/library/metadata/${firstArg<String>()}/thumb" }
                coEvery { adapter1.fetchArtwork("/library/metadata/12345/thumb", any(), any()) } coAnswers {
                    srv1Fetches.incrementAndGet()
                    ArtworkData(srv1Bytes, "image/jpeg").right()
                }
                coEvery { adapter1.fetchArtwork("/library/metadata/rk-only-2/thumb", any(), any()) } returns
                    MiruError.NotFound("Artwork", "rk-only-2").left()

                val adapter2 = mockk<MediaServerAdapter>(relaxed = true)
                every { adapter2.serverType } returns "plex"
                every { adapter2.mediaArtworkPath(any(), any()) } answers { "/library/metadata/${firstArg<String>()}/thumb" }
                coEvery { adapter2.fetchArtwork("/library/metadata/12345/thumb", any(), any()) } coAnswers {
                    srv2Fetches.incrementAndGet()
                    ArtworkData(srv2Bytes, "image/jpeg").right()
                }
                coEvery { adapter2.fetchArtwork("/library/metadata/rk-only-2/thumb", any(), any()) } coAnswers {
                    srv2Fetches.incrementAndGet()
                    ArtworkData(srv2UniqueBytes, "image/jpeg").right()
                }

                val resolver =
                    ServerAdapterResolver.of(
                        adapterForServer = { sid ->
                            when (sid) {
                                "srv-1" -> adapter1
                                "srv-2" -> adapter2
                                else -> null
                            }
                        },
                        activeServerAdapters = { listOf("srv-1" to adapter1, "srv-2" to adapter2) },
                    )
                val checker = MediaSectionAccessChecker(libraryRepository = countingLibraryRepo, adapterResolver = resolver)
                val metricEvents = CopyOnWriteArrayList<Pair<ArtworkCacheTier, ArtworkCacheLookupResult>>()
                val tiered =
                    TieredArtworkCache(
                        l1 = BoundedArtworkCache(maxBytes = 1024L * 1024L),
                        metricsListener = { tier, result -> metricEvents += tier to result },
                    )
                val service =
                    ArtworkProxyService(
                        adapterResolver = resolver,
                        userRepository = userRepo,
                        libraryRepository = countingLibraryRepo,
                        sectionAccessChecker = checker,
                        tieredCache = tiered,
                    )
                val alice = MiruPrincipal("acc-alice", "alice", null, MiruRole.USER, setOf("u-alice"), AuthSource.SESSION_COOKIE)
                val bob = MiruPrincipal("acc-bob", "bob", null, MiruRole.USER, setOf("u-bob"), AuthSource.SESSION_COOKIE)

                try {
                    // 1. Warm rk-only-2 on srv-2 via explicit serverId
                    service.getMediaArtwork(artworkAdmin, "rk-only-2", ArtworkKind.THUMB, serverId = "srv-2").shouldBeRight().bytes shouldBe
                        srv2UniqueBytes
                    srv2Fetches.get() shouldBe 1
                    metricEvents.clear()
                    dbSectionLookups.set(0)

                    // 2. Admin omits serverId -> unique DB owner srv-2 serves L1 warm hit (0 upstream fetches)
                    service.getMediaArtwork(artworkAdmin, "rk-only-2", ArtworkKind.THUMB, serverId = null).shouldBeRight().bytes shouldBe
                        srv2UniqueBytes
                    srv1Fetches.get() shouldBe 0
                    srv2Fetches.get() shouldBe 1
                    dbSectionLookups.get() shouldBe 1
                    metricEvents shouldBe listOf(ArtworkCacheTier.L1 to ArtworkCacheLookupResult.HIT)
                    metricEvents.clear()

                    // Second warm call uses dbSectionKeysCache -> 0 additional DB queries
                    service.getMediaArtwork(artworkAdmin, "rk-only-2", ArtworkKind.THUMB, serverId = null).shouldBeRight().bytes shouldBe
                        srv2UniqueBytes
                    dbSectionLookups.get() shouldBe 1

                    // 3. Authorized user Bob omits serverId -> per-server RBAC passes and serves L1 warm hit
                    service.getMediaArtwork(bob, "rk-only-2", ArtworkKind.THUMB, serverId = null).shouldBeRight().bytes shouldBe
                        srv2UniqueBytes
                    srv2Fetches.get() shouldBe 1

                    // 4. Unauthorized user Alice omits serverId -> MUST be Forbidden (never receives srv-2 artwork)
                    service
                        .getMediaArtwork(alice, "rk-only-2", ArtworkKind.THUMB, serverId = null)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Forbidden>()

                    // 5. Duplicate ratingKey "12345": warm ONLY srv-2 first, leaving srv-1 cold
                    service.getMediaArtwork(artworkAdmin, "12345", ArtworkKind.THUMB, serverId = "srv-2").shouldBeRight().bytes shouldBe
                        srv2Bytes
                    srv1Fetches.get() shouldBe 0
                    srv2Fetches.get() shouldBe 2

                    // Alice (allowed ONLY srv-1) omits serverId -> MUST NOT receive srv-2's cached artwork; fetches srv-1
                    service.getMediaArtwork(alice, "12345", ArtworkKind.THUMB, serverId = null).shouldBeRight().bytes shouldBe srv1Bytes
                    srv1Fetches.get() shouldBe 1

                    // Now BOTH srv-1 and srv-2 are warm in L1:
                    // Bob (allowed ONLY srv-2) omits serverId -> unique accessible owner srv-2 serves L1 warm hit (0 upstream)
                    service.getMediaArtwork(bob, "12345", ArtworkKind.THUMB, serverId = null).shouldBeRight().bytes shouldBe srv2Bytes
                    srv1Fetches.get() shouldBe 1
                    srv2Fetches.get() shouldBe 2

                    // Alice (allowed ONLY srv-1) omits serverId -> unique accessible owner srv-1 serves L1 warm hit (0 upstream)
                    service.getMediaArtwork(alice, "12345", ArtworkKind.THUMB, serverId = null).shouldBeRight().bytes shouldBe srv1Bytes
                    srv1Fetches.get() shouldBe 1
                    srv2Fetches.get() shouldBe 2

                    // Admin with ambiguous duplicate ratingKey (only srv-2 warm after clearing srv-1):
                    // MUST NOT blindly return srv-2 when srv-1 also owns "12345"
                    tiered.l1.clear()
                    service.getMediaArtwork(artworkAdmin, "12345", ArtworkKind.THUMB, serverId = "srv-2").shouldBeRight().bytes shouldBe
                        srv2Bytes
                    srv2Fetches.get() shouldBe 3
                    val adminAmbiguous = service.getMediaArtwork(artworkAdmin, "12345", ArtworkKind.THUMB, serverId = null).shouldBeRight()
                    adminAmbiguous.bytes shouldBe srv1Bytes
                    srv1Fetches.get() shouldBe 2
                } finally {
                    service.close()
                    tiered.close()
                }
            } finally {
                db.close()
                tempDir.toFile().deleteRecursively()
            }
        }

        test("MediaArtworkProxy unsynced multi-server L1 probe requires unique hit with all sibling servers negatively ruled out") {
            val srv1Bytes = "unsynced-1".toByteArray()
            val srv2Bytes = "unsynced-2".toByteArray()
            val srv1Fetches = AtomicInteger(0)
            val srv2Fetches = AtomicInteger(0)

            val adapter1 = mockk<MediaServerAdapter>(relaxed = true)
            every { adapter1.serverType } returns "plex"
            every { adapter1.mediaArtworkPath(any(), any()) } answers { "/library/metadata/${firstArg<String>()}/thumb" }
            coEvery { adapter1.fetchArtwork("/library/metadata/rk-neg-1/thumb", any(), any()) } coAnswers {
                srv1Fetches.incrementAndGet()
                MiruError.NotFound("Artwork", "rk-neg-1").left()
            }
            coEvery { adapter1.fetchArtwork("/library/metadata/rk-both/thumb", any(), any()) } coAnswers {
                srv1Fetches.incrementAndGet()
                ArtworkData(srv1Bytes, "image/jpeg").right()
            }

            val adapter2 = mockk<MediaServerAdapter>(relaxed = true)
            every { adapter2.serverType } returns "plex"
            every { adapter2.mediaArtworkPath(any(), any()) } answers { "/library/metadata/${firstArg<String>()}/thumb" }
            coEvery { adapter2.fetchArtwork("/library/metadata/rk-neg-1/thumb", any(), any()) } coAnswers {
                srv2Fetches.incrementAndGet()
                ArtworkData(srv2Bytes, "image/jpeg").right()
            }
            coEvery { adapter2.fetchArtwork("/library/metadata/rk-both/thumb", any(), any()) } coAnswers {
                srv2Fetches.incrementAndGet()
                ArtworkData(srv2Bytes, "image/jpeg").right()
            }

            val resolver =
                ServerAdapterResolver.of(
                    adapterForServer = { sid -> if (sid == "srv-1") adapter1 else adapter2 },
                    activeServerAdapters = { listOf("srv-1" to adapter1, "srv-2" to adapter2) },
                )
            val metricEvents = CopyOnWriteArrayList<Pair<ArtworkCacheTier, ArtworkCacheLookupResult>>()
            val tiered =
                TieredArtworkCache(
                    l1 = BoundedArtworkCache(maxBytes = 1024L * 1024L, negativeTtlMs = 60_000L),
                    metricsListener = { tier, result -> metricEvents += tier to result },
                )
            val service =
                ArtworkProxyService(
                    adapterResolver = resolver,
                    userRepository = mockk(relaxed = true),
                    libraryRepository = null,
                    tieredCache = tiered,
                )
            try {
                // 1. Unscoped fetch caches NegativeHit on srv-1 and Hit on srv-2
                service.getMediaArtwork(artworkAdmin, "rk-neg-1", ArtworkKind.THUMB, serverId = null).shouldBeRight().bytes shouldBe
                    srv2Bytes
                srv1Fetches.get() shouldBe 1
                srv2Fetches.get() shouldBe 1
                metricEvents.clear()

                // 2. Subsequent unscoped fetch hits multi-server fast-path (srv-1 NegativeHit + srv-2 Hit) with exactly 1 L1 HIT metric
                service.getMediaArtwork(artworkAdmin, "rk-neg-1", ArtworkKind.THUMB, serverId = null).shouldBeRight().bytes shouldBe
                    srv2Bytes
                srv1Fetches.get() shouldBe 1
                srv2Fetches.get() shouldBe 1
                metricEvents shouldBe listOf(ArtworkCacheTier.L1 to ArtworkCacheLookupResult.HIT)

                // 3. If srv-2 is warmed via explicit serverId while srv-1 is Miss (not negatively ruled out),
                //    fast-path MUST NOT blindly return srv-2; normal path fetches srv-1
                service.getMediaArtwork(artworkAdmin, "rk-both", ArtworkKind.THUMB, serverId = "srv-2").shouldBeRight().bytes shouldBe
                    srv2Bytes
                srv1Fetches.get() shouldBe 1
                srv2Fetches.get() shouldBe 2

                service.getMediaArtwork(artworkAdmin, "rk-both", ArtworkKind.THUMB, serverId = null).shouldBeRight().bytes shouldBe
                    srv1Bytes
                srv1Fetches.get() shouldBe 2
            } finally {
                service.close()
                tiered.close()
            }
        }
    })
