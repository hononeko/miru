package app.hononeko.miru.persistence

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.PasswordHasher
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookServerScope
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.repository.CachingWebhookTargetRepository
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedApiKeyRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.persistence.repository.ExposedWebhookTargetRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.table.UsersTable
import app.hononeko.miru.analytics.cache.StatsInvalidatingMediaServerRepository
import app.hononeko.miru.analytics.cache.StatsInvalidatingPlaybackHistoryRepository
import app.hononeko.miru.analytics.cache.StatsInvalidatingUserRepository
import app.hononeko.miru.analytics.service.HistoryQueryParams
import app.hononeko.miru.analytics.service.HistoryQueryService
import app.hononeko.miru.service.StreamsAndUsersService
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.SessionStateEngine
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.core.spec.style.scopes.FunSpecRootScope
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private val TX_ADMIN = MiruPrincipal(accountId = "tx-admin", username = "txadmin", role = MiruRole.ADMIN)

private object FastTestPasswordHasher : PasswordHasher {
    val hashCalls = AtomicInteger()
    val verifyCalls = AtomicInteger()
    var activeTxSeenDuringHash = AtomicBoolean(false)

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

private fun testServer(
    id: String,
    name: String = "Server $id",
): MediaServerRecord =
    MediaServerRecord(
        id = id,
        name = name,
        serverType = "PLEX",
        machineId = "mach-$id",
        baseUrl = "http://$id.local:32400",
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
    )

private fun testUser(
    id: String,
    serverId: String,
    username: String = "user-$id",
): UserRecord =
    UserRecord(
        id = id,
        serverId = serverId,
        externalUserId = "ext-$id",
        username = username,
        displayName = username,
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
    )

private fun testWebhook(id: String): WebhookTargetRecord =
    WebhookTargetRecord(
        id = id,
        name = "Hook $id",
        url = "https://hooks.example.com/$id",
        enabled = true,
        subscribedEvents = listOf(WebhookEventType.TRANSCODE_STARTED),
        serverScope = WebhookServerScope.ALL,
        serverIds = emptyList(),
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
    )

private fun testStreamSnapshot(
    sessionKey: String,
    ratingKey: String,
    userExternalId: String,
    username: String,
    state: PlaybackState = PlaybackState.PLAYING,
): ActiveStreamSnapshot =
    ActiveStreamSnapshot(
        sessionId = "sid-$sessionKey",
        sessionKey = sessionKey,
        state = state,
        viewOffsetMs = 30_000L,
        media =
            StreamMedia(
                ratingKey = ratingKey,
                mediaType = MediaType.MOVIE,
                title = "Movie $ratingKey",
                durationMs = 120_000L,
            ),
        user = StreamUser(externalId = userExternalId, username = username),
        player =
            StreamPlayer(
                machineIdentifier = "player-$sessionKey",
                product = "Plex Web",
                location = StreamLocation.LAN,
                isLocal = true,
            ),
        technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_PLAY),
    )

fun transactionRunnerContractSpec(handleProvider: () -> DatabaseHandle): TestFactory =
    funSpec {
        registerBasicAndRollbackTests(handleProvider)
        registerCancellationAndNestingTests(handleProvider)
        registerPostCommitCacheTests(handleProvider)
        registerSessionEngineTransactionTests(handleProvider)
        registerAuthServiceTransactionTests(handleProvider)
        registerStreamsAndHistoryTransactionTests(handleProvider)
    }

