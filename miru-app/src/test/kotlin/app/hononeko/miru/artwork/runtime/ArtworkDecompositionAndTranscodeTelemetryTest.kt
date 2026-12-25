package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.FullMediaServerAdapter
import app.hononeko.miru.adapter.ImageScaleMode
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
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
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.persistence.repository.UserRepository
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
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
            every { adapter.supportsServerSideScaling } returns true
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
                every { adapter.supportsServerSideScaling } returns true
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
            every { scaleAdapter.supportsServerSideScaling } returns true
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
    })
