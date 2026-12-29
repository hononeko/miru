package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.analytics.service.LibraryQueryService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.BackupConfig
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.createDatabaseBackupService
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.library.LibrarySyncMode
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.miruModule
import app.hononeko.miru.notification.NotificationChannel
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedBackupS3ConfigRepository
import app.hononeko.miru.persistence.exposed.ExposedBackupSettingsRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedScheduledJobRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.MediaRouteDeps
import app.hononeko.miru.runtime.OperationsRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.engine.ScheduledJobService
import app.hononeko.miru.service.DatabaseBackupService
import app.hononeko.miru.library.LibrarySyncTrigger
import app.hononeko.miru.session.event.SessionEvent
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.cookie
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readLine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private data class NotificationSseFrame(
    val id: String?,
    val event: String,
    val data: String,
)

private class NotificationTestHarness(
    val dir: Path,
    val dbHandle: DatabaseHandle,
    val scope: CoroutineScope,
    val authService: AuthService,
    val streamsService: StreamsAndUsersService,
    val libraryQueryService: LibraryQueryService,
    val scheduledJobService: ScheduledJobService,
    val backupService: DatabaseBackupService,
    val notificationBus: UserNotificationBus,
    val appConfig: AppConfig,
) : AutoCloseable {
    override fun close() {
        scope.cancel()
        dbHandle.close()
        dir.toFile().deleteRecursively()
    }
}

private fun createNotificationTestHarness(
    jobFail: Boolean = false,
): NotificationTestHarness {
    val buildTmp = Path.of("build/tmp").toAbsolutePath().normalize()
    Files.createDirectories(buildTmp)
    val dir = Files.createTempDirectory(buildTmp, "miru-user-notify-sse-")
    val dbPath = dir.resolve("miru.db").toString()
    val backupDir = dir.resolve("backups").toString()
    val dbHandle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val serverRepo = ExposedMediaServerRepository(dbHandle)
    val userRepo = ExposedUserRepository(dbHandle)
    val accountRepo = ExposedAuthAccountRepository(dbHandle)
    val sessionRepo = ExposedAuthSessionRepository(dbHandle)
    val apiKeyRepo = ExposedApiKeyRepository(dbHandle)
    val activeSessionRepo = ExposedActiveSessionRepository(dbHandle)
    val historyRepo = ExposedPlaybackHistoryRepository(dbHandle)
    val libraryRepo = ExposedLibraryRepository(dbHandle)
    val scheduledJobRepo = ExposedScheduledJobRepository(dbHandle)
    val backupSettingsRepo = ExposedBackupSettingsRepository(dbHandle)
    val backupS3Repo = ExposedBackupS3ConfigRepository(dbHandle)

    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 0),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth =
                AuthConfig(
                    mode = AuthMode.LOCAL,
                    sessionSecret = TestCredentials.sessionSecret(),
                ),
            security = SecurityConfig(encryptionKey = TestCredentials.encryptionKey()),
            backup = BackupConfig(dir = backupDir),
        )
    val authService =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = sessionRepo,
            apiKeyRepository = apiKeyRepo,
            userRepository = userRepo,
            authConfig = appConfig.auth,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(iterations = 1, memoryKb = 1024, parallelism = 1)),
        )
    val streamsService =
        StreamsAndUsersService(
            activeSessionRepository = activeSessionRepo,
            userRepository = userRepo,
            playbackHistoryRepository = historyRepo,
            mediaServerRepository = serverRepo,
            authAccountRepository = accountRepo,
        )
    val libraryQueryService =
        LibraryQueryService(
            libraryRepository = libraryRepo,
            mediaServerRepository = serverRepo,
        )
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val scheduledJobService =
        ScheduledJobService(
            repository = scheduledJobRepo,
            definitions =
                listOf(
                    ScheduledJobDefinition(
                        id = "test_manual_task",
                        name = "Test Manual Task",
                        description = "Triggers manual notification",
                        category = "system",
                        defaultCron = "0 3 * * *",
                        action = {
                            if (jobFail) {
                                Either.Left(MiruError.UpstreamUnavailable("task", "Upstream unreachable"))
                            } else {
                                Either.Right("Processed 7 records")
                            }
                        },
                    ),
                ),
            scope = scope,
        )
    val backupService =
        createDatabaseBackupService(
            appConfig = appConfig,
            appVersion = "1.0.0-test",
            databaseHandle = dbHandle,
            settingsRepository = backupSettingsRepo,
            s3ConfigRepository = backupS3Repo,
        )
    return NotificationTestHarness(
        dir = dir,
        dbHandle = dbHandle,
        scope = scope,
        authService = authService,
        streamsService = streamsService,
        libraryQueryService = libraryQueryService,
        scheduledJobService = scheduledJobService,
        backupService = backupService,
        notificationBus = UserNotificationBus(bootNonce = "testboot"),
        appConfig = appConfig,
    )
}