private fun FunSpecRootScope.registerBasicAndRollbackTests(handleProvider: () -> DatabaseHandle) {
    test("DatabaseTransactionRunner.Noop executes blocks directly") {
        val writeRes = DatabaseTransactionRunner.Noop.withTransaction { "ok-write" }.shouldBeRight()
        writeRes shouldBe "ok-write"
        val readRes = DatabaseTransactionRunner.Noop.withReadTransaction { "ok-read" }.shouldBeRight()
        readRes shouldBe "ok-read"
        DatabaseTransactionRunner.Noop
            .withTransaction<String> { raise(MiruError.Conflict("boom")) }
            .shouldBeLeft()
            .shouldBeInstanceOf<MiruError.Conflict>()
    }

    test("withTransaction reuses one JdbcTransaction across repository calls and coroutine suspension") {
        val handle = handleProvider()
        val runner = ExposedTransactionRunner(handle)
        val servers = ExposedMediaServerRepository(handle)
        val users = ExposedUserRepository(handle)
        val suffix = UUID.randomUUID().toString().take(8)
        val serverId = "tx-reuse-$suffix"
        val userId = "tx-user-$suffix"

        val observedTxIds = mutableListOf<String>()

        runner
            .withTransaction("reuse_test") {
                handle.database
                    .exposedQuery("capture_1") {
                        observedTxIds += TransactionManager.current().transactionId
                    }.bind()
                servers.upsert(testServer(serverId)).bind()
                delay(5)
                withContext(Dispatchers.Default) {
                    // Uncommitted write must be visible to exposedReadQuery inside the same write tx
                    servers.findById(serverId).bind().shouldNotBeNull().id shouldBe serverId
                }
                users.upsert(testUser(userId, serverId)).bind()
                handle.readDatabase
                    .exposedReadQuery("capture_2") {
                        observedTxIds += TransactionManager.current().transactionId
                    }.bind()
            }.shouldBeRight()

        observedTxIds shouldHaveSize 2
        observedTxIds[0] shouldBe observedTxIds[1]
        servers.findById(serverId).shouldBeRight().shouldNotBeNull()
        users.findById(userId).shouldBeRight().shouldNotBeNull()
    }

    test("withTransaction rolls back all writes on Either.Left domain error") {
        val handle = handleProvider()
        val runner = ExposedTransactionRunner(handle)
        val servers = ExposedMediaServerRepository(handle)
        val users = ExposedUserRepository(handle)
        val suffix = UUID.randomUUID().toString().take(8)
        val serverId = "tx-left-$suffix"
        val userId = "tx-left-u-$suffix"

        val error =
            runner
                .withTransaction<Unit>("rollback_left") {
                    servers.upsert(testServer(serverId)).bind()
                    users.upsert(testUser(userId, serverId)).bind()
                    raise(MiruError.Conflict("abort after writes"))
                }.shouldBeLeft()

        error.shouldBeInstanceOf<MiruError.Conflict>()
        servers.findById(serverId).shouldBeRight().shouldBeNull()
        users.findById(userId).shouldBeRight().shouldBeNull()
    }

    test("withTransaction marks transaction rollback-only after caught SQL error") {
        val handle = handleProvider()
        val runner = ExposedTransactionRunner(handle)
        val servers = ExposedMediaServerRepository(handle)
        val suffix = UUID.randomUUID().toString().take(8)
        val serverId = "tx-rbonly-$suffix"

        val error =
            runner
                .withTransaction("caught_sql_error") {
                    servers.upsert(testServer(serverId)).bind()
                    // Trigger FK violation and swallow the Left instead of binding it
                    val fkFailure =
                        handle.database.exposedQuery("fk_fail") {
                            UsersTable.insert {
                                it[id] = "orphan-$suffix"
                                it[UsersTable.serverId] = "nonexistent-server-$suffix"
                                it[externalUserId] = "ext-orphan"
                                it[username] = "orphan"
                                it[createdAtMs] = 1_000L
                                it[updatedAtMs] = 1_000L
                            }
                        }
                    fkFailure.shouldBeLeft()
                    "caller-ignored-error"
                }.shouldBeLeft()

        error.shouldBeInstanceOf<MiruError.PersistenceError>()
        error.message shouldContain "rollback-only"
        servers.findById(serverId).shouldBeRight().shouldBeNull()
    }
}

