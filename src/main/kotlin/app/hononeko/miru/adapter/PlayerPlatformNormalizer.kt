package app.hononeko.miru.adapter

/**
 * Resolves generic/framework player platform tokens (such as `"Flutter"`, `"Generic"`, or `"Electron"`)
 * into canonical OS labels using higher-signal session fields in strict confidence order.
 */
object PlayerPlatformNormalizer {
    private val GENERIC_FRAMEWORK_PLATFORMS =
        setOf(
            "flutter",
            "generic",
            "electron",
            "react native",
            "dart",
            "cordova",
            "capacitor",
            "ionic",
            "qt",
            "unknown",
        )

    private val PLACEHOLDER_PLATFORMS = setOf("generic", "unknown")

    private val CANONICAL_DIRECT_PLATFORMS =
        mapOf(
            "osx" to "macOS",
            "os x" to "macOS",
            "mac os x" to "macOS",
            "mac os" to "macOS",
            "macos" to "macOS",
            "darwin" to "macOS",
            "ios" to "iOS",
            "ipados" to "iOS",
            "iphoneos" to "iOS",
            "tvos" to "tvOS",
            "apple tv" to "tvOS",
            "appletv" to "tvOS",
            "android" to "Android",
            "android tv" to "Android TV",
            "androidtv" to "Android TV",
            "google tv" to "Android TV",
            "googletv" to "Android TV",
            "fire tv" to "Android TV",
            "firetv" to "Android TV",
            "windows" to "Windows",
            "win32" to "Windows",
            "win64" to "Windows",
            "linux" to "Linux",
            "web" to "Web",
            "chrome" to "Chrome",
            "safari" to "Safari",
            "firefox" to "Firefox",
            "edge" to "Edge",
            "opera" to "Opera",
            "brave" to "Brave",
            "vivaldi" to "Vivaldi",
            "roku" to "Roku",
            "playstation" to "PlayStation",
            "xbox" to "Xbox",
            "webos" to "webOS",
            "lg webos" to "webOS",
            "tizen" to "Tizen",
            "samsung tizen" to "Tizen",
        )

    // Platform version patterns (step 1)
    private val VERSION_TVOS = Regex("""\btvos\b""", RegexOption.IGNORE_CASE)
    private val VERSION_IOS = Regex("""\b(ios|ipados|iphoneos)\b""", RegexOption.IGNORE_CASE)
    private val VERSION_MACOS = Regex("""\b(macos|mac\s*os(\s*x)?|os\s*x|osx|darwin)\b""", RegexOption.IGNORE_CASE)
    private val VERSION_ANDROID_TV = Regex("""\b(?:android\s*tv|androidtv|google\s*tv)\b""", RegexOption.IGNORE_CASE)
    private val VERSION_ANDROID = Regex("""\bandroid\b""", RegexOption.IGNORE_CASE)
    private val VERSION_WINDOWS = Regex("""\b(windows|win32|win64)\b""", RegexOption.IGNORE_CASE)
    private val VERSION_LINUX = Regex("""\b(linux|ubuntu|debian|fedora|arch\s*linux|steamos)\b""", RegexOption.IGNORE_CASE)