private suspend fun readNextSseFrame(channel: io.ktor.utils.io.ByteReadChannel): NotificationSseFrame? {
    var eventName: String? = null
    var eventId: String? = null
    val dataLines = mutableListOf<String>()
    while (true) {
        val line = channel.readLine() ?: return null
        if (line.isEmpty()) {
            if (eventName != null || dataLines.isNotEmpty()) {
                return NotificationSseFrame(
                    id = eventId,
                    event = eventName ?: "message",
                    data = dataLines.joinToString("\n"),
                )
            }
            continue
        }
        when {
            line.startsWith("event:") -> eventName = line.removePrefix("event:").trim()
            line.startsWith("id:") -> eventId = line.removePrefix("id:").trim()
            line.startsWith("data:") -> dataLines += line.removePrefix("data:").trimStart()
        }
    }
}

class UserNotificationSseTest :
    FunSpec({
        test("delivers SSE user_notification strictly to the target account and replays via Last-Event-ID and afterNotificationId") {
            createNotificationTestHarness().use { harness ->
                val adminA =
                    harness.authService
                        .setupInitialAdmin(TestCredentials.username("admin_a"), TestCredentials.password())
                        .shouldBeRight()
                val passwordB = TestCredentials.password()
                val adminBAccount =
                    harness.authService
                        .createAccount(
                            username = TestCredentials.username("admin_b"),
                            password = passwordB,
                            role = MiruRole.ADMIN,
                        ).shouldBeRight()
                val adminBSession = harness.authService.login(adminBAccount.account.username, passwordB).shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            serverOptions = HttpServerOptions(sseKeepaliveInterval = 30.seconds),
                            auth = AuthRouteDeps(authService = harness.authService),
                            streaming =
                                StreamingRouteDeps(
                                    streamsAndUsersService = harness.streamsService,
                                    sessionEvents = MutableSharedFlow<SessionEvent>(),
                                    userNotificationBus = harness.notificationBus,
                                ),
                        )
                    }

                    val framesA = Channel<NotificationSseFrame>(Channel.UNLIMITED)
                    val framesB = Channel<NotificationSseFrame>(Channel.UNLIMITED)
                    val readyA = CompletableDeferred<String>()
                    val readyB = CompletableDeferred<String>()

                    val jobA =
                        launch {
                            client
                                .prepareGet("/api/v1/streams/events") {
                                    cookie(SESSION_COOKIE_NAME, adminA.signedToken)
                                }.execute { resp ->
                                    val ch = resp.bodyAsChannel()
                                    val snap = readNextSseFrame(ch).shouldNotBeNull()
                                    readyA.complete(snap.id.orEmpty())
                                    while (true) {
                                        val frame = readNextSseFrame(ch) ?: break
                                        framesA.send(frame)
                                    }
                                }
                        }
                    val jobB =
                        launch {
                            client
                                .prepareGet("/api/v1/streams/events") {
                                    cookie(SESSION_COOKIE_NAME, adminBSession.signedToken)
                                }.execute { resp ->
                                    val ch = resp.bodyAsChannel()
                                    val snap = readNextSseFrame(ch).shouldNotBeNull()
                                    readyB.complete(snap.id.orEmpty())
                                    while (true) {
                                        val frame = readNextSseFrame(ch) ?: break
                                        framesB.send(frame)
                                    }
                                }
                        }

                    val cursorA = withTimeout(5.seconds) { readyA.await() }
                    withTimeout(5.seconds) { readyB.await() }
                    cursorA shouldBe "testboot-0"

                    harness.notificationBus.emit(
                        UserNotification(
                            targetAccountId = adminA.principal.accountId,
                            kind = UserNotificationKind.LIBRARY_SYNC_COMPLETED,
                            severity = UserNotificationSeverity.SUCCESS,
                            title = "Libraries synced",
                            detail = "Synced 2 sections (15 items)",
                            inlineScope = "libraries:sync",
                            actionHref = "/libraries",
                            actionLabel = "View libraries",
                            createdAtMs = System.currentTimeMillis(),
                        ),
                    )

                    val receivedA = withTimeout(5.seconds) { framesA.receive() }
                    receivedA.event shouldBe "user_notification"
                    receivedA.id shouldBe "testboot-1"
                    val dtoA = MiruJson.decodeFromString<UserNotificationEventDto>(receivedA.data)
                    dtoA.title shouldBe "Libraries synced"
                    dtoA.inlineScope shouldBe "libraries:sync"
                    dtoA.actionHref shouldBe "/libraries"
                    dtoA.channels shouldBe listOf("in_app")

                    // Notifications without IN_APP are omitted from SSE live frames and replay.
                    harness.notificationBus.emit(
                        UserNotification(
                            targetAccountId = adminA.principal.accountId,
                            kind = UserNotificationKind.BACKUP_CREATED,
                            severity = UserNotificationSeverity.SUCCESS,
                            title = "Push only notice",
                            createdAtMs = System.currentTimeMillis(),
                            channels = setOf(NotificationChannel.BROWSER_PUSH),
                        ),
                    )
                    withTimeoutOrNull(150.milliseconds) { framesA.receive() } shouldBe null

                    // Admin B must NOT receive Admin A's notification.
                    withTimeoutOrNull(250.milliseconds) { framesB.receive() } shouldBe null

                    jobA.cancelAndJoin()
                    jobB.cancelAndJoin()

                    // Emit a second notification while Admin A is disconnected, then reconnect with Last-Event-ID.
                    harness.notificationBus.emit(
                        UserNotification(
                            targetAccountId = adminA.principal.accountId,
                            kind = UserNotificationKind.BACKUP_CREATED,
                            severity = UserNotificationSeverity.SUCCESS,
                            title = "Backup created",
                            createdAtMs = System.currentTimeMillis(),
                        ),
                    )

                    val replayedViaHeader = CompletableDeferred<NotificationSseFrame>()
                    val snapshotViaHeader = CompletableDeferred<NotificationSseFrame>()
                    val replayHeaderJob =
                        launch {
                            client
                                .prepareGet("/api/v1/streams/events") {
                                    cookie(SESSION_COOKIE_NAME, adminA.signedToken)
                                    header("Last-Event-ID", "testboot-1")
                                }.execute { resp ->
                                    val ch = resp.bodyAsChannel()
                                    snapshotViaHeader.complete(readNextSseFrame(ch).shouldNotBeNull())
                                    replayedViaHeader.complete(readNextSseFrame(ch).shouldNotBeNull())
                                }
                        }
                    // Reconnecting snapshot must NOT overwrite the client's Last-Event-ID before replay is delivered.
                    withTimeout(5.seconds) { snapshotViaHeader.await() }.id shouldBe null
                    val headerFrame = withTimeout(5.seconds) { replayedViaHeader.await() }
                    headerFrame.id shouldBe "testboot-3"
                    val replayedDto = MiruJson.decodeFromString<UserNotificationEventDto>(headerFrame.data)
                    replayedDto.title shouldBe "Backup created"
                    replayedDto.channels shouldBe listOf("in_app", "browser_push")
                    replayHeaderJob.cancelAndJoin()

                    // Also replay via afterNotificationId query parameter (used after full browser reload).
                    val replayedViaQuery = CompletableDeferred<NotificationSseFrame>()
                    val replayQueryJob =
                        launch {
                            client
                                .prepareGet("/api/v1/streams/events?afterNotificationId=testboot-1") {
                                    cookie(SESSION_COOKIE_NAME, adminA.signedToken)
                                }.execute { resp ->
                                    val ch = resp.bodyAsChannel()
                                    readNextSseFrame(ch).shouldNotBeNull() // snapshot
                                    replayedViaQuery.complete(readNextSseFrame(ch).shouldNotBeNull())
                                }
                        }
                    val queryFrame = withTimeout(5.seconds) { replayedViaQuery.await() }
                    queryFrame.id shouldBe "testboot-3"
                    replayQueryJob.cancelAndJoin()
                }
            }
        }

        test("emits per-account notifications from library sync, manual scheduled task, and backup routes while suppressing API keys") {
            createNotificationTestHarness().use { harness ->
                val admin =
                    harness.authService
                        .setupInitialAdmin(TestCredentials.username("ops_admin"), TestCredentials.password())
                        .shouldBeRight()
                val apiKey =
                    harness.authService
                        .createApiKey(accountId = admin.principal.accountId, name = "automation", role = MiruRole.ADMIN)
                        .shouldBeRight()
                val startCursor = harness.notificationBus.currentCursor()
                var failSync = false
                var conflictSync = false
                var partialFailedSections = 0

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            media =
                                MediaRouteDeps(
                                    libraryQueryService = harness.libraryQueryService,
                                    librarySyncTrigger =
                                        LibrarySyncTrigger { deep, _ ->
                                            when {
                                                conflictSync ->
                                                    Either.Left(MiruError.Conflict("No library-capable servers configured"))
                                                failSync ->
                                                    Either.Left(MiruError.UpstreamUnavailable("plex", "Server offline"))
                                                else ->
                                                    Either.Right(
                                                        LibrarySyncSummary(
                                                            mode = if (deep) LibrarySyncMode.DEEP else LibrarySyncMode.FAST,
                                                            syncedSections = 3,
                                                            failedSections = partialFailedSections,
                                                            totalItemsSynced = 120,
                                                            snapshotsCreated = 3,
                                                            prunedItems = 0,
                                                            syncedAtMs = 1_000L,
                                                        ),
                                                    )
                                            }
                                        },
                                ),
                            streaming =
                                StreamingRouteDeps(
                                    streamsAndUsersService = harness.streamsService,
                                    userNotificationBus = harness.notificationBus,
                                ),
                            operations =
                                OperationsRouteDeps(
                                    scheduledJobService = harness.scheduledJobService,
                                    databaseBackupService = harness.backupService,
                                ),
                        )
                    }

                    // 1. API-key library sync should NOT emit an interactive toast notification.
                    val apiSyncResp =
                        client.post("/api/v1/libraries/sync") {
                            header("X-Api-Key", apiKey.rawKey)
                        }
                    apiSyncResp.status shouldBe HttpStatusCode.OK
                    harness.notificationBus.recentForAccount(admin.principal.accountId, startCursor).shouldBeEmpty()

                    // 2. Interactive cookie quick library sync (?deep=false) emits IN_APP_ONLY; deep sync promotes BROWSER_PUSH.
                    val quickSyncResp =
                        client.post("/api/v1/libraries/sync?deep=false") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    quickSyncResp.status shouldBe HttpStatusCode.OK

                    val deepSyncResp =
                        client.post("/api/v1/libraries/sync?deep=true") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    deepSyncResp.status shouldBe HttpStatusCode.OK

                    // Partial-failure FAST sync promotes to WARNING + IN_APP_AND_PUSH.
                    partialFailedSections = 1
                    val partialSyncResp =
                        client.post("/api/v1/libraries/sync?deep=false") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    partialSyncResp.status shouldBe HttpStatusCode.OK
                    partialFailedSections = 0

                    // Client/conflict errors on library sync must NOT emit LIBRARY_SYNC_FAILED.
                    conflictSync = true
                    val conflictSyncResp =
                        client.post("/api/v1/libraries/sync") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    conflictSyncResp.status shouldBe HttpStatusCode.Conflict
                    conflictSync = false

                    // 3. Failing library sync emits LIBRARY_SYNC_FAILED (IN_APP_AND_PUSH).
                    failSync = true
                    val failedSyncResp =
                        client.post("/api/v1/libraries/sync") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    failedSyncResp.status shouldBe HttpStatusCode.BadGateway

                    // 4. Manual scheduled job run emits SCHEDULED_JOB_COMPLETED (IN_APP_ONLY).
                    val jobResp =
                        client.post("/api/v1/admin/jobs/test_manual_task/run") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    jobResp.status shouldBe HttpStatusCode.OK

                    // 5. Manual backup create (IN_APP_AND_PUSH) & verify (IN_APP_ONLY).
                    val backupResp =
                        client.post("/api/v1/admin/backups") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    backupResp.status shouldBe HttpStatusCode.Created
                    val createdBackup = MiruJson.decodeFromString<BackupRecordDto>(backupResp.bodyAsText())

                    val verifyResp =
                        client.post("/api/v1/admin/backups/${createdBackup.id}/verify") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    verifyResp.status shouldBe HttpStatusCode.OK

                    val emitted = harness.notificationBus.recentForAccount(admin.principal.accountId, startCursor)
                    emitted shouldHaveSize 7
                    emitted.map { it.kind } shouldBe
                        listOf(
                            UserNotificationKind.LIBRARY_SYNC_COMPLETED,
                            UserNotificationKind.LIBRARY_SYNC_COMPLETED,
                            UserNotificationKind.LIBRARY_SYNC_COMPLETED,
                            UserNotificationKind.LIBRARY_SYNC_FAILED,
                            UserNotificationKind.SCHEDULED_JOB_COMPLETED,
                            UserNotificationKind.BACKUP_CREATED,
                            UserNotificationKind.BACKUP_VERIFIED,
                        )
                    emitted[0].detail shouldBe "Synced 3 sections (120 items)"
                    emitted[0].inlineScope shouldBe "libraries:sync"
                    emitted[0].channels shouldBe NotificationChannel.IN_APP_ONLY
                    emitted[1].channels shouldBe NotificationChannel.IN_APP_AND_PUSH
                    emitted[2].severity shouldBe UserNotificationSeverity.WARNING
                    emitted[2].title shouldBe "Library sync completed with warnings"
                    emitted[2].detail shouldBe "Synced 3 sections (120 items); 1 section failed"
                    emitted[2].channels shouldBe NotificationChannel.IN_APP_AND_PUSH
                    emitted[3].severity shouldBe UserNotificationSeverity.ERROR
                    emitted[3].channels shouldBe NotificationChannel.IN_APP_AND_PUSH
                    emitted[4].title shouldBe "Test Manual Task completed"
                    emitted[4].detail shouldBe "Processed 7 records"
                    emitted[4].inlineScope shouldBe "admin:tasks"
                    emitted[4].channels shouldBe NotificationChannel.IN_APP_ONLY
                    emitted[5].title shouldBe "Backup created"
                    emitted[5].inlineScope shouldBe "admin:backups"
                    emitted[5].channels shouldBe NotificationChannel.IN_APP_AND_PUSH
                    emitted[6].title shouldBe "Backup verified"
                    emitted[6].detail.shouldNotBeNull() shouldContain createdBackup.filename
                    emitted[6].channels shouldBe NotificationChannel.IN_APP_ONLY
                }
            }
        }
    })