private fun FunSpecRootScope.registerCancellationAndNestingTests(handleProvider: () -> DatabaseHandle) {
    test("withTransaction rolls back on uncaught exception and CancellationException without leaking connections") {
        val handle = handleProvider()
        val runner = ExposedTransactionRunner(handle)
        val servers = ExposedMediaServerRepository(handle)
        val suffix = UUID.randomUUID().toString().take(8)
        val exServerId = "tx-ex-$suffix"

        shouldThrow<IllegalArgumentException> {
            runner.withTransaction("uncaught_exception") {
                servers.upsert(testServer(exServerId)).bind()
                throw IllegalArgumentException("boom")
            }
        }
        servers.findById(exServerId).shouldBeRight().shouldBeNull()

        // Cancel more times than maxPoolSize to verify Hikari connections are always closed and returned
        val cancelIterations = (handle.dataSource.maximumPoolSize + 2).coerceAtLeast(3)
        repeat(cancelIterations) { idx ->
            val cancelServerId = "tx-cancel-$suffix-$idx"
            val entered = CompletableDeferred<Unit>()
            val job =
                launch(Dispatchers.Default) {
                    runner.withTransaction("cancel_test") {
                        servers.upsert(testServer(cancelServerId)).bind()
                        entered.complete(Unit)
                        delay(10_000)
                    }
                }
            entered.await()
            job.cancelAndJoin()
            servers.findById(cancelServerId).shouldBeRight().shouldBeNull()
        }

        // Pool must still be completely healthy after repeated cancellations
        val healthyServerId = "tx-healthy-$suffix"
        runner
            .withTransaction("post_cancel_write") {
                servers.upsert(testServer(healthyServerId)).bind()
            }.shouldBeRight()
        servers.findById(healthyServerId).shouldBeRight().shouldNotBeNull()
    }

    test("nested withTransaction and withReadTransaction reuse outer transaction and reject writes in read-only tx") {
        val handle = handleProvider()
        val runner = ExposedTransactionRunner(handle)
        val servers = ExposedMediaServerRepository(handle)
        val suffix = UUID.randomUUID().toString().take(8)
        val serverId = "tx-nested-$suffix"

        val txIds = mutableListOf<String>()
        runner
            .withTransaction("outer_write") {
                handle.database.exposedQuery("outer_id") { txIds += TransactionManager.current().transactionId }.bind()
                servers.upsert(testServer(serverId)).bind()

                runner
                    .withTransaction("inner_write") {
                        handle.database.exposedQuery("inner_write_id") { txIds += TransactionManager.current().transactionId }.bind()
                    }.bind()

                runner
                    .withReadTransaction("inner_read") {
                        handle.readDatabase.exposedReadQuery("inner_read_id") { txIds += TransactionManager.current().transactionId }.bind()
                        servers.findById(serverId).bind().shouldNotBeNull().id shouldBe serverId
                    }.bind()
            }.shouldBeRight()

        txIds shouldHaveSize 3
        txIds.distinct() shouldHaveSize 1

        // Inner write returning Left + bound by outer rolls back outer writes
        val rollbackNestedId = "tx-nested-rb-$suffix"
        runner
            .withTransaction<Unit>("outer_rb") {
                servers.upsert(testServer(rollbackNestedId)).bind()
                runner
                    .withTransaction<Unit>("inner_rb") {
                        raise(MiruError.Conflict("inner failure"))
                    }.bind()
            }.shouldBeLeft()
            .shouldBeInstanceOf<MiruError.Conflict>()
        servers.findById(rollbackNestedId).shouldBeRight().shouldBeNull()

        // Nested read-in-read reuses outer read transaction
        val readTxIds = mutableListOf<String>()
        runner
            .withReadTransaction("outer_read") {
                handle.readDatabase.exposedReadQuery("r1") { readTxIds += TransactionManager.current().transactionId }.bind()
                runner
                    .withReadTransaction("inner_read_2") {
                        handle.readDatabase.exposedReadQuery("r2") { readTxIds += TransactionManager.current().transactionId }.bind()
                    }.bind()
            }.shouldBeRight()
        readTxIds shouldHaveSize 2
        readTxIds[0] shouldBe readTxIds[1]

        // Write transaction and raw write query are both rejected inside withReadTransaction
        runner
            .withReadTransaction("read_guard") {
                val nestedWriteErr = runner.withTransaction("forbidden_nested_write") { Unit }.shouldBeLeft()
                nestedWriteErr.shouldBeInstanceOf<MiruError.PersistenceError>()
                nestedWriteErr.message shouldContain "Cannot start write transaction inside a read-only transaction"

                val directWriteErr = servers.upsert(testServer("tx-ro-fail-$suffix")).shouldBeLeft()
                directWriteErr.shouldBeInstanceOf<MiruError.PersistenceError>()
                directWriteErr.message shouldContain "Cannot execute write operation"
            }.shouldBeRight()
        servers.findById("tx-ro-fail-$suffix").shouldBeRight().shouldBeNull()
    }
}

