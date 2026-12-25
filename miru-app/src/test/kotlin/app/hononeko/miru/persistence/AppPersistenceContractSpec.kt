package app.hononeko.miru.persistence

import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.service.PasswordHasher
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.port.TautulliImportOptions
import app.hononeko.miru.importer.core.CanonicalImportMedia
import app.hononeko.miru.importer.core.CanonicalImportOptions
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.LegacyImportKeyResolver
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import arrow.core.Either
import arrow.core.left
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.core.spec.style.scopes.FunSpecRootScope
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

private val CONTRACT_ADMIN = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)

private object FastContractPasswordHasher : PasswordHasher {
    val hashCalls = AtomicInteger()
    val verifyCalls = AtomicInteger()

    override fun hash(password: String): String {
        hashCalls.incrementAndGet()
        return "hash:$password"
    }

    override fun verify(
        password: String,
        encodedHash: String,
    ): Boolean {
        verifyCalls.incrementAndGet()
        return encodedHash == "hash:$password"
    }
}

private fun appSampleServer(
    id: String = "srv-1",
    name: String = "Test Plex",
    machineId: String = "mach-$id",
): MediaServerRecord =
    MediaServerRecord(
        id = id,
        name = name,
        serverType = "PLEX",
        machineId = machineId,
        baseUrl = "http://$id.local:32400",
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
    )

private fun appSampleUser(
    id: String,
    serverId: String,
    externalUserId: String = id,
    username: String = "user-$id",
): UserRecord =
    UserRecord(
        id = id,
        serverId = serverId,
        externalUserId = externalUserId,
        username = username,
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
    )

private fun createMinimalContractTautulliDb(path: Path): Path {
    DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate("CREATE TABLE users (user_id INTEGER, username TEXT, friendly_name TEXT)")
            stmt.executeUpdate(
                "CREATE TABLE session_history (id INTEGER PRIMARY KEY, reference_id INTEGER, started INTEGER, stopped INTEGER, " +
                    "rating_key TEXT, user_id INTEGER, user TEXT, paused_counter INTEGER, view_offset INTEGER, media_type TEXT)",
            )
            stmt.executeUpdate(
                "CREATE TABLE session_history_metadata (id INTEGER PRIMARY KEY, title TEXT, duration INTEGER)",
            )
            stmt.executeUpdate(
                "CREATE TABLE session_history_media_info (id INTEGER PRIMARY KEY, transcode_decision TEXT)",
            )
            stmt.executeUpdate("INSERT INTO users (user_id, username, friendly_name) VALUES (1, 'alice', 'Alice')")
            stmt.executeUpdate(
                "INSERT INTO session_history (id, reference_id, started, stopped, rating_key, user_id, user, paused_counter, " +
                    "view_offset, media_type) VALUES (1, 10, 1700000000, 1700001000, 'rk-1', 1, 'alice', 0, 950, 'movie')",
            )
            stmt.executeUpdate(
                "INSERT INTO session_history (id, reference_id, started, stopped, rating_key, user_id, user, paused_counter, " +
                    "view_offset, media_type) VALUES (2, 10, 1700001100, 1700002000, 'rk-1', 1, 'alice', 50, 1800, 'movie')",
            )
            stmt.executeUpdate(
                "INSERT INTO session_history (id, reference_id, started, stopped, rating_key, user_id, user, paused_counter, " +
                    "view_offset, media_type) VALUES (3, 20, 1700003000, 1700003600, 'rk-2', 99, 'guest', 10, 600, 'episode')",
            )
            stmt.executeUpdate("INSERT INTO session_history_metadata (id, title, duration) VALUES (1, 'Movie One', 2000)")
            stmt.executeUpdate("INSERT INTO session_history_metadata (id, title, duration) VALUES (2, 'Movie One', 2000)")
            stmt.executeUpdate("INSERT INTO session_history_metadata (id, title, duration) VALUES (3, 'Ep One', 1200)")
            stmt.executeUpdate("INSERT INTO session_history_media_info (id, transcode_decision) VALUES (1, 'direct play')")
            stmt.executeUpdate("INSERT INTO session_history_media_info (id, transcode_decision) VALUES (2, 'transcode')")
            stmt.executeUpdate("INSERT INTO session_history_media_info (id, transcode_decision) VALUES (3, 'copy')")
        }
    }
    return path
}

/**
 * Dual-DB (SQLite + PostgreSQL) contract tests for cross-module app wiring that combine
 * `:miru-persistence` with `:miru-api` (`AuthService`) or `:miru-app` (`TautulliImporterService` /
 * `MiruCanonicalHistoryImportPort`).
 */
