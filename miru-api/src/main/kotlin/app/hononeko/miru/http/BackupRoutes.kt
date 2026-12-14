package app.hononeko.miru.http

import app.hononeko.miru.auth.requireAdmin
import app.hononeko.miru.auth.requireMiruPrincipal
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.DatabaseBackupService
import arrow.core.raise.either
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.StandardOpenOption

private const val BACKUPS_LEADER_ONLY_DETAIL =
    "Database backup creation, verification, and deletion are only accepted by the active leader instance."
private const val DOWNLOAD_BUFFER_BYTES = 64 * 1024
private const val HEADER_BACKUP_SHA256 = "X-Miru-Backup-Sha256"

fun Route.backupRoutes(
    backupService: DatabaseBackupService,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAdmin {
        route("/api/v1/admin/backups") {
            get {
                val result =
                    either {
                        call.requireMiruPrincipal().bind().requireAdmin().bind()
                        backupService.getOverview().bind().toDto()
                    }
                call.respondEither(result)
            }

            get("/{id}/download") {
                val id = call.parameters["id"].orEmpty()
                val handleResult =
                    either {
                        call.requireMiruPrincipal().bind().requireAdmin().bind()
                        backupService.prepareDownload(id).bind()
                    }
                val handle =
                    handleResult.fold(
                        ifLeft = { error ->
                            call.respondError(error)
                            return@get
                        },
                        ifRight = { it },
                    )
                val disposition =
                    ContentDisposition.Attachment
                        .withParameter(ContentDisposition.Parameters.FileName, handle.filename)
                        .toString()
                call.response.header(HttpHeaders.ContentDisposition, disposition)
                call.response.header(HttpHeaders.ContentLength, handle.sizeBytes.toString())
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.response.header("X-Content-Type-Options", "nosniff")
                handle.sha256?.takeIf { it.isNotBlank() }?.let { sha ->
                    call.response.header(HttpHeaders.ETag, "\"$sha\"")
                    call.response.header(HEADER_BACKUP_SHA256, sha)
                }
                call.respondOutputStream(
                    contentType = ContentType.Application.GZip,
                    status = HttpStatusCode.OK,
                ) {
                    val out = this
                    withContext(Dispatchers.IO) {
                        val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                        Files.newInputStream(handle.path, StandardOpenOption.READ).use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                            }
                            out.flush()
                        }
                    }
                }
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = BACKUPS_LEADER_ONLY_DETAIL,
            ) {
                post {
                    val request = call.receiveOptionalCreateBackupRequest()
                    val result =
                        either {
                            call.requireMiruPrincipal().bind().requireAdmin().bind()
                            backupService
                                .createBackup(
                                    trigger = BackupTrigger.MANUAL,
                                    note = request.note,
                                ).bind()
                                .toDto()
                        }
                    call.respondEither(result, successStatus = HttpStatusCode.Created)
                }

                post("/{id}/verify") {
                    val id = call.parameters["id"].orEmpty()
                    val result =
                        either {
                            call.requireMiruPrincipal().bind().requireAdmin().bind()
                            backupService.verifyBackup(id).bind().toDto()
                        }
                    call.respondEither(result)
                }

                delete("/{id}") {
                    val id = call.parameters["id"].orEmpty()
                    val result =
                        either {
                            call.requireMiruPrincipal().bind().requireAdmin().bind()
                            backupService.deleteBackup(id).bind()
                        }
                    result.fold(
                        ifLeft = { error -> call.respondError(error) },
                        ifRight = { call.respond(HttpStatusCode.NoContent) },
                    )
                }
            }
        }
    }
}

private suspend fun ApplicationCall.receiveOptionalCreateBackupRequest(): CreateBackupRequest {
    val contentLength = request.contentLength()
    val hasContentType = request.contentType() != ContentType.Any
    if ((contentLength == null || contentLength == 0L) && !hasContentType) {
        return CreateBackupRequest()
    }
    if (contentLength == 0L) {
        return CreateBackupRequest()
    }
    return receive<CreateBackupRequest>()
}