private fun FunSpecRootScope.registerPostCommitCacheTests(handleProvider: () -> DatabaseHandle) {
    test("post-commit cache invalidation defers until commit, skips clean rollback, and fires immediately outside tx") {
        val handle = handleProvider()
        val runner = ExposedTransactionRunner(handle)
        val suffix = UUID.randomUUID().toString().take(8)

        val statsInvalidations = AtomicInteger()
        val rawServers = ExposedMediaServerRepository(handle)
        val cachingServers =
            CachingMediaServerRepository(
                delegate = StatsInvalidatingMediaServerRepository(rawServers, statsInvalidations::incrementAndGet),
            )
        val rawUsers = ExposedUserRepository(handle)
        val statsUsers = StatsInvalidatingUserRepository(rawUsers, statsInvalidations::incrementAndGet)
        val rawHooks = ExposedWebhookTargetRepository(handle)
        val cachingHooks = CachingWebhookTargetRepository(rawHooks)

        // Warm caches
        cachingServers.findAll().shouldBeRight()
        cachingHooks.findAll().shouldBeRight()
        val genBeforeRollback = cachingServers.snapshotGeneration()
        statsInvalidations.set(0)

        // Clean Either.Left rollback: caches must NOT be invalidated before or after rollback
        val rbServerId = "tx-cache-rb-$suffix"
        val rbHookId = "tx-hook-rb-$suffix"
        runner
            .withTransaction<Unit>("cache_rollback") {
                cachingServers.upsert(testServer(rbServerId)).bind()
                cachingHooks.insert(testWebhook(rbHookId)).bind()
                cachingServers.snapshotGeneration() shouldBe genBeforeRollback
                statsInvalidations.get() shouldBe 0
                raise(MiruError.Conflict("rollback caches"))
            }.shouldBeLeft()

        cachingServers.snapshotGeneration() shouldBe genBeforeRollback
        statsInvalidations.get() shouldBe 0
        cachingServers.findById(rbServerId).shouldBeRight().shouldBeNull()
        cachingHooks.findById(rbHookId).shouldBeRight().shouldBeNull()

        // Successful commit: invalidation stays deferred inside tx and runs strictly after commit
        val okServerId = "tx-cache-ok-$suffix"
        val okUserId = "tx-cache-u-$suffix"
        val okHookId = "tx-hook-ok-$suffix"
        val hookEvents = mutableListOf<String>()
        runner
            .withTransaction("cache_commit") {
                cachingServers.upsert(testServer(okServerId)).bind()
                statsUsers.upsert(testUser(okUserId, okServerId)).bind()
                cachingHooks.insert(testWebhook(okHookId)).bind()
                runAfterTransactionCommit { hookEvents += "after-commit" }

                // Still inside tx: deferred invalidations have not fired yet
                cachingServers.snapshotGeneration() shouldBe genBeforeRollback
                statsInvalidations.get() shouldBe 0
                hookEvents shouldBe emptyList()
            }.shouldBeRight()

        cachingServers.snapshotGeneration() shouldBe genBeforeRollback + 1
        statsInvalidations.get() shouldBe 2
        hookEvents shouldContainExactly listOf("after-commit")
        cachingServers.findById(okServerId).shouldBeRight().shouldNotBeNull()
        cachingHooks.findById(okHookId).shouldBeRight().shouldNotBeNull()

        // Outside a transaction, runAfterTransactionCommit runs immediately
        var immediateRan = false
        runAfterTransactionCommit { immediateRan = true }
        immediateRan shouldBe true

        // On thrown exception from delegate, invalidatingAfter invalidates immediately
        val throwingInvalidations = AtomicInteger()
        val throwingServers =
            CachingMediaServerRepository(
                delegate =
                    object : MediaServerRepository by rawServers {
                        override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
                            throw IllegalStateException("simulated crash")
                    },
            )
        val genBeforeThrow = throwingServers.snapshotGeneration()
        shouldThrow<IllegalStateException> {
            throwingServers.delete(okServerId)
        }
        throwingServers.snapshotGeneration() shouldBe genBeforeThrow + 1

        val throwingStatsHistory =
            StatsInvalidatingPlaybackHistoryRepository(
                delegate =
                    object : PlaybackHistoryRepository by ExposedPlaybackHistoryRepository(handle) {
                        override suspend fun finalizeActiveSession(
                            request: SessionFinalizationRequest,
                            historyIdGenerator: () -> String,
                        ): Either<MiruError.PersistenceError, SessionFinalizationOutcome> =
                            throw IllegalStateException("simulated finalize crash")
                    },
                invalidate = throwingInvalidations::incrementAndGet,
            )
        shouldThrow<IllegalStateException> {
            throwingStatsHistory.finalizeActiveSession(
                SessionFinalizationRequest(
                    session =
                        app.hononeko.miru.persistence.model.ActiveSessionRecord(
                            serverId = okServerId,
                            sessionKey = "k",
                            userId = okUserId,
                            media = MediaMetadataRecord(ratingKey = "rk", mediaType = "movie", title = "T", durationMs = 60_000L),
                            viewOffsetMs = 30_000L,
                            state = "stopped",
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player = PlayerRecord(playerName = "Web"),
                            startedAtMs = 1_000L,
                            lastSeenAtMs = 61_000L,
                        ),
                    watchedDurationSec = 60,
                    pausedDurationSec = 0,
                    completionPercent = 50.0,
                    isWatched = false,
                    peakStreamTech = StreamTechRecord(streamDecision = "direct_play"),
                    stoppedAtMs = 61_000L,
                    minPlayDurationSeconds = 10,
                    resumeMergeWindowSeconds = 0,
                    watchedThresholdPercent = 85,
                ),
            )
        }
        throwingInvalidations.get() shouldBe 1
    }
}

