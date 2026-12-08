package app.hononeko.miru.http

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopPreparing
import io.ktor.server.application.ApplicationStopping
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import java.util.concurrent.atomic.AtomicBoolean

private class SseShutdownController {
    private val lock = Any()
    private val appStopping = AtomicBoolean(false)

    @Volatile
    private var currentJob: CompletableJob = Job()

    fun current(): CompletableJob = currentJob

    fun cancelCurrent(markAppStopping: Boolean) {
        if (markAppStopping) {
            appStopping.set(true)
        }
        synchronized(lock) {
            currentJob.cancel()
        }
    }

    fun resetIfNotStopping() {
        if (appStopping.get()) return
        synchronized(lock) {
            if (!appStopping.get() && currentJob.isCancelled) {
                currentJob = Job()
            }
        }
    }
}

private val SseShutdownControllerKey = AttributeKey<SseShutdownController>("MiruSseShutdownJob")

/**
 * Returns the active SSE shutdown [CompletableJob] for this [Application], cancelling it when
 * shutdown begins (`ApplicationStopPreparing` on Netty, `ApplicationStopping` in Ktor/test hosts) or on leadership loss.
 */
fun Application.ensureSseShutdownJob(): CompletableJob =
    attributes.computeIfAbsent(SseShutdownControllerKey) {
        val controller = SseShutdownController()
        monitor.subscribe(ApplicationStopPreparing) {
            controller.cancelCurrent(markAppStopping = true)
        }
        monitor.subscribe(ApplicationStopping) {
            controller.cancelCurrent(markAppStopping = true)
        }
        controller
    }.current()

fun Application.cancelSseStreams() {
    attributes.getOrNull(SseShutdownControllerKey)?.cancelCurrent(markAppStopping = false)
}

fun Application.resetSseStreamsIfNotStopping() {
    attributes.getOrNull(SseShutdownControllerKey)?.resetIfNotStopping()
}
