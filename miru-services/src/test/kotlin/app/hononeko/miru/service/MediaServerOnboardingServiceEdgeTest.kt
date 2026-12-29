package app.hononeko.miru.service

import app.hononeko.miru.adapter.FullMediaServerAdapter
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.net.InetAddress

class MediaServerOnboardingServiceEdgeTest :
    FunSpec({
        val admin = MiruPrincipal(accountId = "acc-1", username = "admin", role = MiruRole.ADMIN, authSource = AuthSource.SESSION_COOKIE)
        val encKey = "0123456789abcdef0123456789abcdef01234567"

        test("PersistServerCommand and request models redact secrets in toString and validate connect parameters") {
            val persistCmd =
                PersistServerCommand(
                    serverType = "plex",
                    machineId = "m-1",
                    serverName = "Plex",
                    baseUrl = "http://plex.local:32400",
                    plaintextToken = "super-secret-token",
                    excludedSectionKeys = setOf("1"),
                )
            persistCmd.toString() shouldNotContain "super-secret-token"
            persistCmd.toString() shouldContain "plaintextToken=***"

            val registry = mockk<MediaServerRegistry>(relaxed = true)
            val repo = mockk<MediaServerRepository>(relaxed = true)
            every { registry.supportedServerTypes() } returns listOf("plex")

            val service =
                MediaServerOnboardingService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = repo,
                    encryptionKey = encKey,
                    dnsResolver = { listOf(InetAddress.getByName("192.168.1.50")) },
                )

            // Invalid serverType, baseUrl, token (control char), externalUrl, slug, name (control char), excluded keys
            val invalid =
                service
                    .connectServer(
                        admin,
                        ConnectMediaServerCommand(
                            serverType = "unknown",
                            baseUrl = "ftp://invalid",
                            token = "tok\u0007en",
                            externalUrl = "javascript:alert(1)",
                            slug = "BAD SLUG!",
                            name = "Bad\u0000Name",
                            excludedSectionKeys = listOf("  "),
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            invalid.fieldErrors.keys.containsAll(setOf("serverType", "baseUrl", "token", "name")) shouldBe true

            // Empty supported providers branch
            every { registry.supportedServerTypes() } returns emptyList()
            service
                .probeServer(admin, ProbeMediaServerCommand("plex", "http://192.168.1.50:32400", "tok"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors["serverType"]
                .orEmpty() shouldContain "no media server providers"
        }

        test("persistAndActivate handles slug unique constraint conflicts and reconnect exclusion changes") {
            val registry = mockk<MediaServerRegistry>(relaxed = true)
            val repo = mockk<MediaServerRepository>(relaxed = true)
            val exclRepo = mockk<LibraryExclusionRepository>(relaxed = true)
            val existing =
                MediaServerRecord(
                    id = "srv-1",
                    slug = "old-slug",
                    name = "Old Plex",
                    serverType = "plex",
                    machineId = "mach-1",
                    baseUrl = "http://192.168.1.50:32400",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )

            every { registry.envKeyForRecord(any()) } returns null
            every { registry.envKeyForMachineId(any(), any(), any()) } returns null
            every { registry.maxServers } returns 10
            every { registry.activeServerCount(any(), any()) } returns 0
            coEvery { repo.findAll() } returns listOf(existing).right()
            coEvery { repo.upsert(match { it.machineId == "mach-new" }) } returns
                MiruError.PersistenceError("upsert", "UNIQUE constraint failed", isUniqueViolation = true).left()
            coEvery { repo.upsert(match { it.machineId == "mach-1" }) } returns existing.right()
            coEvery { repo.updateSlug("srv-1", "dup-slug", any()) } returns
                MiruError.PersistenceError("updateSlug", "UNIQUE constraint failed", isUniqueViolation = true).left()

            val service =
                MediaServerOnboardingService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = repo,
                    encryptionKey = encKey,
                    libraryExclusionRepository = exclRepo,
                )

            // Unique slug race on create -> Conflict
            service
                .persistAndActivate(
                    PersistServerCommand(
                        serverType = "plex",
                        machineId = "mach-new",
                        serverName = "New Plex",
                        baseUrl = "http://192.168.1.50:32400",
                        explicitSlug = "dup-slug",
                        plaintextToken = "secret-tok",
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Unique slug race on reconnect updateSlug -> Conflict
            service
                .persistAndActivate(
                    PersistServerCommand(
                        serverType = "plex",
                        machineId = "mach-1",
                        serverName = "Plex",
                        baseUrl = "http://192.168.1.50:32400",
                        explicitSlug = "dup-slug",
                        plaintextToken = "secret-tok",
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Successful reconnect that newly excludes "2" and re-enables "1"
            coEvery { exclRepo.findByServer("srv-1") } returns setOf("1").right()
            coEvery { exclRepo.replaceForServer("srv-1", setOf("2"), any()) } returns setOf("2").right()
            coEvery { registry.activateStoredServer(any()) } returns true.right()
            val activated =
                service
                    .persistAndActivate(
                        PersistServerCommand(
                            serverType = "plex",
                            machineId = "mach-1",
                            serverName = "Plex",
                            baseUrl = "http://192.168.1.50:32400",
                            plaintextToken = "secret-tok",
                            excludedSectionKeys = setOf("2"),
                        ),
                    ).shouldBeRight()
            activated.excludedLibraryCount shouldBe 1
        }

        test("probeServer redacts token from upstream errors and probeLibraries short-circuits when supportsLibraries is false") {
            val registry = mockk<MediaServerRegistry>(relaxed = true)
            val repo = mockk<MediaServerRepository>(relaxed = true)
            val adapter = mockk<MediaServerAdapter>(relaxed = true)
            val provider = mockk<MediaServerProvider>(relaxed = true)
            every { provider.serverType } returns "silo"
            every { provider.capabilities } returns MediaServerCapabilities(supportsLibraries = false)
            every { provider.openConnection(any(), any()) } returns OpenedServerConnection(adapter = adapter)
            every { registry.supportedServerTypes() } returns listOf("silo")
            every { registry.providerForType("silo") } returns provider
            every { registry.envKeyForMachineId(any(), any(), any()) } returns null
            every { registry.maxServers } returns 10
            every { registry.activeServerCount(any(), any()) } returns 0
            coEvery { repo.findAll() } returns emptyList<MediaServerRecord>().right()

            val service =
                MediaServerOnboardingService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = repo,
                    encryptionKey = encKey,
                    dnsResolver = { listOf(InetAddress.getByName("192.168.1.50")) },
                )

            // probeLibrariesForServer returns supportsLibraries=false with empty list without calling adapter
            val probed =
                service
                    .probeLibrariesForServer(
                        serverType = "silo",
                        machineId = "m-silo",
                        serverName = "Silo",
                        baseUrl = "http://192.168.1.50:8080",
                        token = "my-secret-key",
                        clientIdentifier = "cid",
                    ).shouldBeRight()
            probed.supportsLibraries.shouldBeFalse()
            probed.libraries.shouldBeEmpty()

            // Token redaction across UpstreamAuthError, UpstreamUnavailable, ValidationError
            coEvery { adapter.checkHealth() } returns
                MiruError.UpstreamAuthError("silo", "rejected my-secret-key", detail = "hdr my-secret-key").left()
            val authErr =
                service
                    .probeServer(admin, ProbeMediaServerCommand("silo", "http://192.168.1.50:8080", "my-secret-key"))
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            authErr.message shouldNotContain "my-secret-key"
            authErr.detail.orEmpty() shouldNotContain "my-secret-key"

            coEvery { adapter.checkHealth() } returns MiruError.UpstreamUnavailable("silo", "bad my-secret-key").left()
            service
                .probeServer(admin, ProbeMediaServerCommand("silo", "http://192.168.1.50:8080", "my-secret-key"))
                .shouldBeLeft()
                .message shouldNotContain "my-secret-key"

            coEvery { adapter.checkHealth() } returns
                MiruError.ValidationError("bad my-secret-key", mapOf("token" to "bad my-secret-key")).left()
            service
                .probeServer(admin, ProbeMediaServerCommand("silo", "http://192.168.1.50:8080", "my-secret-key"))
                .shouldBeLeft()
                .message shouldNotContain "my-secret-key"
        }

        test("probeLibrariesForServer omits ARTIST sections when ENABLE_MUSIC is false without counting them") {
            val registry = mockk<MediaServerRegistry>(relaxed = true)
            val repo = mockk<MediaServerRepository>(relaxed = true)
            val adapter = mockk<FullMediaServerAdapter>(relaxed = true)
            val provider = mockk<MediaServerProvider>(relaxed = true)
            every { adapter.libraryCatalog } returns adapter
            every { provider.serverType } returns "plex"
            every { provider.capabilities } returns MediaServerCapabilities.FULL
            every { provider.openConnection(any(), any()) } returns OpenedServerConnection(adapter = adapter)
            every { registry.featurePolicy } returns MediaFeaturePolicy(emptySet())
            every { registry.providerForType("plex") } returns provider
            every { registry.envKeyForMachineId(any(), any(), any()) } returns null
            every { registry.maxServers } returns 10
            every { registry.activeServerCount(any(), any()) } returns 0
            coEvery { repo.findAll() } returns emptyList<MediaServerRecord>().right()
            coEvery { adapter.fetchLibrarySections() } returns
                listOf(
                    LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE, count = null),
                    LibrarySectionInfo("3", "Music", LibrarySectionType.ARTIST, count = null),
                ).right()
            coEvery { adapter.fetchLibraryCount("1", any()) } returns 42.right()

            val service =
                MediaServerOnboardingService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = repo,
                    encryptionKey = encKey,
                )

            val probed =
                service
                    .probeLibrariesForServer(
                        serverType = "plex",
                        machineId = "m-plex",
                        serverName = "Plex",
                        baseUrl = "http://192.168.1.50:32400",
                        token = "plex-tok",
                        clientIdentifier = "cid",
                    ).shouldBeRight()
            probed.libraries.map { it.sectionKey } shouldContainExactly listOf("1")
            probed.libraries.single().itemCount shouldBe 42
            coVerify(exactly = 0) { adapter.fetchLibraryCount("3", any()) }
        }
    })