private fun FunSpecRootScope.registerSessionEngineTransactionTests(handleProvider: () -> DatabaseHandle) {
    test("SessionStateEngine keeps serverIdProvider outside tx and preserves in-memory state on DB rollback") {
        val handle = handleProvider()
        val runner = ExposedTransactionRunner(handle)
        val servers = ExposedMediaServerRepository(handle)
        val users = ExposedUserRepository(handle)
        val sessions = ExposedActiveSessionRepository(handle)
        val realHistory = ExposedPlaybackHistoryRepository(handle)
        val suffix = UUID.randomUUID().toString().take(8)
        val serverId = "tx-sse-$suffix"
        servers.upsert(testServer(serverId)).shouldBeRight()

        var failFinalizeOnCall = -1
        val finalizeCalls = AtomicInteger(0)
        val historyRepo =
            object : PlaybackHistoryRepository by realHistory {
                override suspend fun finalizeActiveSession(
                    request: SessionFinalizationRequest,
                    historyIdGenerator: () -> String,
                ): Either<MiruError.PersistenceError, SessionFinalizationOutcome> {
                    val call = finalizeCalls.incrementAndGet()
                    if (call == failFinalizeOnCall) {
                        return MiruError.PersistenceError("finalize", "injected failure").left()
                    }
                    return realHistory.finalizeActiveSession(request, historyIdGenerator)
                }
            }

        var txContextInsideServerIdProvider: ActiveDbTransactionContext? = null
        var nowMs = 10_000L
        val engine =
            SessionStateEngine(
                serverIdProvider = {
                    txContextInsideServerIdProvider = coroutineContext[ActiveDbTransactionContext]
                    serverId.right()
                },
                userRepository = users,
                activeSessionRepository = sessions,
                playbackHistoryRepository = historyRepo,
                config = SessionConfig(minPlayDurationSeconds = 10),
                clock = { nowMs },
                transactionRunner = runner,
            )

        val snap1 = testStreamSnapshot("s1", "rk1", "ext-1", "alice")
        val snap2 = testStreamSnapshot("s2", "rk2", "ext-2", "bob")
        engine.reconcile(listOf(snap1, snap2), ReconcileTrigger.PERIODIC).shouldBeRight() shouldHaveSize 2
        txContextInsideServerIdProvider.shouldBeNull()

        val versionBeforeFail = engine.sessionSetVersion()
        nowMs = 60_000L

        // Fail on the second session during closeAllSessionsForServer -> first finalization must roll back too!
        finalizeCalls.set(0)
        failFinalizeOnCall = 2
        engine.closeAllSessionsForServer(serverId).shouldBeLeft()

        // In-memory state and DB state must both remain untouched
        engine.currentSessions() shouldHaveSize 2
        engine.sessionSetVersion() shouldBe versionBeforeFail
        sessions.findByServer(serverId).shouldBeRight() shouldHaveSize 2

        // Retry cleanly -> both finalize in one transaction
        failFinalizeOnCall = -1
        engine.closeAllSessionsForServer(serverId).shouldBeRight() shouldHaveSize 2
        engine.currentSessions() shouldHaveSize 0
        sessions.findByServer(serverId).shouldBeRight() shouldHaveSize 0
    }
}

