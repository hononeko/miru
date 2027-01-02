package app.hononeko.miru.persistence.model

sealed interface ExternalUrlUpdate {
    data object Unchanged : ExternalUrlUpdate

    data class Set(
        val value: String?,
    ) : ExternalUrlUpdate
}

sealed interface SlugUpdate {
    data object Unchanged : SlugUpdate

    data class Set(
        val value: String,
    ) : SlugUpdate
}

sealed interface NameUpdate {
    data object Unchanged : NameUpdate

    data class Set(
        val value: String,
    ) : NameUpdate
}

sealed interface AllowSelfLinkingUpdate {
    data object Unchanged : AllowSelfLinkingUpdate

    data class Set(
        val value: Boolean,
    ) : AllowSelfLinkingUpdate
}
