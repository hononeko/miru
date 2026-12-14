package app.hononeko.miru.service

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

fun interface TelemetrySender {
    suspend fun sendPing(
        endpointUrl: String,
        installationId: String,
        version: String,
    ): Either<MiruError.UpstreamUnavailable, Unit>
}