private fun FunSpecRootScope.registerAuthServiceTransactionTests(handleProvider: () -> DatabaseHandle) {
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
        servers.upsert(testServer(serverId)).shouldBeRight()
        val user1 = users.upsert(testUser("tx-au1-$suffix", serverId, "alice-$suffix")).shouldBeRight()
        val user2 = users.upsert(testUser("tx-au2-$suffix", serverId, "bob-$suffix")).shouldBeRight()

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
                passwordHasher = FastTestPasswordHasher,
                authConfig = AuthConfig(sessionSecret = "0123456789abcdef0123456789abcdef"),
                clock = { nowMs },
                transactionRunner = runner,
            )

        // Create admin + check rollback when link assignment fails in createAccount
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

        // Create second account successfully and verify listAccounts / listAccountResponses avoid N+1
        val member =
            authService
                .createAccount(
                    username = "member_$suffix",
                    password = "StrongPassword123!",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf(user2.id),
                ).shouldBeRight()

        findLinkedCalls.set(0)
        val listed = authService.listAccountResponses().shouldBeRight()
        listed.any { it.id == admin.account.id && it.linkedMediaUserIds == listOf(user1.id) } shouldBe true
        listed.any { it.id == member.account.id && it.linkedMediaUserIds == listOf(user2.id) } shouldBe true
        findLinkedCalls.get() shouldBe 0

        // Login member to populate principalCache, then updateAccount, setLinkedMediaUsers, changeOwnPassword, deleteAccount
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
        // Old session token was revoked atomically; new session works
        authService.authenticateCookie(relogin.signedToken).shouldBeLeft()
        authService.authenticateCookie(refreshed.signedToken).shouldBeRight()

        authService.deleteAccount(member.account.id, actingAccountId = admin.account.id).shouldBeRight()
        realAccounts.findById(member.account.id).shouldBeRight().shouldBeNull()
    }
}