fun appPersistenceContractSpec(handleProvider: () -> DatabaseHandle): TestFactory =
    funSpec {
        beforeEach {
            val handle = handleProvider()
            handle.openWriteConnection().use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate("DELETE FROM auth_accounts")
                    stmt.executeUpdate("DELETE FROM media_servers")
                }
            }
        }

        importerDualDbTests(handleProvider)
        authServiceDualDbTests(handleProvider)
    }

@Suppress("LongMethod")
private fun FunSpecRootScope.importerDualDbTests(handleProvider: () -> DatabaseHandle) {
    context("Importers & StatsCache dual-DB wiring") {
        test("TautulliImporterService imports idempotently and invalidates StatsResultCache on both SQLite and PostgreSQL") {
            val handle = handleProvider()
            val cache = StatsResultCache(maxBytes = 1024 * 1024, ttlMs = 60_000L)
            try {
                val servers = ExposedMediaServerRepository(handle).invalidatingStats(cache)
                val users = ExposedUserRepository(handle).invalidatingStats(cache)
                val history = ExposedPlaybackHistoryRepository(handle).invalidatingStats(cache)
                val overview = StatsOverviewService(analyticsQueryRepository = history, userRepository = users, statsCache = cache)

                overview.getOverviewStats(CONTRACT_ADMIN, "all").shouldBeRight().totalPlays shouldBe 0L

                val tempDir = Files.createTempDirectory("miru-contract-tautulli-")
                try {
                    val dbFile = createMinimalContractTautulliDb(tempDir.resolve("tautulli.db"))
                    val importer =
                        TautulliImporterService(
                            importPort =
                                MiruCanonicalHistoryImportPort(
                                    mediaServerRepository = servers,
                                    userRepository = users,
                                    playbackHistoryRepository = history,
                                ),
                        )

                    val dryRun = importer.import(dbFile, TautulliImportOptions(dryRun = true)).shouldBeRight()
                    dryRun.dryRun shouldBe true
                    dryRun.historyImported shouldBe 2
                    dryRun.historySkippedDuplicate shouldBe 0
                    servers.findAll().shouldBeRight().shouldBeEmpty()
                    overview.getOverviewStats(CONTRACT_ADMIN, "all").shouldBeRight().totalPlays shouldBe 0L

                    val first = importer.import(dbFile, TautulliImportOptions(dryRun = false)).shouldBeRight()
                    first.dryRun shouldBe false
                    first.usersDiscovered shouldBe 2
                    first.usersUpserted shouldBe 2
                    first.historyRowsRead shouldBe 3
                    first.historyImported shouldBe 2
                    first.historySkippedDuplicate shouldBe 0
                    overview.getOverviewStats(CONTRACT_ADMIN, "all").shouldBeRight().totalPlays shouldBe 2L

                    val second = importer.import(dbFile, TautulliImportOptions(dryRun = false)).shouldBeRight()
                    second.historyImported shouldBe 0
                    second.historySkippedDuplicate shouldBe 2
                    history.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 2L
                } finally {
                    tempDir.toFile().deleteRecursively()
                }
            } finally {
                cache.close()
            }
        }

        test("CanonicalHistoryImportPort enforces idempotency, dryRun parity, legacy keys, and fallback hashes on SQLite and PostgreSQL") {
            val handle = handleProvider()
            val servers = ExposedMediaServerRepository(handle)
            val users = ExposedUserRepository(handle)
            val history = ExposedPlaybackHistoryRepository(handle)

            servers.upsert(appSampleServer(id = "srv-canon-1", name = "Plex Primary", machineId = "mach-c1")).shouldBeRight()
            servers.upsert(appSampleServer(id = "srv-canon-2", name = "Plex Secondary", machineId = "mach-c2")).shouldBeRight()

            val legacyUser =
                users
                    .upsert(appSampleUser(id = "u-legacy", serverId = "srv-canon-1", externalUserId = "ext-1", username = "alice"))
                    .shouldBeRight()
            history
                .insertBatchIfAbsentByImportKey(
                    listOf(
                        PlaybackHistoryRecord(
                            id = "legacy-row-1",
                            serverId = "srv-canon-1",
                            userId = legacyUser.id,
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-1",
                                    mediaType = "movie",
                                    title = "Legacy Movie",
                                    durationMs = 3_600_000L,
                                ),
                            viewOffsetMs = 3_500_000L,
                            watchedDurationSec = 3_500,
                            pausedDurationSec = 0,
                            completionPercent = 97.2,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player = PlayerRecord(playerName = "Web"),
                            startedAtMs = 1_700_000_000_000L,
                            stoppedAtMs = 1_700_003_600_000L,
                            externalImportKey = "tautulli:legacy-99",
                        ),
                    ),
                ).shouldBeRight() shouldBe 1

            var invalidations = 0
            val port =
                MiruCanonicalHistoryImportPort(
                    mediaServerRepository = servers,
                    userRepository = users,
                    playbackHistoryRepository = history,
                    onHistoryImported = { invalidations++ },
                )
            val legacyResolver =
                LegacyImportKeyResolver { serverId, scopedKey ->
                    val prefix = "tautulli:$serverId:"
                    if (scopedKey.startsWith(prefix)) "tautulli:${scopedKey.removePrefix(prefix)}" else null
                }

            val canonicalRecords =
                listOf(
                    CanonicalImportRecord.Manifest(source = "tautulli", exportedAtMs = 1_700_010_000_000L, sourceServerType = "plex"),
                    CanonicalImportRecord.User(externalUserId = "ext-1", username = "alice", lastSeenAtMs = 1_700_005_000_000L),
                    CanonicalImportRecord.Play(
                        sourcePlayId = "legacy-99",
                        userExternalId = "ext-1",
                        media =
                            CanonicalImportMedia(
                                ratingKey = "rk-1",
                                mediaType = "movie",
                                title = "Legacy Movie",
                                durationMs = 3_600_000L,
                            ),
                        watchedDurationSec = 3_500,
                        startedAtMs = 1_700_000_000_000L,
                        stoppedAtMs = 1_700_003_600_000L,
                    ),
                    CanonicalImportRecord.Play(
                        sourcePlayId = "new-100",
                        userExternalId = "ext-1",
                        media =
                            CanonicalImportMedia(
                                ratingKey = "rk-2",
                                mediaType = "movie",
                                title = "Fresh Movie",
                                durationMs = 3_600_000L,
                            ),
                        watchedDurationSec = 3_500,
                        startedAtMs = 1_700_004_000_000L,
                        stoppedAtMs = 1_700_007_600_000L,
                    ),
                    CanonicalImportRecord.Play(
                        sourcePlayId = null,
                        userExternalId = "ext-1",
                        media =
                            CanonicalImportMedia(
                                ratingKey = "rk-3",
                                mediaType = "movie",
                                title = "Hash Movie",
                                durationMs = 3_600_000L,
                            ),
                        watchedDurationSec = 3_500,
                        startedAtMs = 1_700_008_000_000L,
                        stoppedAtMs = 1_700_011_600_000L,
                    ),
                    CanonicalImportRecord.Play(
                        sourcePlayId = "bad-1",
                        userExternalId = "ext-1",
                        media = CanonicalImportMedia(ratingKey = "rk-bad", mediaType = "movie", title = "   "),
                        startedAtMs = 1_700_012_000_000L,
                        stoppedAtMs = 1_700_013_000_000L,
                    ),
                )

            val dryRun =
                port
                    .importRecords(
                        records = canonicalRecords.asSequence(),
                        options = CanonicalImportOptions(serverId = "srv-canon-1", dryRun = true, legacyKeyResolver = legacyResolver),
                    ).shouldBeRight()
            dryRun.playsImported shouldBe 2
            dryRun.playsSkippedDuplicate shouldBe 1
            dryRun.malformedPlays shouldBe 1
            invalidations shouldBe 0
            history.query(HistoryFilter(serverId = "srv-canon-1")).shouldBeRight().totalCount shouldBe 1L

            val firstLive =
                port
                    .importRecords(
                        records = canonicalRecords.asSequence(),
                        options = CanonicalImportOptions(serverId = "srv-canon-1", dryRun = false, legacyKeyResolver = legacyResolver),
                    ).shouldBeRight()
            firstLive.playsImported shouldBe 2
            firstLive.playsSkippedDuplicate shouldBe 1
            firstLive.malformedPlays shouldBe 1
            invalidations shouldBe 1
            history.query(HistoryFilter(serverId = "srv-canon-1")).shouldBeRight().totalCount shouldBe 3L

            val secondLive =
                port
                    .importRecords(
                        records = canonicalRecords.asSequence(),
                        options = CanonicalImportOptions(serverId = "srv-canon-1", dryRun = false, legacyKeyResolver = legacyResolver),
                    ).shouldBeRight()
            secondLive.playsImported shouldBe 0
            secondLive.playsSkippedDuplicate shouldBe 3
            invalidations shouldBe 1

            val secondServer =
                port
                    .importRecords(
                        records = canonicalRecords.asSequence(),
                        options = CanonicalImportOptions(serverId = "srv-canon-2", dryRun = false, legacyKeyResolver = legacyResolver),
                    ).shouldBeRight()
            secondServer.playsImported shouldBe 3
            secondServer.playsSkippedDuplicate shouldBe 0
            invalidations shouldBe 2
            history.query(HistoryFilter(serverId = "srv-canon-2")).shouldBeRight().totalCount shouldBe 3L
        }
    }
}

