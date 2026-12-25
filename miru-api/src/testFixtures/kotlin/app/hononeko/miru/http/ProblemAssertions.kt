package app.hononeko.miru.http

import app.hononeko.miru.domain.MiruJson
import io.kotest.assertions.withClue
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import app.hononeko.miru.domain.error.ProblemDetails

/**
 * Asserts that the response is an RFC 7807 problem with [status], and that its field errors name [field]
 * when one is given. The clue names the request, so a failing row of a boundary table says which one it is.
 */
suspend fun HttpResponse.shouldBeProblem(
    status: HttpStatusCode = HttpStatusCode.BadRequest,
    field: String? = null,
): ProblemDetails {
    val response = this
    val body = bodyAsText()
    return withClue("${call.request.method.value} ${call.request.url.encodedPathAndQuery} -> ${response.status}: $body") {
        response.status shouldBe status
        response.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
        val problem = MiruJson.decodeFromString<ProblemDetails>(body)
        problem.status shouldBe status.value
        if (field != null) {
            problem.errors.shouldNotBeNull() shouldContainKey field
        }
        problem
    }
}

/** Asserts [status], with the request and the body as the clue. */
suspend fun HttpResponse.shouldHaveStatus(status: HttpStatusCode = HttpStatusCode.OK) {
    val response = this
    withClue("${call.request.method.value} ${call.request.url.encodedPathAndQuery} -> ${response.status}: ${bodyAsText().take(500)}") {
        response.status shouldBe status
    }
}
