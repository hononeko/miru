package app.hononeko.miru.canonical

/**
 * Transport-agnostic representation of a recorded outbound HTTP request used by Ktor-free
 * `:miru-core` contract specs ([app.hononeko.miru.requests.CanonicalRequestProviderContractSpec]
 * and [app.hononeko.miru.issues.CanonicalIssueProviderContractSpec]).
 */
data class RecordedCanonicalRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
)
