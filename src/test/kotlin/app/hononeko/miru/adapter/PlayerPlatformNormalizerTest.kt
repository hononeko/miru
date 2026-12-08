package app.hononeko.miru.adapter

import app.hononeko.miru.domain.PlayerPlatformNormalizer
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class PlayerPlatformNormalizerTest :
    FunSpec({
        test("identifies generic and cross-platform framework tokens case-insensitively") {
            val generics =
                listOf(
                    "Flutter",
                    "  flutter ",
                    "Generic",
                    "GENERIC",
                    "Electron",
                    "React Native",
                    "Dart",
                    "Cordova",
                    "Capacitor",
                    "Ionic",
                    "Qt",
                    "Unknown",
                )
            generics.forEach { token ->
                PlayerPlatformNormalizer.isGenericFrameworkPlatform(token) shouldBe true
            }

            listOf(null, "", "  ", "tvOS", "iOS", "macOS", "Android", "Windows", "Linux", "Web", "Chrome", "Roku", "Apple TV").forEach {
                PlayerPlatformNormalizer.isGenericFrameworkPlatform(it) shouldBe false
            }
        }

        test("canonicalizes concrete non-generic platforms while preserving standard labels") {
            PlayerPlatformNormalizer.resolvePlatform("  tvOS ") shouldBe "tvOS"
            PlayerPlatformNormalizer.resolvePlatform("tvos") shouldBe "tvOS"
            PlayerPlatformNormalizer.resolvePlatform("ios") shouldBe "iOS"
            PlayerPlatformNormalizer.resolvePlatform("iPadOS") shouldBe "iOS"
            PlayerPlatformNormalizer.resolvePlatform("iPhoneOS") shouldBe "iOS"
            PlayerPlatformNormalizer.resolvePlatform("osx") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("OSX") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Mac OS X") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Mac OS") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("macos") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Darwin") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("android") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform("android tv") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("AndroidTV") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Google TV") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("GoogleTV") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Fire TV") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("FireTV") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("windows") shouldBe "Windows"
            PlayerPlatformNormalizer.resolvePlatform("Win64") shouldBe "Windows"
            PlayerPlatformNormalizer.resolvePlatform("linux") shouldBe "Linux"
            PlayerPlatformNormalizer.resolvePlatform("web") shouldBe "Web"
            PlayerPlatformNormalizer.resolvePlatform("chrome") shouldBe "Chrome"
            PlayerPlatformNormalizer.resolvePlatform("safari") shouldBe "Safari"
            PlayerPlatformNormalizer.resolvePlatform("firefox") shouldBe "Firefox"
            PlayerPlatformNormalizer.resolvePlatform("edge") shouldBe "Edge"
            PlayerPlatformNormalizer.resolvePlatform("opera") shouldBe "Opera"
            PlayerPlatformNormalizer.resolvePlatform("brave") shouldBe "Brave"
            PlayerPlatformNormalizer.resolvePlatform("vivaldi") shouldBe "Vivaldi"
            PlayerPlatformNormalizer.resolvePlatform("roku") shouldBe "Roku"
            PlayerPlatformNormalizer.resolvePlatform("Apple TV") shouldBe "tvOS"
            PlayerPlatformNormalizer.resolvePlatform("AppleTV") shouldBe "tvOS"
            PlayerPlatformNormalizer.resolvePlatform("playstation") shouldBe "PlayStation"
            PlayerPlatformNormalizer.resolvePlatform("xbox") shouldBe "Xbox"
            PlayerPlatformNormalizer.resolvePlatform("webos") shouldBe "webOS"
            PlayerPlatformNormalizer.resolvePlatform("LG webOS") shouldBe "webOS"
            PlayerPlatformNormalizer.resolvePlatform("tizen") shouldBe "Tizen"
            PlayerPlatformNormalizer.resolvePlatform("Samsung Tizen") shouldBe "Tizen"
            // Unrecognized concrete platforms are preserved verbatim (trimmed)
            PlayerPlatformNormalizer.resolvePlatform("  LG Smart TV  ") shouldBe "LG Smart TV"
        }

        test("distinguishes Android TV from Android mobile even when platform is directly Android or Flutter Android") {
            // Plex / Tautulli Android TV plays always report platform="Android"
            PlayerPlatformNormalizer.resolvePlatform("Android", product = "Plex for Android (TV)") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", product = "Jellyfin Android TV") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", product = "Wholphin") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", platformVersion = "Android TV 14") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", platformVersion = "Google TV 12") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", device = "SHIELD Android TV") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", device = "Chromecast") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", device = "Google TV Streamer") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", device = "BRAVIA 4K VH2") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", device = "MiBOX4") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", device = "Mi TV Stick") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", device = "onn. 4K Streaming Box") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", device = "Nexus Player") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", device = "TiVo Stream 4K") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", model = "AFTMM") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", product = "Plezy", title = "Living Room TV") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Android", product = "Plezy", title = "TCL TV") shouldBe "Android TV"

            // Flutter on Android TV sends platformVersion="Android 14" alongside TV device/title
            PlayerPlatformNormalizer.resolvePlatform(
                platform = "Flutter",
                platformVersion = "Android 14",
                device = "SHIELD Android TV",
                product = "Plezy",
            ) shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform(
                platform = "Flutter",
                platformVersion = "Android 14",
                product = "Plezy",
                title = "Bedroom TV",
            ) shouldBe "Android TV"

            // Android mobile devices and tablets remain Android
            PlayerPlatformNormalizer.resolvePlatform(
                "Android",
                product = "Plex for Android (Mobile)",
                title = "Living Room TV",
            ) shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform("Android", product = "Plexamp", device = "Pixel 9") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform("Android", device = "Galaxy S24") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform("Android", model = "SM-S928B") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform("Android", device = "SHIELD Tablet") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform("Android", title = "Galaxy Tab S9 TV Remote") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform("Android", title = "John's Phone") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "Galaxy S24 Ultra") shouldBe "Android"
        }

        test("refines Web platforms to concrete browser names when device or title hints match") {
            PlayerPlatformNormalizer.resolvePlatform("Web", product = "Plex Web", title = "Chrome") shouldBe "Chrome"
            PlayerPlatformNormalizer.resolvePlatform("Web", product = "Jellyfin Web", title = "Firefox") shouldBe "Firefox"
            PlayerPlatformNormalizer.resolvePlatform("Web", product = "Jellyfin Web", device = "Safari") shouldBe "Safari"
            PlayerPlatformNormalizer.resolvePlatform("Web", product = "Jellyfin Web", device = "Edge Chromium") shouldBe "Edge"
            PlayerPlatformNormalizer.resolvePlatform("Web", product = "Jellyfin Web", title = "Opera") shouldBe "Opera"
            PlayerPlatformNormalizer.resolvePlatform("Web", product = "Jellyfin Web", title = "Brave") shouldBe "Brave"
            PlayerPlatformNormalizer.resolvePlatform("Web", product = "Jellyfin Web", title = "Vivaldi") shouldBe "Vivaldi"
            PlayerPlatformNormalizer.resolvePlatform("Web", product = "Jellyfin Web", title = "Living Room") shouldBe "Web"
            PlayerPlatformNormalizer.resolvePlatform(
                null,
                product = "Jellyfin Web",
                device = "Chrome",
                title = "Chrome",
            ) shouldBe "Chrome"
            PlayerPlatformNormalizer.resolvePlatform(
                null,
                product = "Jellyfin Web",
                device = "Living Room",
                title = "Living Room",
            ) shouldBe "Web"
        }

        test("infers OS from platformVersion first with strict confidence precedence") {
            PlayerPlatformNormalizer.resolvePlatform(
                platform = "Flutter",
                platformVersion = "Windows 11 (Build 26100)",
                device = "MacBook Pro",
                product = "Plex for iOS",
                title = "Living Room Apple TV",
            ) shouldBe "Windows"

            PlayerPlatformNormalizer.resolvePlatform("Flutter", platformVersion = "tvOS 18.2") shouldBe "tvOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", platformVersion = "iOS 18.1") shouldBe "iOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", platformVersion = "iPadOS 18.0") shouldBe "iOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", platformVersion = "macOS 15.2") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", platformVersion = "OS X 10.15.7") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", platformVersion = "Darwin 24.1.0") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", platformVersion = "Android TV 14") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", platformVersion = "Android 15") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", platformVersion = "Linux 6.8.0-ubuntu") shouldBe "Linux"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", platformVersion = "Ubuntu 24.04") shouldBe "Linux"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", platformVersion = "SteamOS 3.6") shouldBe "Linux"
        }

        test("infers OS from device, model, and vendor when platformVersion has no OS signal") {
            PlayerPlatformNormalizer.resolvePlatform("Flutter", platformVersion = "1.2.3", device = "Apple TV 4K") shouldBe "tvOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", model = "AppleTV14,1") shouldBe "tvOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "iPhone 16 Pro") shouldBe "iOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", model = "iPad14,3") shouldBe "iOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "iPod touch") shouldBe "iOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "MacBook Pro") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "iMac") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "Mac Studio") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "Mac mini") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "Mac Pro") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", model = "Mac15,9") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "OSX") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "Windows") shouldBe "Windows"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "Ubuntu Desktop") shouldBe "Linux"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "Debian") shouldBe "Linux"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "Fedora Workstation") shouldBe "Linux"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "Arch") shouldBe "Linux"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "Arch Linux") shouldBe "Linux"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "SteamOS") shouldBe "Linux"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "SHIELD Android TV") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "Chromecast") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "Google TV Streamer") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", model = "AFTMM") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", model = "AFTKA") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "Pixel 9 Pro") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", model = "SM-S928B") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", device = "OnePlus 12") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", vendor = "Android") shouldBe "Android"
        }

        test("infers OS from product when version and device fields have no OS signal") {
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Plex for Apple TV") shouldBe "tvOS"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Plex for iOS") shouldBe "iOS"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Plex for Android (TV)") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Jellyfin Android TV") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Plex for Android") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Jellyfin for Android") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Findroid") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Plex for Windows") shouldBe "Windows"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Plex for Mac") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Plex for Linux") shouldBe "Linux"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Plex for Roku") shouldBe "Roku"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Plex Web") shouldBe "Web"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Jellyfin Web") shouldBe "Web"

            // Swiftfin disambiguates tvOS vs iOS via device/title
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Swiftfin", title = "Living Room Apple TV") shouldBe "tvOS"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Swiftfin", title = "Jane's iPad") shouldBe "iOS"
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Swiftfin", title = "Living Room") shouldBe "iOS"
        }

        test("infers OS from title with high-precision tokens as final fallback") {
            PlayerPlatformNormalizer.resolvePlatform("Flutter", product = "Plezy", title = "Living Room Apple TV") shouldBe "tvOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", product = "Plezy", title = "John's iPhone") shouldBe "iOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", product = "Plezy", title = "Family iPad") shouldBe "iOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", product = "Plezy", title = "Alex's MacBook Pro") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", product = "Plezy", title = "Office iMac") shouldBe "macOS"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", product = "Plezy", title = "Media Room SHIELD") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", product = "Plezy", title = "Bedroom Fire TV Stick") shouldBe "Android TV"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", product = "Plezy", title = "Pixel 8") shouldBe "Android"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", product = "Plezy", title = "Windows HTPC") shouldBe "Windows"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", product = "Plezy", title = "Ubuntu Workstation") shouldBe "Linux"
            PlayerPlatformNormalizer.resolvePlatform("Flutter", product = "Plezy", title = "Linux Desktop") shouldBe "Linux"
            PlayerPlatformNormalizer.resolvePlatform("Generic", product = "Plezy", title = "Chrome") shouldBe "Chrome"
            PlayerPlatformNormalizer.resolvePlatform("Generic", product = "Plezy", title = "Firefox") shouldBe "Firefox"
            PlayerPlatformNormalizer.resolvePlatform("Generic", product = "Plezy", title = "Safari") shouldBe "Safari"
            PlayerPlatformNormalizer.resolvePlatform("Generic", product = "Plezy", title = "Microsoft Edge") shouldBe "Edge"
        }

        test("never false-matches substrings and preserves non-placeholder frameworks when zero signals match") {
            // Substring false-positive guards: "ios" in "studios", "mac" in "machine", "aft" in "after", "arch" in "monarch"
            PlayerPlatformNormalizer.resolvePlatform(
                platform = "Flutter",
                platformVersion = "2.1.0",
                device = "Monarch Studios Machine",
                model = "afternoon-box",
                vendor = "Apple",
                product = "Plezy",
                title = "Studio Machine After Hours",
            ) shouldBe "Flutter"

            PlayerPlatformNormalizer.resolvePlatform("Electron", product = "DesktopApp", title = "Living Room") shouldBe "Electron"

            // Placeholder tokens ("Generic", "Unknown") and null/blank return null when no OS signals match
            PlayerPlatformNormalizer.resolvePlatform("Generic", product = "Plezy", title = "Living Room").shouldBeNull()
            PlayerPlatformNormalizer.resolvePlatform("Unknown", product = "Plezy", title = "Living Room").shouldBeNull()
            PlayerPlatformNormalizer.resolvePlatform(null, product = "Infuse", title = "Living Room").shouldBeNull()
            PlayerPlatformNormalizer.resolvePlatform("   ", product = "Plezy", title = "   ").shouldBeNull()
        }
    })
