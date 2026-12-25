package app.hononeko.miru.session

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import java.util.concurrent.atomic.AtomicReference

private const val MAX_CONSISTENT_READ_ATTEMPTS = 3

/**
 * `active_sessions` as [findAll] would return it, served from the session engines' memory.
 *
 * The engines write every row they track, so their memory already holds the live rows. What it can lack are rows no
 * engine has loaded: rows restored at startup before an engine's first reconcile (or while its server is
 * unreachable), and rows left for a server no runtime points at. Nothing writes those until an engine adopts or
 * closes them, which changes its [SessionStateEngine.sessionSetVersion]; so they are read from the database once
 * and kept until any engine's version moves. Removing a server cascades its rows away without an engine, so kept
 * rows are also checked against [mediaServerRepository]. Writes and the other reads go straight to [delegate].
 */
class LiveActiveSessionRepository(
    private val delegate: ActiveSessionRepository,
    private val enginesProvider: () -> List<SessionStateEngine>,
    private val mediaServerRepository: MediaServerRepository? = null,
    private val useLiveEngines: () -> Boolean = { true },
    private val topologyVersionProvider: () -> Long = { 0L },
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.ALL_ENABLED,
) : ActiveSessionRepository by delegate {
    constructor(
        delegate: ActiveSessionRepository,
        engines: List<SessionStateEngine>,
        mediaServerRepository: MediaServerRepository? = null,
        useLiveEngines: () -> Boolean = { true },
        featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.ALL_ENABLED,
    ) : this(
        delegate = delegate,
        enginesProvider = { engines },
        mediaServerRepository = mediaServerRepository,
        useLiveEngines = useLiveEngines,
        featurePolicy = featurePolicy,
    )

    private class Unloaded(
        val topologyVersion: Long,
        val versions: List<Long>,
        val rows: List<ActiveSessionRecord>,
    )

    private val unloaded = AtomicReference<Unloaded?>(null)

    fun invalidateCache() {
        unloaded.set(null)
    }

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ActiveSessionRecord>> {
        if (!useLiveEngines()) {
            return delegate.findAll().map(::filterAllowed)
        }
        return either {
            repeat(MAX_CONSISTENT_READ_ATTEMPTS) { _ ->
                val topologyBefore = topologyVersionProvider()
                val engines = enginesProvider()
                val versions = versions(engines)
                val cached =
                    unloaded.get()?.takeIf { it.topologyVersion == topologyBefore && it.versions == versions }
                val persisted = if (cached == null) delegate.findAll().bind() else null
                val live = filterAllowed(engines.flatMap { it.currentSessions() })
                // A session or runtime topology that changed between the two reads would be inconsistent.
                if (topologyVersionProvider() == topologyBefore && versions(engines) == versions) {
                    val liveKeys = live.mapTo(HashSet(live.size)) { it.key }
                    val rows = cached?.rows ?: filterAllowed(persisted.orEmpty().filter { it.key !in liveKeys })
                    if (cached == null) unloaded.set(Unloaded(topologyBefore, versions, rows))
                    return@either merge(live, withExistingServers(rows), liveKeys)
                }
            }
            // The engines kept changing under us; the table itself is always a consistent answer.
            filterAllowed(delegate.findAll().bind())
        }
    }

    override suspend fun findByServer(serverId: String): Either<MiruError.PersistenceError, List<ActiveSessionRecord>> =
        delegate.findByServer(serverId).map(::filterAllowed)

    private fun filterAllowed(rows: List<ActiveSessionRecord>): List<ActiveSessionRecord> =
        rows.filter { featurePolicy.isSessionMediaTypeAllowed(it.media.mediaType) }

    private fun versions(engines: List<SessionStateEngine>): List<Long> = engines.map { it.sessionSetVersion() }

    private suspend fun Raise<MiruError.PersistenceError>.withExistingServers(
        rows: List<ActiveSessionRecord>,
    ): List<ActiveSessionRecord> {
        if (rows.isEmpty() || mediaServerRepository == null) return rows
        val serverIds = mediaServerRepository.findAll().bind().mapTo(HashSet()) { it.id }
        return rows.filter { it.serverId in serverIds }
    }

    private fun merge(
        live: List<ActiveSessionRecord>,
        unloadedRows: List<ActiveSessionRecord>,
        liveKeys: Set<ActiveSessionKey>,
    ): List<ActiveSessionRecord> = (live + unloadedRows.filter { it.key !in liveKeys }).sortedWith(ACTIVE_SESSION_ORDER)

    override fun toString(): String = "LiveActiveSessionRepository(engines=${enginesProvider().size})"

    private companion object {
        // The order ExposedActiveSessionRepository.findAll sorts by.
        val ACTIVE_SESSION_ORDER: Comparator<ActiveSessionRecord> =
            compareByDescending<ActiveSessionRecord> { it.startedAtMs }
                .thenBy { it.serverId }
                .thenBy { it.sessionKey }
                .thenBy { it.media.ratingKey }
    }
}
