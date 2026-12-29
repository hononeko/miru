package app.hononeko.miru.library

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

fun interface LibrarySyncTrigger {
    suspend fun triggerSync(
        deep: Boolean,
        sectionKey: String?,
    ): Either<MiruError, LibrarySyncSummary>

    suspend fun triggerSync(
        deep: Boolean,
        sectionKey: String?,
        serverId: String?,
    ): Either<MiruError, LibrarySyncSummary> = triggerSync(deep = deep, sectionKey = sectionKey)
}
