package app.hononeko.miru.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Instant

class S3SigV4SignerTest :
    FunSpec({
        test("matches official AWS S3 SigV4 GET Object test vector") {
            // Official AWS SigV4 S3 test vector: Example: GET Object
            val signed =
                S3SigV4Signer.sign(
                    method = "GET",
                    canonicalPath = "/test.txt",
                    headers =
                        mapOf(
                            "Host" to "examplebucket.s3.amazonaws.com",
                            "Range" to "bytes=0-9",
                        ),
                    payloadSha256 = S3SigV4Signer.EMPTY_PAYLOAD_SHA256,
                    accessKeyId = "AKIAIOSFODNN7EXAMPLE",
                    secretAccessKey = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
                    region = "us-east-1",
                    timestamp = Instant.parse("2013-05-24T00:00:00Z"),
                )

            signed.amzDate shouldBe "20130524T000000Z"
            signed.authorization shouldBe
                "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, " +
                "SignedHeaders=host;range;x-amz-content-sha256;x-amz-date, " +
                "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41"
        }

        test("matches official AWS S3 SigV4 ListObjects query sorting test vector") {
            val signed =
                S3SigV4Signer.sign(
                    method = "GET",
                    canonicalPath = "/",
                    queryParams =
                        listOf(
                            "prefix" to "J",
                            "max-keys" to "2",
                        ),
                    headers =
                        mapOf(
                            "Host" to "examplebucket.s3.amazonaws.com",
                        ),
                    payloadSha256 = S3SigV4Signer.EMPTY_PAYLOAD_SHA256,
                    accessKeyId = "AKIAIOSFODNN7EXAMPLE",
                    secretAccessKey = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
                    region = "us-east-1",
                    timestamp = Instant.parse("2013-05-24T00:00:00Z"),
                )

            signed.authorization shouldBe
                "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, " +
                "SignedHeaders=host;x-amz-content-sha256;x-amz-date, " +
                "Signature=34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7"
        }

        test("URI-encodes canonical paths and queries preserving slashes only in paths") {
            S3SigV4Signer.encodeCanonicalPath("miru/backups/my file+1.db.gz") shouldBe
                "/miru/backups/my%20file%2B1.db.gz"
            S3SigV4Signer.encodeCanonicalQuery(
                listOf("prefix" to "miru/backups/", "list-type" to "2"),
            ) shouldBe "list-type=2&prefix=miru%2Fbackups%2F"
        }
    })
