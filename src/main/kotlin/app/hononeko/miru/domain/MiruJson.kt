package app.hononeko.miru.domain

import kotlinx.serialization.json.Json

val MiruJson: Json =
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
