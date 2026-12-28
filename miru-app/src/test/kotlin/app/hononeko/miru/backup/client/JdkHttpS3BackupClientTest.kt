package app.hononeko.miru.backup.client

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import app.hononeko.miru.backup.S3SigV4Signer
import app.hononeko.miru.backup.S3TargetSettings

class JdkHttpS3BackupClientTest :
    FunSpec({
        test("handles HeadBucket, single-part PutObject, paginated ListObjectsV2, streaming GetObject, and DeleteObject") {
            val objects = ConcurrentHashMap<String, ByteArray>()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/test-bucket") { ex ->
                val rawPath = ex.requestURI.rawPath.removePrefix("/test-bucket").trimStart('/')
                val query = ex.requestURI.rawQuery.orEmpty()
                val auth = ex.requestHeaders.getFirst("Authorization").orEmpty()
                if (!auth.startsWith("AWS4-HMAC-SHA256 ")) {
                    sendResponse(ex, 403, "<Error><Code>AccessDenied</Code><Message>Missing SigV4</Message></Error>")
                    return@createContext
                }
                when {
                    ex.requestMethod == "HEAD" && rawPath.isEmpty() -> {
                        ex.sendResponseHeaders(200, -1)
                        ex.close()
                    }

                    ex.requestMethod == "GET" && rawPath.isEmpty() && query.contains("list-type=2") -> {
                        val isPage2 = query.contains("continuation-token=page2")
                        val xml =
                            if (!isPage2) {
                                """
                                <ListBucketResult>
                                  <IsTruncated>true</IsTruncated>
                                  <NextContinuationToken>page2</NextContinuationToken>
                                  <Contents>
                                    <Key>miru/backups/miru-backup-20261214T030000Z-scheduled-11111111.db.gz</Key>
                                    <LastModified>2026-12-14T03:00:00Z</LastModified>
                                    <Size>128</Size>
                                    <ETag>"etag1"</ETag>
                                  </Contents>
                                  <Contents>
                                    <Key>miru/backups/unrelated-notes.txt</Key>
                                    <LastModified>2026-12-14T02:00:00Z</LastModified>
                                    <Size>10</Size>
                                  </Contents>
                                </ListBucketResult>
                                """.trimIndent()
                            } else {
                                """
                                <ListBucketResult>
                                  <IsTruncated>false</IsTruncated>
                                  <Contents>
                                    <Key>miru/backups/miru-backup-20261213T030000Z-manual-22222222.db.gz.enc</Key>
                                    <LastModified>2026-12-13T03:00:00Z</LastModified>
                                    <Size>256</Size>
                                    <ETag>"etag2"</ETag>
                                  </Contents>
                                </ListBucketResult>
                                """.trimIndent()
                            }
                        sendResponse(ex, 200, xml, "application/xml")
                    }

                    ex.requestMethod == "PUT" -> {
                        val body = ex.requestBody.readAllBytes()
                        objects[rawPath] = body
                        ex.responseHeaders.add("ETag", "\"put-etag\"")
                        ex.sendResponseHeaders(200, -1)
                        ex.close()
                    }

                    ex.requestMethod == "GET" -> {
                        val data = objects[rawPath]
                        if (data == null) {
                            sendResponse(ex, 404, "<Error><Code>NoSuchKey</Code></Error>")
                        } else {
                            ex.responseHeaders.add("Content-Type", "application/gzip")
                            ex.sendResponseHeaders(200, data.size.toLong())
                            ex.responseBody.use { it.write(data) }
                        }
                    }

                    ex.requestMethod == "DELETE" -> {
                        objects.remove(rawPath)
                        ex.sendResponseHeaders(204, -1)
                        ex.close()
                    }

                    else -> sendResponse(ex, 405, "Method Not Allowed")
                }
            }
            server.start()
            val dir = Files.createTempDirectory("miru-s3-client-")
            try {
                val port = server.address.port
                val target =
                    S3TargetSettings(
                        enabled = true,
                        envManaged = false,
                        endpoint = "http://127.0.0.1:$port",
                        region = "us-east-1",
                        bucket = "test-bucket",
                        prefix = "miru/backups/",
                        accessKeyId = "AKIA1234567890",
                        secretAccessKey = "secret-key-value",
                        forcePathStyle = true,
                    )
                val client = JdkHttpS3BackupClient(allowLoopbackForTests = true)

                val testRes = client.testConnection(target).shouldBeRight()
                testRes.ok shouldBe true
                testRes.message shouldContain "test-bucket"

                val payload = "compressed-sqlite-bytes".toByteArray(StandardCharsets.UTF_8)
                val file = dir.resolve("miru-backup-20261214T030000Z-scheduled-11111111.db.gz")
                Files.write(file, payload)
                val key = "miru/backups/miru-backup-20261214T030000Z-scheduled-11111111.db.gz"
                client.uploadFile(target, key, file, "application/gzip", S3SigV4Signer.sha256Hex(payload)).shouldBeRight()
                client
                    .uploadBytes(
                        target = target,
                        key = "miru/backups/miru-backup-20261214T030000Z-scheduled-11111111.meta.json",
                        bytes = "{}".toByteArray(),
                        contentType = "application/json",
                    ).shouldBeRight()

                val listed = client.listBackups(target).shouldBeRight()
                listed.map { it.filename } shouldContainExactly
                    listOf(
                        "miru-backup-20261214T030000Z-scheduled-11111111.db.gz",
                        "miru-backup-20261213T030000Z-manual-22222222.db.gz.enc",
                    )
                listed[1].encrypted shouldBe true

                client.openDownloadStream(target, key).shouldBeRight().use { stream ->
                    stream.stream.readAllBytes() shouldBe payload
                }

                client.deleteBackup(target, key).shouldBeRight()
                objects.containsKey(key) shouldBe false
                objects.containsKey("miru/backups/miru-backup-20261214T030000Z-scheduled-11111111.meta.json") shouldBe false
            } finally {
                server.stop(0)
                dir.toFile().deleteRecursively()
            }
        }

        test("uses S3 Multipart Upload above threshold and calls AbortMultipartUpload on part failure") {
            val partsUploaded = AtomicInteger(0)
            val aborted = AtomicBoolean(false)
            val completed = AtomicBoolean(false)
            val failPartTwo = AtomicBoolean(false)

            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/mp-bucket") { ex ->
                val query = ex.requestURI.rawQuery.orEmpty()
                when {
                    ex.requestMethod == "POST" && query.startsWith("uploads") -> {
                        sendResponse(
                            ex,
                            200,
                            "<InitiateMultipartUploadResult><UploadId>up-42</UploadId></InitiateMultipartUploadResult>",
                            "application/xml",
                        )
                    }

                    ex.requestMethod == "PUT" && query.contains("partNumber=") -> {
                        ex.requestBody.readAllBytes()
                        val partNum = partsUploaded.incrementAndGet()
                        if (failPartTwo.get() && partNum == 2) {
                            sendResponse(ex, 500, "<Error><Code>InternalError</Code><Message>Boom</Message></Error>")
                        } else {
                            ex.responseHeaders.add("ETag", "\"etag-part-$partNum\"")
                            ex.sendResponseHeaders(200, -1)
                            ex.close()
                        }
                    }

                    ex.requestMethod == "POST" && query.contains("uploadId=up-42") -> {
                        val body = String(ex.requestBody.readAllBytes(), StandardCharsets.UTF_8)
                        if (body.contains("<CompleteMultipartUpload>")) {
                            completed.set(true)
                        }
                        sendResponse(ex, 200, "<CompleteMultipartUploadResult/>", "application/xml")
                    }

                    ex.requestMethod == "DELETE" && query.contains("uploadId=up-42") -> {
                        aborted.set(true)
                        ex.sendResponseHeaders(204, -1)
                        ex.close()
                    }

                    else -> sendResponse(ex, 404, "Not Found")
                }
            }
            server.start()
            val dir = Files.createTempDirectory("miru-s3-mp-")
            try {
                val target =
                    S3TargetSettings(
                        enabled = true,
                        envManaged = false,
                        endpoint = "http://127.0.0.1:${server.address.port}",
                        region = "us-east-1",
                        bucket = "mp-bucket",
                        prefix = "miru/backups/",
                        accessKeyId = "AKIA1234",
                        secretAccessKey = "secret-key",
                        forcePathStyle = true,
                    )
                val client =
                    JdkHttpS3BackupClient(
                        allowLoopbackForTests = true,
                        multipartThresholdBytes = 100L,
                        multipartPartSizeBytes = 64,
                    )
                val bigFile = dir.resolve("big.db.gz")
                Files.write(bigFile, ByteArray(150) { it.toByte() })

                client.uploadFile(target, "miru/backups/big.db.gz", bigFile, "application/gzip", "").shouldBeRight()
                partsUploaded.get() shouldBe 3
                completed.get() shouldBe true
                aborted.get() shouldBe false

                // Now fail on part 2 -> must invoke AbortMultipartUpload
                partsUploaded.set(0)
                failPartTwo.set(true)
                client.uploadFile(target, "miru/backups/big.db.gz", bigFile, "application/gzip", "").shouldBeLeft()
                aborted.get() shouldBe true
            } finally {
                server.stop(0)
                dir.toFile().deleteRecursively()
            }
        }

        test("rejects XXE DOCTYPE payloads and never follows HTTP redirects") {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/xxe-bucket") { ex ->
                val xxe =
                    """<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>""" +
                        """<ListBucketResult><IsTruncated>false</IsTruncated></ListBucketResult>"""
                sendResponse(ex, 200, xxe, "application/xml")
            }
            server.createContext("/redirect-bucket") { ex ->
                ex.responseHeaders.add("Location", "http://169.254.169.254/latest/meta-data/")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            server.start()
            try {
                val client = JdkHttpS3BackupClient(allowLoopbackForTests = true)
                val xxeTarget =
                    S3TargetSettings(
                        enabled = true,
                        envManaged = false,
                        endpoint = "http://127.0.0.1:${server.address.port}",
                        region = "us-east-1",
                        bucket = "xxe-bucket",
                        prefix = "",
                        accessKeyId = "AKIA1234",
                        secretAccessKey = "secret-key",
                        forcePathStyle = true,
                    )
                client.listBackups(xxeTarget).shouldBeLeft()

                val redirTarget = xxeTarget.copy(bucket = "redirect-bucket")
                val testRes = client.testConnection(redirTarget).shouldBeRight()
                testRes.ok shouldBe false
                testRes.message shouldContain "302"
            } finally {
                server.stop(0)
            }
        }

        test("returns ValidationError instead of throwing when virtual-hosted-style is used with an IP endpoint") {
            val client = JdkHttpS3BackupClient(allowLoopbackForTests = true)
            val ipVirtualHostTarget =
                S3TargetSettings(
                    enabled = true,
                    envManaged = false,
                    endpoint = "http://10.10.1.218:8333",
                    region = "us-east-1",
                    bucket = "miru-backup-test",
                    prefix = "",
                    accessKeyId = "AKIA1234",
                    secretAccessKey = "secret-key",
                    forcePathStyle = false,
                )

            val testRes = client.testConnection(ipVirtualHostTarget).shouldBeRight()
            testRes.ok shouldBe false
            testRes.message shouldContain "Path-style access is required"

            val listErr = client.listBackups(ipVirtualHostTarget).shouldBeLeft()
            listErr.message shouldContain "Path-style access is required"
        }

        test("blocks virtual-hosted S3 SSRF bypass when bucket subdomain resolves to IMDS or loopback") {
            val resolvedHosts = mutableListOf<String>()
            val rebindingDns =
                DnsResolver { host ->
                    resolvedHosts += host
                    when (host) {
                        "s3.attacker.example" -> listOf(InetAddress.getByName("93.184.216.34"))
                        "imds.s3.attacker.example" -> listOf(InetAddress.getByName("169.254.169.254"))
                        "loop.s3.attacker.example" -> listOf(InetAddress.getByName("127.0.0.1"))
                        "missing.minio.local" -> throw UnknownHostException("nxdomain")
                        else -> listOf(InetAddress.getByName("93.184.216.34"))
                    }
                }
            val client = JdkHttpS3BackupClient(dnsResolver = rebindingDns, allowLoopbackForTests = false)
            val baseTarget =
                S3TargetSettings(
                    enabled = true,
                    envManaged = false,
                    endpoint = "https://s3.attacker.example",
                    region = "us-east-1",
                    bucket = "imds",
                    prefix = "miru/",
                    accessKeyId = TestCredentials.s3AccessKeyId("s3-vhost-ssrf"),
                    secretAccessKey = TestCredentials.s3SecretKey("s3-vhost-ssrf"),
                    forcePathStyle = false,
                )

            val imdsTest = client.testConnection(baseTarget).shouldBeRight()
            imdsTest.ok shouldBe false
            imdsTest.message shouldContain "imds.s3.attacker.example"
            imdsTest.message.lowercase() shouldNotContain "webhook"

            client
                .listBackups(baseTarget)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            client
                .uploadBytes(baseTarget, "miru/test.meta.json", "{}".toByteArray(), "application/json")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            client
                .downloadBytes(baseTarget, "miru/test.meta.json")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            client
                .openDownloadStream(baseTarget, "miru/test.db.gz")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            client
                .deleteBackup(baseTarget, "miru/test.db.gz")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            val loopbackTarget = baseTarget.copy(bucket = "loop")
            client
                .listBackups(loopbackTarget)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            // UnknownHostException on virtual-hosted bucket subdomain surfaces the MinIO path-style hint
            val missingVhostTarget = baseTarget.copy(endpoint = "http://minio.local:9000", bucket = "missing")
            val missingTest = client.testConnection(missingVhostTarget).shouldBeRight()
            missingTest.ok shouldBe false
            missingTest.hint.orEmpty() shouldContain "Force Path-Style"

            resolvedHosts.contains("imds.s3.attacker.example") shouldBe true
            resolvedHosts.contains("loop.s3.attacker.example") shouldBe true
        }

        test("maps S3 XML error codes, non-2xx upload/download/delete failures, and malformed ListObjects entries") {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/err-skew") { ex ->
                if (ex.requestMethod == "HEAD") {
                    ex.sendResponseHeaders(200, -1)
                    ex.close()
                } else {
                    sendResponse(
                        ex,
                        403,
                        "<Error><Code>RequestTimeTooSkewed</Code><Message>Clock skew</Message></Error>",
                        "application/xml",
                    )
                }
            }
            server.createContext("/err-sig") { ex ->
                if (ex.requestMethod == "HEAD") {
                    ex.sendResponseHeaders(200, -1)
                    ex.close()
                } else {
                    sendResponse(
                        ex,
                        403,
                        "<Error><Code>SignatureDoesNotMatch</Code><Message>Bad sig</Message></Error>",
                        "application/xml",
                    )
                }
            }
            server.createContext("/err-nobucket") { ex ->
                if (ex.requestMethod == "HEAD") {
                    ex.sendResponseHeaders(200, -1)
                    ex.close()
                } else {
                    sendResponse(
                        ex,
                        404,
                        "<Error><Code>NoSuchBucket</Code><Message>Missing</Message></Error>",
                        "application/xml",
                    )
                }
            }
            server.createContext("/err-500") { ex ->
                sendResponse(ex, 500, "plain-text-error")
            }
            server.createContext("/edge-list") { ex ->
                val xml =
                    """
                    <ListBucketResult>
                      <IsTruncated>false</IsTruncated>
                      <Contents>
                        <Key>other-prefix/miru-backup-20261214T030000Z-manual-11111111.db.gz</Key>
                        <Size>10</Size>
                      </Contents>
                      <Contents>
                        <Key>miru/nested/miru-backup-20261214T030000Z-manual-22222222.db.gz</Key>
                        <Size>10</Size>
                      </Contents>
                      <Contents>
                        <Key>miru/miru-backup-20261214T030000Z-manual-33333333.db.gz</Key>
                        <Size>not-a-number</Size>
                        <LastModified>invalid-iso</LastModified>
                      </Contents>
                    </ListBucketResult>
                    """.trimIndent()
                sendResponse(ex, 200, xml, "application/xml")
            }
            server.start()
            val dir = Files.createTempDirectory("miru-s3-errs-")
            try {
                val baseTarget =
                    S3TargetSettings(
                        enabled = true,
                        envManaged = false,
                        endpoint = "http://127.0.0.1:${server.address.port}",
                        region = "us-east-1",
                        bucket = "err-skew",
                        prefix = "miru/",
                        accessKeyId = "AKIA1234",
                        secretAccessKey = "secret-key",
                        forcePathStyle = true,
                    )
                val client = JdkHttpS3BackupClient(allowLoopbackForTests = true)

                val skew = client.testConnection(baseTarget.copy(bucket = "err-skew")).shouldBeRight()
                skew.ok shouldBe false
                skew.hint.orEmpty() shouldContain "clock"

                val sig = client.testConnection(baseTarget.copy(bucket = "err-sig")).shouldBeRight()
                sig.ok shouldBe false
                sig.hint.orEmpty() shouldContain "Access denied"

                val missing = client.testConnection(baseTarget.copy(bucket = "err-nobucket")).shouldBeRight()
                missing.ok shouldBe false
                missing.hint.orEmpty() shouldContain "not found"

                val boom = client.testConnection(baseTarget.copy(bucket = "err-500")).shouldBeRight()
                boom.ok shouldBe false
                boom.message shouldContain "500"

                client.openDownloadStream(baseTarget.copy(bucket = "err-nobucket"), "miru/missing.db.gz").shouldBeLeft()
                client.deleteBackup(baseTarget.copy(bucket = "err-500"), "miru/a.db.gz.enc").shouldBeLeft()
                client.deleteBackup(baseTarget.copy(bucket = "err-500"), "miru/other.bin").shouldBeLeft()

                val file = dir.resolve("a.db.gz")
                Files.write(file, "abc".toByteArray())
                client.uploadFile(baseTarget.copy(bucket = "err-500"), "miru/a.db.gz", file, "application/gzip", "").shouldBeLeft()
                client
                    .uploadBytes(baseTarget.copy(bucket = "err-500"), "miru/a.meta.json", "{}".toByteArray(), "application/json")
                    .shouldBeLeft()

                val listed = client.listBackups(baseTarget.copy(bucket = "edge-list")).shouldBeRight()
                listed.map { it.filename } shouldContainExactly listOf("miru-backup-20261214T030000Z-manual-33333333.db.gz")
                listed[0].sizeBytes shouldBe 0L
                listed[0].lastModifiedMs shouldBe 0L
            } finally {
                server.stop(0)
                dir.toFile().deleteRecursively()
            }
        }

        test("headBackup resolves existing object metadata via HTTP HEAD and returns null on 404") {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { ex ->
                val expectedSuffix = "/miru/miru-backup-20261225T000000Z-manual-abcd1234.db.gz.enc"
                if (ex.requestMethod == "HEAD" && ex.requestURI.path.endsWith(expectedSuffix)) {
                    ex.responseHeaders.add("Content-Length", "4096")
                    ex.responseHeaders.add("Last-Modified", "Fri, 25 Dec 2026 00:00:00 GMT")
                    ex.responseHeaders.add("ETag", "\"etag-head-1\"")
                    ex.sendResponseHeaders(200, -1)
                    ex.close()
                    return@createContext
                }
                if (ex.requestMethod == "HEAD") {
                    ex.sendResponseHeaders(404, -1)
                    ex.close()
                    return@createContext
                }
                sendResponse(ex, 405, "unexpected method")
            }
            server.start()
            try {
                val target =
                    S3TargetSettings(
                        enabled = true,
                        envManaged = false,
                        endpoint = "http://127.0.0.1:${server.address.port}",
                        region = "us-east-1",
                        bucket = "head-bkt",
                        prefix = "miru/",
                        accessKeyId = "AKIA1234",
                        secretAccessKey = "secret-key",
                        forcePathStyle = true,
                    )
                val client = JdkHttpS3BackupClient(allowLoopbackForTests = true)

                val found =
                    client
                        .headBackup(target, "miru/miru-backup-20261225T000000Z-manual-abcd1234.db.gz.enc")
                        .shouldBeRight()
                        .shouldNotBeNull()
                found.filename shouldBe "miru-backup-20261225T000000Z-manual-abcd1234.db.gz.enc"
                found.sizeBytes shouldBe 4096L
                found.etag shouldBe "etag-head-1"
                found.encrypted shouldBe true
                found.lastModifiedMs shouldBe 1_798_156_800_000L

                client.headBackup(target, "miru/miru-backup-missing.db.gz").shouldBeRight() shouldBe null
            } finally {
                server.stop(0)
            }
        }

        test("headBackup enforces strict Miru filename scope, supports old-prefix when prefix is empty, and preserves HTTP status codes") {
            val headRequests = AtomicInteger(0)
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { ex ->
                if (ex.requestMethod == "HEAD") {
                    headRequests.incrementAndGet()
                    when {
                        ex.requestURI.path.endsWith("/old-prefix/miru-backup-20261225T000000Z-manual-abcd1234.db.gz") -> {
                            ex.responseHeaders.add("Content-Length", "1024")
                            ex.sendResponseHeaders(200, -1)
                            ex.close()
                        }
                        ex.requestURI.path.endsWith("/miru/miru-backup-403.db.gz") -> {
                            ex.sendResponseHeaders(403, -1)
                            ex.close()
                        }
                        ex.requestURI.path.endsWith("/miru/miru-backup-500.db.gz") -> {
                            ex.sendResponseHeaders(500, -1)
                            ex.close()
                        }
                        else -> {
                            ex.sendResponseHeaders(404, -1)
                            ex.close()
                        }
                    }
                    return@createContext
                }
                sendResponse(ex, 405, "unexpected method")
            }
            server.start()
            try {
                val baseTarget =
                    S3TargetSettings(
                        enabled = true,
                        envManaged = false,
                        endpoint = "http://127.0.0.1:${server.address.port}",
                        region = "us-east-1",
                        bucket = "head-scope-bkt",
                        prefix = "miru/",
                        accessKeyId = TestCredentials.s3AccessKeyId("head-scope"),
                        secretAccessKey = TestCredentials.s3SecretKey("head-scope"),
                        forcePathStyle = true,
                    )
                val client = JdkHttpS3BackupClient(allowLoopbackForTests = true)

                // Non-Miru filenames, out-of-prefix keys, and traversal paths are rejected locally with ZERO HTTP requests
                client.headBackup(baseTarget, "miru/other-app-dump.db.gz").shouldBeRight() shouldBe null
                client.headBackup(baseTarget, "other/miru-backup-20261225T000000Z-manual-abcd1234.db.gz").shouldBeRight() shouldBe null
                client.headBackup(baseTarget, "miru/../miru-backup-20261225T000000Z-manual-abcd1234.db.gz").shouldBeRight() shouldBe null
                headRequests.get() shouldBe 0

                // Empty prefix still allows valid Miru backup keys under a historical prefix
                val emptyPrefixTarget = baseTarget.copy(prefix = "")
                val oldPrefixObj =
                    client
                        .headBackup(emptyPrefixTarget, "old-prefix/miru-backup-20261225T000000Z-manual-abcd1234.db.gz")
                        .shouldBeRight()
                        .shouldNotBeNull()
                oldPrefixObj.filename shouldBe "miru-backup-20261225T000000Z-manual-abcd1234.db.gz"
                oldPrefixObj.sizeBytes shouldBe 1024L

                // HTTP 403 and 500 carry typed httpStatusCode and UpstreamFailureReason
                val err403 =
                    client
                        .headBackup(baseTarget, "miru/miru-backup-403.db.gz")
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                err403.httpStatusCode shouldBe 403
                err403.reason shouldBe UpstreamFailureReason.CLIENT_ERROR

                val err500 =
                    client
                        .headBackup(baseTarget, "miru/miru-backup-500.db.gz")
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                err500.httpStatusCode shouldBe 500
                err500.reason shouldBe UpstreamFailureReason.SERVER_ERROR
                client.close()
            } finally {
                server.stop(0)
            }
        }

        test("OkHttp S3 client closes DNS-rebinding TOCTOU before opening a TCP socket") {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val hits = AtomicInteger(0)
            server.createContext("/") { ex ->
                hits.incrementAndGet()
                sendResponse(ex, 200, "should-never-reach")
            }
            server.start()
            try {
                val calls = AtomicInteger(0)
                val rebindingDns =
                    DnsResolver {
                        if (calls.incrementAndGet() == 1) {
                            listOf(InetAddress.getByName("93.184.216.34"))
                        } else {
                            listOf(InetAddress.getByName("127.0.0.1"))
                        }
                    }
                JdkHttpS3BackupClient(dnsResolver = rebindingDns, allowLoopbackForTests = false).use { client ->
                    val target =
                        S3TargetSettings(
                            enabled = true,
                            envManaged = false,
                            endpoint = "http://rebind-s3.example.test:${server.address.port}",
                            region = "us-east-1",
                            bucket = "backups",
                            prefix = "miru/",
                            accessKeyId = TestCredentials.s3AccessKeyId("s3-rebind"),
                            secretAccessKey = TestCredentials.s3SecretKey("s3-rebind"),
                            forcePathStyle = true,
                        )
                    val err =
                        client
                            .listBackups(target)
                            .shouldBeLeft()
                            .shouldBeInstanceOf<MiruError.ValidationError>()
                    err.message shouldContain "blocked"
                    hits.get() shouldBe 0
                    calls.get() shouldBe 2
                }
            } finally {
                server.stop(0)
            }
        }

        test("HardenedHttpClientFactory-backed S3 client maps connect-time DNS rebinding to ValidationError and SSRF hint") {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val hits = AtomicInteger(0)
            server.createContext("/") { ex ->
                hits.incrementAndGet()
                sendResponse(ex, 200, "should-never-reach")
            }
            server.start()
            try {
                val calls = AtomicInteger(0)
                val rebindingDns =
                    DnsResolver {
                        if (calls.incrementAndGet() % 2 == 1) {
                            listOf(InetAddress.getByName("93.184.216.34"))
                        } else {
                            listOf(InetAddress.getByName("127.0.0.1"))
                        }
                    }
                val factoryOkHttpClient =
                    app.hononeko.miru.adapter.http.HardenedHttpClientFactory.createOkHttpClient(
                        policy = app.hononeko.miru.domain.OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
                        dnsResolver = rebindingDns,
                        targetLabel = "S3 endpoint",
                        fieldName = "endpoint",
                        provider = "s3",
                        connectTimeoutMs = 15_000L,
                    )
                JdkHttpS3BackupClient(
                    dnsResolver = rebindingDns,
                    allowLoopbackForTests = false,
                    okHttpClient = factoryOkHttpClient,
                    ownsHttpClient = true,
                ).use { client ->
                    val target =
                        S3TargetSettings(
                            enabled = true,
                            envManaged = false,
                            endpoint = "http://rebind-s3-factory.example.test:${server.address.port}",
                            region = "us-east-1",
                            bucket = "backups",
                            prefix = "miru/",
                            accessKeyId = TestCredentials.s3AccessKeyId("s3-rebind-factory"),
                            secretAccessKey = TestCredentials.s3SecretKey("s3-rebind-factory"),
                            forcePathStyle = true,
                        )
                    val listErr =
                        client
                            .listBackups(target)
                            .shouldBeLeft()
                            .shouldBeInstanceOf<MiruError.ValidationError>()
                    listErr.message shouldContain "blocked"

                    val testRes = client.testConnection(target).shouldBeRight()
                    testRes.ok shouldBe false
                    testRes.message shouldContain "blocked"
                    testRes.hint.orEmpty() shouldContain "Force Path-Style"
                    testRes.hint.orEmpty() shouldNotContain "DNS lookup failed"

                    hits.get() shouldBe 0
                    calls.get() shouldBe 4
                }
            } finally {
                server.stop(0)
            }
        }

        test("OkHttp S3 client sends Accept-Encoding identity and preserves raw gzipped archive bytes without decompression") {
            val rawGzipBytes =
                java.io.ByteArrayOutputStream().use { out ->
                    java.util.zip.GZIPOutputStream(out).use { it.write("miru-sqlite-archive-bytes".toByteArray(StandardCharsets.UTF_8)) }
                    out.toByteArray()
                }
            val seenAcceptEncodings = mutableListOf<String?>()
            val seenPutContentLength = AtomicReference<String?>(null)
            val seenPutContentType = AtomicReference<String?>(null)
            val seenPutHost = AtomicReference<String?>(null)
            val uploadedBytes = AtomicReference<ByteArray?>(null)
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { ex ->
                seenAcceptEncodings += ex.requestHeaders.getFirst("Accept-Encoding")
                when (ex.requestMethod) {
                    "PUT" -> {
                        seenPutContentLength.set(ex.requestHeaders.getFirst("Content-Length"))
                        seenPutContentType.set(ex.requestHeaders.getFirst("Content-Type"))
                        seenPutHost.set(ex.requestHeaders.getFirst("Host"))
                        uploadedBytes.set(ex.requestBody.readAllBytes())
                        sendResponse(ex, 200, "")
                    }
                    "GET" -> {
                        // Intentionally return Content-Encoding: gzip on a .db.gz archive to verify
                        // OkHttp does NOT transparently decompress or alter Content-Length/SHA-256.
                        ex.responseHeaders.add("Content-Type", "application/gzip")
                        ex.responseHeaders.add("Content-Encoding", "gzip")
                        ex.sendResponseHeaders(200, rawGzipBytes.size.toLong())
                        ex.responseBody.use { it.write(rawGzipBytes) }
                    }
                    else -> sendResponse(ex, 405, "")
                }
            }
            server.start()
            val tempFile = Files.createTempFile("miru-s3-gzip-test-", ".db.gz")
            try {
                Files.write(tempFile, rawGzipBytes)
                val expectedSha = app.hononeko.miru.backup.S3SigV4Signer.sha256Hex(rawGzipBytes)
                JdkHttpS3BackupClient(allowLoopbackForTests = true).use { client ->
                    val target =
                        S3TargetSettings(
                            enabled = true,
                            envManaged = false,
                            endpoint = "http://127.0.0.1:${server.address.port}",
                            region = "us-east-1",
                            bucket = "backups",
                            prefix = "miru/",
                            accessKeyId = TestCredentials.s3AccessKeyId("s3-gzip"),
                            secretAccessKey = TestCredentials.s3SecretKey("s3-gzip"),
                            forcePathStyle = true,
                        )
                    client
                        .uploadFile(target, "miru/miru-backup-gzip.db.gz", tempFile, "application/gzip", expectedSha)
                        .shouldBeRight()
                    uploadedBytes.get() shouldBe rawGzipBytes
                    seenPutContentLength.get() shouldBe rawGzipBytes.size.toString()
                    seenPutContentType.get() shouldBe "application/gzip"
                    seenPutHost.get() shouldBe "127.0.0.1:${server.address.port}"

                    client.openDownloadStream(target, "miru/miru-backup-gzip.db.gz").shouldBeRight().use { stream ->
                        stream.sizeBytes shouldBe rawGzipBytes.size.toLong()
                        stream.stream.readAllBytes() shouldBe rawGzipBytes
                    }

                    seenAcceptEncodings.all { it == "identity" } shouldBe true
                    seenAcceptEncodings.none { it?.contains("gzip", ignoreCase = true) == true } shouldBe true
                }
            } finally {
                Files.deleteIfExists(tempFile)
                server.stop(0)
            }
        }

        test("caps PUT and metadata response bodies and omits raw exception causes in parseXmlSecure and mapTransportError") {
            val oversizedLen = JdkHttpS3BackupClient.MAX_METADATA_RESPONSE_BYTES + 64
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/cap-bkt") { ex ->
                when (ex.requestURI.path) {
                    "/cap-bkt/put-ok.db.gz" -> {
                        ex.requestBody.readAllBytes()
                        sendResponse(ex, 200, "x".repeat(32_768))
                    }
                    "/cap-bkt/put-err.db.gz" -> {
                        ex.requestBody.readAllBytes()
                        sendResponse(ex, 500, "<Error><Code>InternalError</Code><Message>${"e".repeat(32_768)}</Message></Error>")
                    }
                    "/cap-bkt/too-big-header" -> {
                        val payload = ByteArray(oversizedLen) { 'a'.code.toByte() }
                        ex.sendResponseHeaders(200, payload.size.toLong())
                        ex.responseBody.use { out ->
                            arrow.core.Either.catch { out.write(payload) }
                        }
                    }
                    "/cap-bkt/too-big-chunked" -> {
                        val chunk = ByteArray(64 * 1024) { 'b'.code.toByte() }
                        ex.sendResponseHeaders(200, 0L)
                        ex.responseBody.use { out ->
                            var written = 0
                            while (written < oversizedLen) {
                                val next = minOf(chunk.size, oversizedLen - written)
                                try {
                                    out.write(chunk, 0, next)
                                } catch (_: java.io.IOException) {
                                    break
                                }
                                written += next
                            }
                        }
                    }
                    "/cap-bkt/bad-xml" -> sendResponse(ex, 200, "<broken", "application/xml")
                    "/cap-bkt/drop" -> ex.close()
                    else -> sendResponse(ex, 404, "")
                }
            }
            server.start()
            val tempFile = Files.createTempFile("miru-s3-cap-test-", ".db.gz")
            try {
                Files.write(tempFile, "payload".toByteArray(StandardCharsets.UTF_8))
                JdkHttpS3BackupClient(allowLoopbackForTests = true).use { client ->
                    val target =
                        S3TargetSettings(
                            enabled = true,
                            envManaged = false,
                            endpoint = "http://127.0.0.1:${server.address.port}",
                            region = "us-east-1",
                            bucket = "cap-bkt",
                            prefix = "",
                            accessKeyId = TestCredentials.s3AccessKeyId("s3-cap"),
                            secretAccessKey = TestCredentials.s3SecretKey("s3-cap"),
                            forcePathStyle = true,
                        )

                    client.uploadFile(target, "put-ok.db.gz", tempFile, "application/gzip", "").shouldBeRight()
                    client
                        .uploadFile(target, "put-err.db.gz", tempFile, "application/gzip", "")
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

                    val tooBigHeaderErr =
                        client
                            .downloadBytes(target, "too-big-header")
                            .shouldBeLeft()
                            .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    tooBigHeaderErr.reason shouldBe UpstreamFailureReason.PAYLOAD_TOO_LARGE

                    val tooBigChunkedErr =
                        client
                            .downloadBytes(target, "too-big-chunked")
                            .shouldBeLeft()
                            .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    tooBigChunkedErr.reason shouldBe UpstreamFailureReason.PAYLOAD_TOO_LARGE

                    val badXmlErr =
                        client
                            .listBackups(target.copy(endpoint = "http://127.0.0.1:${server.address.port}"))
                            .shouldBeLeft()
                            .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    badXmlErr.cause shouldBe null

                    val dropErr =
                        client
                            .downloadBytes(target, "drop")
                            .shouldBeLeft()
                            .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    dropErr.cause shouldBe null
                }
            } finally {
                Files.deleteIfExists(tempFile)
                server.stop(0)
            }
        }
    })

private fun sendResponse(
    ex: HttpExchange,
    status: Int,
    body: String,
    contentType: String = "text/plain",
) {
    val bytes = body.toByteArray(StandardCharsets.UTF_8)
    ex.responseHeaders.add("Content-Type", contentType)
    ex.sendResponseHeaders(status, bytes.size.toLong())
    ex.responseBody.use { it.write(bytes) }
}