    // Device / model / vendor patterns (step 2)
    private val DEVICE_APPLE_TV = Regex("""\b(apple\s*tv|appletv\d*|tvos)\b""", RegexOption.IGNORE_CASE)
    private val DEVICE_IOS = Regex("""\b(iphone\d*|ipad\d*|ipod\d*|ios|ipados)\b""", RegexOption.IGNORE_CASE)
    private val DEVICE_MACOS =
        Regex(
            """\b(macbook|imac|mac\s*studio|mac\s*mini|mac\s*pro|mac\d+,\d+|macos|mac\s*os(\s*x)?|os\s*x|osx)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val ANDROID_TV_HARDWARE =
        Regex(
            """\b(?:(?:nvidia\s+)?shield(?!\s+tablet\b)|android\s*tv|androidtv|google\s*tv|chromecast|fire\s*tv|""" +
                """bravia|mi\s*box\w*|mi\s*tv\s*stick|nexus\s*player|tivo\s*stream|""" +
                """onn\.?\s*(?:4k|uhd|fhd|hd|pro|streaming|google\s*tv|android\s*tv))\b""",
            RegexOption.IGNORE_CASE,
        )

    // Case-sensitive Fire TV hardware model prefix (e.g. AFTMM, AFTKA, AFTB) so words like "after" never match.
    private val DEVICE_FIRE_TV_MODEL = Regex("""\bAFT[A-Z0-9]{1,6}\b""")
    private val DEVICE_ANDROID = Regex("""\b(android|pixel\s*\d+[a-z]?|sm-[a-z]\d+[a-z0-9]*|galaxy|oneplus)\b""", RegexOption.IGNORE_CASE)
    private val DEVICE_WINDOWS = Regex("""\bwindows\b""", RegexOption.IGNORE_CASE)
    private val DEVICE_LINUX = Regex("""\b(linux|ubuntu|debian|fedora|steamos|arch\s*linux)\b|^arch$""", RegexOption.IGNORE_CASE)

    // Product patterns (step 3)
    private val PRODUCT_APPLE_TV = Regex("""\b(apple\s*tv|tvos)\b""", RegexOption.IGNORE_CASE)
    private val PRODUCT_IOS = Regex("""\b(ios|ipados)\b""", RegexOption.IGNORE_CASE)
    private val PRODUCT_ANDROID_TV =
        Regex("""\bandroid\s*(?:\(\s*tv\s*\)|tv\b)|\b(?:fire\s*tv|google\s*tv|wholphin)\b""", RegexOption.IGNORE_CASE)
    private val PRODUCT_ANDROID = Regex("""\b(android|findroid)\b""", RegexOption.IGNORE_CASE)
    private val PRODUCT_WINDOWS = Regex("""\bwindows\b""", RegexOption.IGNORE_CASE)
    private val PRODUCT_MACOS = Regex("""\b(for\s+mac|macos|mac\s*os(\s*x)?|os\s*x|osx)\b""", RegexOption.IGNORE_CASE)
    private val PRODUCT_LINUX = Regex("""\blinux\b""", RegexOption.IGNORE_CASE)
    private val PRODUCT_SWIFTFIN = Regex("""\bswiftfin\b""", RegexOption.IGNORE_CASE)
    private val PRODUCT_ROKU = Regex("""\broku\b""", RegexOption.IGNORE_CASE)
    private val PRODUCT_WEB = Regex("""\bweb\b""", RegexOption.IGNORE_CASE)
    private val PRODUCT_MOBILE = Regex("""\bmobile\b""", RegexOption.IGNORE_CASE)

    // Conservative high-precision title patterns (step 4)
    private val TITLE_APPLE_TV = Regex("""\b(apple\s*tv|appletv\d*|tvos)\b""", RegexOption.IGNORE_CASE)
    private val TITLE_IOS = Regex("""\b(iphone\d*|ipad\d*|ipod\d*)\b""", RegexOption.IGNORE_CASE)
    private val TITLE_MACOS = Regex("""\b(macbook|imac|mac\s*studio|mac\s*mini|mac\s*pro|macos)\b""", RegexOption.IGNORE_CASE)
    private val TITLE_ANDROID = Regex("""\b(android|pixel\s*\d+[a-z]?|sm-[a-z]\d+[a-z0-9]*|galaxy|oneplus)\b""", RegexOption.IGNORE_CASE)
    private val TITLE_WINDOWS = Regex("""\bwindows\b""", RegexOption.IGNORE_CASE)
    private val TITLE_LINUX = Regex("""\b(ubuntu|debian|fedora|steamos|linux)\b""", RegexOption.IGNORE_CASE)
    private val BROWSER_EDGE = Regex("""\bedge\b""", RegexOption.IGNORE_CASE)
    private val BROWSER_CHROME = Regex("""\bchrome\b""", RegexOption.IGNORE_CASE)
    private val BROWSER_FIREFOX = Regex("""\bfirefox\b""", RegexOption.IGNORE_CASE)
    private val BROWSER_SAFARI = Regex("""\bsafari\b""", RegexOption.IGNORE_CASE)
    private val BROWSER_OPERA = Regex("""\bopera\b""", RegexOption.IGNORE_CASE)
    private val BROWSER_BRAVE = Regex("""\bbrave\b""", RegexOption.IGNORE_CASE)
    private val BROWSER_VIVALDI = Regex("""\bvivaldi\b""", RegexOption.IGNORE_CASE)

    // Android-only disambiguation helpers (used only after platform resolves to "Android")
    private val ANDROID_MOBILE_DEVICE =
        Regex("""\b(phone|pixel\s*\d+[a-z]?|sm-[a-z]\d+[a-z0-9]*|galaxy|oneplus|tablet|pad)\b""", RegexOption.IGNORE_CASE)
    private val STANDALONE_TV = Regex("""\btv\b""", RegexOption.IGNORE_CASE)

    /** Returns true when [platform] is a generic or cross-platform framework token rather than a concrete OS. */
    fun isGenericFrameworkPlatform(platform: String?): Boolean {
        val trimmed = platform?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return trimmed.lowercase() in GENERIC_FRAMEWORK_PLATFORMS
    }

    /**
     * Resolves a canonical OS/platform label from session/history player attributes.
     *
     * If [platform] is non-blank and not a generic framework token, it is canonicalized directly.
     * Otherwise, OS inference runs in strict confidence order:
     * 1. [platformVersion]
     * 2. [device], [model], [vendor]
     * 3. [product]
     * 4. [title]
     *
     * Resolved `"Android"` platforms are refined to `"Android TV"` when TV signals are present,
     * and resolved `"Web"` platforms are refined to a specific browser when device/title hints match.
     *
     * When zero OS signals match, placeholder tokens (`"Generic"`, `"Unknown"`) return `null` so caller
     * fallbacks apply, while concrete framework tokens (e.g. `"Flutter"`) are preserved verbatim.
     */
    @Suppress("LongParameterList")
    fun resolvePlatform(
        platform: String?,
        platformVersion: String? = null,
        device: String? = null,
        model: String? = null,
        vendor: String? = null,
        product: String? = null,
        title: String? = null,
    ): String? {
        val rawPlatform = platform?.trim()?.takeIf { it.isNotEmpty() }
        val baseResolved =
            if (rawPlatform != null && !isGenericFrameworkPlatform(rawPlatform)) {
                canonicalizeDirectPlatform(rawPlatform)
            } else {
                inferFromPlatformVersion(platformVersion)
                    ?: inferFromDeviceFields(device, model, vendor)
                    ?: inferFromProduct(product, device, model, title)
                    ?: inferFromTitle(title)
            }

        if (baseResolved != null) {
            return refineResolvedPlatform(
                resolved = baseResolved,
                platformVersion = platformVersion,
                device = device,
                model = model,
                vendor = vendor,
                product = product,
                title = title,
            )
        }

        if (rawPlatform == null || rawPlatform.lowercase() in PLACEHOLDER_PLATFORMS) {
            return null
        }
        return rawPlatform
    }

    @Suppress("LongParameterList")
    private fun refineResolvedPlatform(
        resolved: String,
        platformVersion: String?,
        device: String?,
        model: String?,
        vendor: String?,
        product: String?,
        title: String?,
    ): String =
        when (resolved) {
            "Android" ->
                if (isAndroidTvContext(platformVersion, device, model, vendor, product, title)) {
                    "Android TV"
                } else {
                    "Android"
                }
            "Web" -> inferBrowserFromHints(device, model, title) ?: "Web"
            else -> resolved
        }

    @Suppress("LongParameterList")
    private fun isAndroidTvContext(
        platformVersion: String?,
        device: String?,
        model: String?,
        vendor: String?,
        product: String?,
        title: String?,
    ): Boolean {
        if (matchesAny(VERSION_ANDROID_TV, platformVersion)) return true
        if (matchesAny(PRODUCT_ANDROID_TV, product)) return true
        if (matchesAndroidTvHardware(device, model, vendor, title)) return true
        val isExplicitlyMobile =
            matchesAny(PRODUCT_MOBILE, product) ||
                matchesAny(ANDROID_MOBILE_DEVICE, device, model, title)
        return !isExplicitlyMobile && matchesAny(STANDALONE_TV, device, model, title)
    }

    private fun matchesAndroidTvHardware(vararg values: String?): Boolean =
        values.any { raw ->
            val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return@any false
            ANDROID_TV_HARDWARE.containsMatchIn(value) || DEVICE_FIRE_TV_MODEL.containsMatchIn(value)
        }

    private fun matchesAny(
        regex: Regex,
        vararg values: String?,
    ): Boolean =
        values.any { raw ->
            val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return@any false
            regex.containsMatchIn(value)
        }

    private fun inferBrowserFromHints(vararg hints: String?): String? {
        for (raw in hints) {
            val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val browser = matchBrowser(value)
            if (browser != null) return browser
        }
        return null
    }

    private fun matchBrowser(value: String): String? =
        when {
            BROWSER_EDGE.containsMatchIn(value) -> "Edge"
            BROWSER_CHROME.containsMatchIn(value) -> "Chrome"
            BROWSER_FIREFOX.containsMatchIn(value) -> "Firefox"
            BROWSER_SAFARI.containsMatchIn(value) -> "Safari"
            BROWSER_OPERA.containsMatchIn(value) -> "Opera"
            BROWSER_BRAVE.containsMatchIn(value) -> "Brave"
            BROWSER_VIVALDI.containsMatchIn(value) -> "Vivaldi"
            else -> null
        }

    private fun canonicalizeDirectPlatform(raw: String): String =
        CANONICAL_DIRECT_PLATFORMS[raw.lowercase()] ?: raw

    private fun inferFromPlatformVersion(platformVersion: String?): String? {
        val value = platformVersion?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            VERSION_TVOS.containsMatchIn(value) -> "tvOS"
            VERSION_IOS.containsMatchIn(value) -> "iOS"
            VERSION_MACOS.containsMatchIn(value) -> "macOS"
            VERSION_ANDROID_TV.containsMatchIn(value) -> "Android TV"
            VERSION_ANDROID.containsMatchIn(value) -> "Android"
            VERSION_WINDOWS.containsMatchIn(value) -> "Windows"
            VERSION_LINUX.containsMatchIn(value) -> "Linux"
            else -> null
        }
    }

    private fun inferFromDeviceFields(
        device: String?,
        model: String?,
        vendor: String?,
    ): String? {
        for (raw in listOf(device, model, vendor)) {
            val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val matched = inferFromSingleDeviceField(value)
            if (matched != null) return matched
        }
        return null
    }

    private fun inferFromSingleDeviceField(value: String): String? =
        when {
            DEVICE_APPLE_TV.containsMatchIn(value) -> "tvOS"
            DEVICE_IOS.containsMatchIn(value) -> "iOS"
            DEVICE_MACOS.containsMatchIn(value) -> "macOS"
            ANDROID_TV_HARDWARE.containsMatchIn(value) || DEVICE_FIRE_TV_MODEL.containsMatchIn(value) -> "Android TV"
            DEVICE_ANDROID.containsMatchIn(value) -> "Android"
            DEVICE_WINDOWS.containsMatchIn(value) -> "Windows"
            DEVICE_LINUX.containsMatchIn(value) -> "Linux"
            else -> null
        }

    private fun inferFromProduct(
        product: String?,
        device: String?,
        model: String?,
        title: String?,
    ): String? {
        val value = product?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            PRODUCT_APPLE_TV.containsMatchIn(value) -> "tvOS"
            PRODUCT_IOS.containsMatchIn(value) -> "iOS"
            PRODUCT_ANDROID_TV.containsMatchIn(value) -> "Android TV"
            PRODUCT_ANDROID.containsMatchIn(value) -> "Android"
            PRODUCT_WINDOWS.containsMatchIn(value) -> "Windows"
            PRODUCT_MACOS.containsMatchIn(value) -> "macOS"
            PRODUCT_LINUX.containsMatchIn(value) -> "Linux"
            PRODUCT_SWIFTFIN.containsMatchIn(value) -> {
                val isAppleTv =
                    listOfNotNull(device, model, title).any { hint ->
                        DEVICE_APPLE_TV.containsMatchIn(hint)
                    }
                if (isAppleTv) "tvOS" else "iOS"
            }
            PRODUCT_ROKU.containsMatchIn(value) -> "Roku"
            PRODUCT_WEB.containsMatchIn(value) -> "Web"
            else -> null
        }
    }

    private fun inferFromTitle(title: String?): String? {
        val value = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            TITLE_APPLE_TV.containsMatchIn(value) -> "tvOS"
            TITLE_IOS.containsMatchIn(value) -> "iOS"
            TITLE_MACOS.containsMatchIn(value) -> "macOS"
            ANDROID_TV_HARDWARE.containsMatchIn(value) || DEVICE_FIRE_TV_MODEL.containsMatchIn(value) -> "Android TV"
            TITLE_ANDROID.containsMatchIn(value) -> "Android"
            TITLE_WINDOWS.containsMatchIn(value) -> "Windows"
            TITLE_LINUX.containsMatchIn(value) -> "Linux"
            else -> matchBrowser(value)
        }
    }
}