private fun FunSpecRootScope.registerStreamsAndHistoryTransactionTests(handleProvider: () -> DatabaseHandle) {
    test("StreamsAndUsersService and HistoryAndStatsService run cleanly inside transactionRunner") {
        val handle = handleProvider()
        val runner = ExposedTransactionRunner(handle)
        val servers = ExposedMediaServerRepository(handle)
        val users = ExposedUserRepository(handle)
        val sessions = ExposedActiveSessionRepository(handle)
        val history = ExposedPlaybackHistoryRepository(handle)
        val accounts = ExposedAuthAccountRepository(handle)
        val library = ExposedLibraryRepository(handle)
        val suffix = UUID.randomUUID().toString().take(8)
        val serverId = "tx-svc-$suffix"
        servers.upsert(testServer(serverId)).shouldBeRight()
        val user = users.upsert(testUser("tx-su-$suffix", serverId, "viewer-$suffix")).shouldBeRight()
        val playId = "tx-play-$suffix"
        history
            .insert(
                PlaybackHistoryRecord(
                    id = playId,
                    serverId = serverId,
                    userId = user.id,
                    media = MediaMetadataRecord(ratingKey = "rk-svc", mediaType = "movie", title = "Svc Movie", durationMs = 120_000L),
                    viewOffsetMs = 110_000L,
                    watchedDurationSec = 110,
                    completionPercent = 91.6,
                    isWatched = true,
                    streamTech = StreamTechRecord(streamDecision = "direct_play"),
                    player = PlayerRecord(playerName = "Web"),
                    startedAtMs = 1_000L,
                    stoppedAtMs = 111_000L,
                ),
            ).shouldBeRight()

        val profileChangedIds = mutableListOf<String>()
        var txInLiveTechProvider: ActiveDbTransactionContext? = null
        val streamsService =
            StreamsAndUsersService(
                activeSessionRepository = sessions,
                userRepository = users,
                playbackHistoryRepository = history,
                liveTechnicalProvider = {
                    txInLiveTechProvider = coroutineContext[ActiveDbTransactionContext]
                    emptyMap()
                },
                mediaServerRepository = servers,
                authAccountRepository = accounts,
                onAccountProfileChanged = { profileChangedIds += it },
                libraryRepository = library,
                transactionRunner = runner,
            )
        val historyService =
            HistoryQueryService(
                historyReadRepository = history,
                analyticsQueryRepository = history,
                userRepository = users,
                mediaServerRepository = servers,
                authAccountRepository = accounts,
                libraryRepository = library,
                transactionRunner = runner,
            )

        streamsService.listActiveStreams(TX_ADMIN, serverId = serverId).shouldBeRight().totalCount shouldBe 0
        txInLiveTechProvider.shouldBeNull()

        streamsService.listUsers(TX_ADMIN, serverId = serverId).shouldBeRight().users.any { it.id == user.id } shouldBe true
        streamsService.getUserDetail(TX_ADMIN, user.id, serverId = serverId).shouldBeRight().totalPlays shouldBe 1L

        val updated = streamsService.updateUserDisplayName(TX_ADMIN, user.id, "Friendly Viewer").shouldBeRight()
        updated.user.displayName shouldBe "Friendly Viewer"
        profileChangedIds shouldBe emptyList()

        val page = historyService.queryHistory(TX_ADMIN, HistoryQueryParams(serverId = serverId)).shouldBeRight()
        page.totalCount shouldBe 1L
        historyService.getHistoryDetail(TX_ADMIN, playId).shouldBeRight().record.media.title shouldBe "Svc Movie"
    }
}