@Suppress("LongMethod")
private fun FunSpecRootScope.authServiceDualDbTests(handleProvider: () -> DatabaseHandle) {
    context("AuthService limits & transactions") {
        test("stores accounts, display names and API key names at their longest, also in characters outside ASCII") {
            val handle = handleProvider()
            val accounts = ExposedAuthAccountRepository(handle)
            val apiKeys = ExposedApiKeyRepository(handle)
            val authService =
                AuthService(
                    accountRepository = accounts,
                    sessionRepository = ExposedAuthSessionRepository(handle),
                    apiKeyRepository = apiKeys,
                    userRepository = ExposedUserRepository(handle),
                    passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                    authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "limit-boundary-session-secret-32-chars"),
                )

            val username = "u".repeat(AuthService.MAX_USERNAME_LENGTH)
            val displayName = "🌸".repeat(AuthService.MAX_DISPLAY_NAME_LENGTH / 2)
            val created =
                authService
                    .createAccount(username = username, password = "Valid-pass-123", displayName = displayName)
                    .shouldBeRight()
            val stored = accounts.findById(created.account.id).shouldBeRight().shouldNotBeNull()
            stored.username shouldBe username
            stored.displayName shouldBe displayName
            authService
                .createAccount(username = "named", password = "Valid-pass-123", displayName = displayName + "x")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            val keyName = "名".repeat(AuthService.MAX_API_KEY_NAME_LENGTH)
            val key =
                authService
                    .createApiKey(accountId = created.account.id, name = keyName, role = MiruRole.USER, expiresAtMs = Long.MAX_VALUE)
                    .shouldBeRight()
            val storedKey = apiKeys.findById(key.record.id).shouldBeRight().shouldNotBeNull()
            storedKey.name shouldBe keyName
            storedKey.expiresAtMs shouldBe Long.MAX_VALUE
        }

        test("accepts linkedMediaUserIds at MAX_LINKED_MEDIA_USER_IDS and rejects one past it across account flows") {
            val handle = handleProvider()
            val servers = ExposedMediaServerRepository(handle)
            val users = ExposedUserRepository(handle)
            val authService =
                AuthService(
                    accountRepository = ExposedAuthAccountRepository(handle),
                    sessionRepository = ExposedAuthSessionRepository(handle),
                    apiKeyRepository = ExposedApiKeyRepository(handle),
                    userRepository = users,
                    passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                    authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "limit-boundary-session-secret-32-chars"),
                )

            val maxLinks = AuthService.MAX_LINKED_MEDIA_USER_IDS
            val allUserIds =
                (1..maxLinks)
                    .map { i ->
                        val serverId = "srv-cap-$i"
                        val userId = "u-cap-$i"
                        servers.upsert(appSampleServer(id = serverId, machineId = "machine-cap-$i")).shouldBeRight()
                        users
                            .upsert(appSampleUser(id = userId, serverId = serverId, externalUserId = "ext-$i", username = "user$i"))
                            .shouldBeRight()
                        userId
                    }.toSet()
            val overLimitIds = (1..(maxLinks + 1)).map { "u-cap-$it" }.toSet()

            authService
                .createAccount("at-limit", "Strong-pass-1234", linkedMediaUserIds = allUserIds)
                .shouldBeRight()
                .linkedMediaUserIds shouldHaveSize maxLinks
            authService
                .createAccount("over-limit", "Strong-pass-1234", linkedMediaUserIds = overLimitIds)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "linkedMediaUserIds"

            val account =
                authService
                    .createAccount("relink-target", "Strong-pass-1234")
                    .shouldBeRight()
                    .account
            authService
                .setLinkedMediaUsers(account.id, overLimitIds)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "linkedMediaUserIds"

            val overLimitDuplicates = List(maxLinks + 1) { "u-cap-1" }
            authService
                .createUnclaimedProfile("Too Many Links", overLimitDuplicates)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "linkedMediaUserIds"
        }

        test("AuthService runs account CRUD atomically with Argon2id outside tx and post-commit cache invalidation") {
            val handle = handleProvider()
            val runner = ExposedTransactionRunner(handle)
            val servers = ExposedMediaServerRepository(handle)
            val users = ExposedUserRepository(handle)
            val realAccounts = ExposedAuthAccountRepository(handle)
            val sessions = ExposedAuthSessionRepository(handle)
            val apiKeys = ExposedApiKeyRepository(handle)
            val suffix = UUID.randomUUID().toString().take(8)
            val serverId = "tx-auth-$suffix"
            servers.upsert(appSampleServer(serverId)).shouldBeRight()
            val user1 = users.upsert(appSampleUser("tx-au1-$suffix", serverId, username = "alice-$suffix")).shouldBeRight()
            val user2 = users.upsert(appSampleUser("tx-au2-$suffix", serverId, username = "bob-$suffix")).shouldBeRight()

            val findLinkedCalls = AtomicInteger(0)
            var failReplaceLinks = false
            val accounts =
                object : AuthAccountRepository by realAccounts {
                    override suspend fun findLinkedMediaUserIds(accountId: String): Either<MiruError.PersistenceError, Set<String>> {
                        findLinkedCalls.incrementAndGet()
                        return realAccounts.findLinkedMediaUserIds(accountId)
                    }

                    override suspend fun replaceLinkedMediaUserIds(
                        accountId: String,
                        mediaUserIds: Set<String>,
                        createdAtMs: Long,
                        linkMode: String?,
                    ): Either<MiruError.PersistenceError, Unit> {
                        if (failReplaceLinks) {
                            return MiruError.PersistenceError("replace_links", "injected link failure").left()
                        }
                        return realAccounts.replaceLinkedMediaUserIds(accountId, mediaUserIds, createdAtMs, linkMode)
                    }
                }

            val nowMs = 100_000L
            val authService =
                AuthService(
                    accountRepository = accounts,
                    sessionRepository = sessions,
                    apiKeyRepository = apiKeys,
                    userRepository = users,
                    passwordHasher = FastContractPasswordHasher,
                    authConfig = AuthConfig(sessionSecret = "0123456789abcdef0123456789abcdef"),
                    clock = { nowMs },
                    transactionRunner = runner,
                )

            val admin =
                authService
                    .createAccount(
                        username = "admin_$suffix",
                        password = "StrongPassword123!",
                        role = MiruRole.ADMIN,
                        linkedMediaUserIds = setOf(user1.id),
                    ).shouldBeRight()

            failReplaceLinks = true
            authService
                .createAccount(
                    username = "rollback_$suffix",
                    password = "StrongPassword123!",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf(user2.id),
                ).shouldBeLeft()
            failReplaceLinks = false
            realAccounts.findByNormalizedUsername("rollback_$suffix").shouldBeRight().shouldBeNull()

            val member =
                authService
                    .createAccount(
                        username = "member_$suffix",
                        password = "StrongPassword123!",
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf(user2.id),
                    ).shouldBeRight()

            findLinkedCalls.set(0)
            val listed = authService.listAccounts().shouldBeRight()
            listed.any { it.account.id == admin.account.id && it.linkedMediaUserIds == setOf(user1.id) } shouldBe true
            listed.any { it.account.id == member.account.id && it.linkedMediaUserIds == setOf(user2.id) } shouldBe true
            findLinkedCalls.get() shouldBe 0

            val login = authService.login("member_$suffix", "StrongPassword123!").shouldBeRight()
            authService.authenticateCookie(login.signedToken).shouldBeRight()

            authService
                .updateAccount(
                    id = member.account.id,
                    actingAccountId = admin.account.id,
                    displayName = "Member Updated",
                ).shouldBeRight()
                .account
                .displayName shouldBe "Member Updated"

            authService
                .setLinkedMediaUsers(member.account.id, emptySet())
                .shouldBeRight()
                .linkedMediaUserIds shouldBe emptySet()

            val relogin = authService.login("member_$suffix", "StrongPassword123!").shouldBeRight()
            val refreshed =
                authService
                    .changeOwnPassword(
                        principal = relogin.principal.copy(authSource = AuthSource.SESSION_COOKIE),
                        currentPassword = "StrongPassword123!",
                        newPassword = "NewStrongPassword456!",
                    ).shouldBeRight()
            refreshed.shouldNotBeNull()
            authService.authenticateCookie(relogin.signedToken).shouldBeLeft()
            authService.authenticateCookie(refreshed.signedToken).shouldBeRight()

            authService.deleteAccount(member.account.id, actingAccountId = admin.account.id).shouldBeRight()
            realAccounts.findById(member.account.id).shouldBeRight().shouldBeNull()
        }
    }
}
