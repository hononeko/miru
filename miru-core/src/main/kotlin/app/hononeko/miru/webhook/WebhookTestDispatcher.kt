package app.hononeko.miru.webhook

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.WebhookDeliveryRecord
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import arrow.core.Either

/**
 * Port used by `WebhookService` to send synchronous synthetic test deliveries without depending on
 * Ktor HTTP client internals in `:miru-core`.
 */
interface WebhookTestDispatcher {
    suspend fun dispatchTest(
        target: WebhookTargetRecord,
        payload: WebhookPayload,
    ): Either<MiruError, WebhookDeliveryRecord>

    @Suppress("LongParameterList")
    suspend fun dispatchDraftTest(
        url: String,
        targetName: String,
        signingSecret: String?,
        authHeaderName: String?,
        authHeaderValue: String?,
        payload: WebhookPayload,
    ): Either<MiruError, WebhookDeliveryRecord>
}
