package app.hononeko.miru.http

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopPreparing
import io.ktor.server.application.ApplicationStopping
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import java.util.concurrent.atomic.AtomicBoolean

class SseShutdownController {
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
 * Installs a pre-constructed [SseShutdownController] on this [Application] and binds its stop hooks
 * to Ktor lifecycle events so callers such as leader election can cancel/reset SSE streams directly
 * without retaining a back-reference to [Application].
 */
fun Application.installSseShutdownController(controller: SseShutdownController): SseShutdownController {
    attributes.put(SseShutdownControllerKey, controller)
    monitor.subscribe(ApplicationStopPreparing) {
        controller.cancelCurrent(markAppStopping = true)
    }
    monitor.subscribe(ApplicationStopping) {
        controller.cancelCurrent(markAppStopping = true)
    }
    return controller
}

/**
 * Returns the active SSE shutdown [CompletableJob] for this [Application], cancelling it when
 * shutdown begins (`ApplicationStopPreparing` on Netty, `ApplicationStopping` in Ktor/test hosts) or on leadership loss.
 */
fun Application.ensureSseShutdownJob(): CompletableJob {
    val existing = attributes.getOrNull(SseShutdownControllerKey)
    if (existing != null) {
        return existing.current()
    }
    return installSseShutdownController(SseShutdownController()).current()
}

fun Application.cancelSseStreams() {
    attributes.getOrNull(SseShutdownControllerKey)?.cancelCurrent(markAppStopping = false)
}

fun Application.resetSseStreamsIfNotStopping() {
    attributes.getOrNull(SseShutdownControllerKey)?.resetIfNotStopping()
}
