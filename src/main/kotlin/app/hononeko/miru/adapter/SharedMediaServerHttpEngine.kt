package app.hononeko.miru.adapter

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import java.time.Duration

internal const val DEFAULT_SHARED_CONNECT_TIMEOUT_MS = 10_000L

/**
 * Creates a hardened Ktor `Java` [HttpClientEngine] with transport-level redirects disabled
 * (`Redirect.NEVER`) and no `CookieHandler` configured so cookies can never bleed across servers.
 */
internal fun createHardenedMediaServerEngine(
    connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
): HttpClientEngine =
    Java.create {
        config {
            connectTimeout(Duration.ofMillis(connectTimeoutMs))
            followRedirects(java.net.http.HttpClient.Redirect.NEVER)
        }
    }

/**
 * Builds a hardened [HttpClient] that either borrows a caller-owned [engine] (so calling
 * `HttpClient.close()` tears down only the per-server wrapper without closing the shared engine) or
 * creates a client-owned hardened `Java` engine when [engine] is `null` (so standalone callers do
 * not leak selector threads when the client is closed).
 */
internal fun createHardenedMediaServerHttpClient(
    engine: HttpClientEngine? = null,
    connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
    configure: HttpClientConfig<*>.() -> Unit,
): HttpClient =
    if (engine != null) {
        HttpClient(engine) {
            configure()
        }
    } else {
        HttpClient(Java) {
            engine {
                config {
                    connectTimeout(Duration.ofMillis(connectTimeoutMs))
                    followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                }
            }
            configure()
        }
    }

/**
 * Lazily-initialized, process-shared [HttpClientEngine] for media server REST and WebSocket traffic.
 *
 * Security and lifecycle invariants:
 * - No `CookieHandler` is installed on the underlying `java.net.http.HttpClient` and no `HttpCookies`
 *   plugin is installed on per-server clients, preventing cookie leakage across media servers.
 * - Transport-level redirects are disabled (`Redirect.NEVER`) alongside Ktor's `followRedirects = false`.
 * - No credentials or default request headers are attached at the engine layer; each per-server
 *   adapter injects its own credentials only after [ServerOriginGuard] / origin validation.
 * - Per-server `HttpClient(sharedEngine.engine)` wrappers do not own this engine: closing one server's
 *   client or runtime leaves sibling servers and this shared engine fully operational. Only [close]
 *   (invoked on application shutdown) tears down the underlying engine.
 */
class SharedMediaServerHttpEngine(
    private val engineFactory: () -> HttpClientEngine = { createHardenedMediaServerEngine() },
) : AutoCloseable {
    private val lock = Any()

    @Volatile
    private var instance: HttpClientEngine? = null

    @Volatile
    private var closed: Boolean = false

    val isInitialized: Boolean
        get() = instance != null

    val isClosed: Boolean
        get() = closed

    val engine: HttpClientEngine
        get() =
            synchronized(lock) {
                check(!closed) { "SharedMediaServerHttpEngine has been closed" }
                instance ?: engineFactory().also { instance = it }
            }

    override fun close() {
        val current =
            synchronized(lock) {
                closed = true
                instance.also { instance = null }
            }
        current?.close()
    }
}
