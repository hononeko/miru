package app.hononeko.miru.service

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalIntegrationConfigSpec
import app.hononeko.miru.integration.ExternalIntegrationTestResult
import app.hononeko.miru.integration.ExternalIntegrationUpsertInput
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.net.InetAddress

private class InMemoryExternalIntegrationRepository : ExternalIntegrationRepository {
    private val byId = linkedMapOf<String, ExternalIntegrationRecord>()

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ExternalIntegrationRecord>> =
        byId.values.sortedBy { it.integrationType.name }.right()

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> =
        byId[id].right()

    override suspend fun findByType(type: IntegrationType): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> =
        byId.values.firstOrNull { it.integrationType == type }.right()

    override suspend fun upsert(record: ExternalIntegrationRecord): Either<MiruError.PersistenceError, ExternalIntegrationRecord> {
        byId[record.id] = record
        return record.right()
    }

    override suspend fun deleteByType(type: IntegrationType): Either<MiruError.PersistenceError, Boolean> {
        val existing = byId.values.firstOrNull { it.integrationType == type } ?: return false.right()
        byId.remove(existing.id)
        return true.right()
    }
}

class ExternalIntegrationServiceTest :
    FunSpec({
        val validEncryptionKey = TestCredentials.encryptionKey()
        val lanDnsResolver =
            DnsResolver { host ->
                when (host) {
                    "seerr.local" -> listOf(InetAddress.getByName("192.168.1.50"))
                    "evil-metadata.test" -> listOf(InetAddress.getByName("169.254.169.254"))
                    else -> listOf(InetAddress.getByName("10.0.0.10"))
                }
            }

        test("IntegrationType.parse normalizes case and whitespace and rejects unknown values") {
            IntegrationType.parse("seerr") shouldBe IntegrationType.SEERR
            IntegrationType.parse("  SEERR  ") shouldBe IntegrationType.SEERR
            IntegrationType.parse("radarr").shouldBeNull()
            IntegrationType.parse(null).shouldBeNull()
            ExternalIntegrationTestResult(ok = true, version = "2.1.0", message = "Connected").ok shouldBe true
        }

        test("creates, resolves, updates, rotates, clears, and deletes integrations with record-bound encryption and redaction") {
            val repo = InMemoryExternalIntegrationRepository()
            var nowMs = 1_700_000_000_000L
            var seq = 0
            val service =
                ExternalIntegrationService(
                    repository = repo,
                    encryptionKey = validEncryptionKey,
                    dnsResolver = lanDnsResolver,
                    idGenerator = { "int-${++seq}" },
                    clock = { nowMs },
                )

            service.list().shouldBeRight().shouldBeEmpty()
            service.get(IntegrationType.SEERR).shouldBeRight().shouldBeNull()
            service.resolve(IntegrationType.SEERR).shouldBeRight().shouldBeNull()

            // Create with secret and allowlisted Seerr config keys
            val initialApiKey = TestCredentials.apiKey(prefix = "seerr")
            val rotatedApiKey = TestCredentials.apiKey(prefix = "seerr")
            val createInput =
                ExternalIntegrationUpsertInput(
                    baseUrl = "http://seerr.local:5055/",
                    secret = "  $initialApiKey  ",
                    enabled = true,
                    configJson = """{ "externalUrl": "https://seerr.example.com/", "showExternalUrlToViewers": true }""",
                )
            createInput.toString() shouldNotContain initialApiKey
            createInput.toString() shouldContain "***"

            val created = service.upsert(IntegrationType.SEERR, createInput, requireSecret = true).shouldBeRight()
            created.id shouldBe "int-1"
            created.type shouldBe IntegrationType.SEERR
            created.baseUrl shouldBe "http://seerr.local:5055"
            created.enabled shouldBe true
            created.hasSecret shouldBe true
            created.configJson shouldBe """{"externalUrl":"https://seerr.example.com","showExternalUrlToViewers":true}"""
            created.createdAtMs shouldBe 1_700_000_000_000L
            created.updatedAtMs shouldBe 1_700_000_000_000L

            // Persisted record stores v2 ciphertext bound to recordId and redacts in toString()
            val stored = repo.findByType(IntegrationType.SEERR).shouldBeRight().shouldNotBeNull()
            val ciphertext = stored.encryptedSecret.shouldNotBeNull()
            ciphertext shouldNotContain initialApiKey
            stored.toString() shouldNotContain ciphertext
            stored.toString() shouldContain "***"
            CredentialCrypto
                .decrypt(
                    encrypted = ciphertext,
                    encryptionKey = validEncryptionKey,
                    purpose = CredentialPurpose.EXTERNAL_INTEGRATION_SECRET,
                    recordId = "int-1",
                ).shouldBeRight() shouldBe initialApiKey

            // Resolve decrypts cleanly and redacts in toString()
            val resolved = service.resolve(IntegrationType.SEERR).shouldBeRight().shouldNotBeNull()
            resolved.secret shouldBe initialApiKey
            resolved.toString() shouldNotContain initialApiKey
            resolved.toString() shouldContain "***"

            // Update without secret preserves id, createdAtMs, and existing encrypted secret
            nowMs += 60_000L
            val updated =
                service
                    .upsert(
                        IntegrationType.SEERR,
                        ExternalIntegrationUpsertInput(
                            baseUrl = "https://seerr.local:5055",
                            secret = null,
                            enabled = false,
                            configJson = "",
                        ),
                        requireSecret = true,
                    ).shouldBeRight()
            updated.id shouldBe "int-1"
            updated.baseUrl shouldBe "https://seerr.local:5055"
            updated.enabled shouldBe false
            updated.hasSecret shouldBe true
            updated.configJson shouldBe "{}"
            updated.createdAtMs shouldBe 1_700_000_000_000L
            updated.updatedAtMs shouldBe 1_700_000_060_000L
            service.resolve(IntegrationType.SEERR).shouldBeRight()?.secret shouldBe initialApiKey
            service.list().shouldBeRight() shouldHaveSize 1
            service.get(IntegrationType.SEERR).shouldBeRight() shouldBe updated

            // Rotate secret
            nowMs += 60_000L
            service
                .upsert(
                    IntegrationType.SEERR,
                    ExternalIntegrationUpsertInput(
                        baseUrl = "https://seerr.local:5055",
                        secret = rotatedApiKey,
                    ),
                ).shouldBeRight()
            service.resolve(IntegrationType.SEERR).shouldBeRight()?.secret shouldBe rotatedApiKey

            // Clear secret (when requireSecret = false)
            nowMs += 60_000L
            val cleared =
                service
                    .upsert(
                        IntegrationType.SEERR,
                        ExternalIntegrationUpsertInput(
                            baseUrl = "https://seerr.local:5055",
                            clearSecret = true,
                        ),
                        requireSecret = false,
                    ).shouldBeRight()
            cleared.hasSecret shouldBe false
            val resolvedCleared = service.resolve(IntegrationType.SEERR).shouldBeRight().shouldNotBeNull()
            resolvedCleared.secret.shouldBeNull()
            resolvedCleared.toString() shouldContain "secret=null"

            // Delete
            service.delete(IntegrationType.SEERR).shouldBeRight() shouldBe true
            service.delete(IntegrationType.SEERR).shouldBeRight() shouldBe false
            service.get(IntegrationType.SEERR).shouldBeRight().shouldBeNull()
        }

        test("rejects SSRF targets, non-allowlisted or secret configJson keys, invalid secrets, and missing encryption key") {
            val repo = InMemoryExternalIntegrationRepository()
            val service =
                ExternalIntegrationService(
                    repository = repo,
                    encryptionKey = validEncryptionKey,
                    dnsResolver = lanDnsResolver,
                )

            // Blocked cloud metadata IP & DNS resolution
            service
                .upsert(IntegrationType.SEERR, ExternalIntegrationUpsertInput(baseUrl = "http://169.254.169.254"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "baseUrl"
            service
                .upsert(IntegrationType.SEERR, ExternalIntegrationUpsertInput(baseUrl = "http://evil-metadata.test:5055"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "baseUrl"

            // Syntax-only mode skips DNS but still validates syntax
            val syntaxOnlyService =
                ExternalIntegrationService(
                    repository = repo,
                    encryptionKey = validEncryptionKey,
                    validateSsrfDns = false,
                )
            syntaxOnlyService
                .upsert(IntegrationType.SEERR, ExternalIntegrationUpsertInput(baseUrl = "http://seerr.unresolvable.invalid:5055"))
                .shouldBeRight()
            syntaxOnlyService.delete(IntegrationType.SEERR).shouldBeRight()

            // Conflicting clearSecret + secret uses spec secretFieldName ("apiKey") directly without string rewriting
            val conflictErr =
                service
                    .upsert(
                        IntegrationType.SEERR,
                        ExternalIntegrationUpsertInput(baseUrl = "http://seerr.local:5055", secret = "abc", clearSecret = true),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            conflictErr.fieldErrors shouldContainKey "apiKey"
            conflictErr.message shouldContain "Seerr API key"

            // Blank / control-char secret
            service
                .upsert(
                    IntegrationType.SEERR,
                    ExternalIntegrationUpsertInput(baseUrl = "http://seerr.local:5055", secret = "   "),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "apiKey"
            service
                .upsert(
                    IntegrationType.SEERR,
                    ExternalIntegrationUpsertInput(baseUrl = "http://seerr.local:5055", secret = "bad\nsecret"),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "apiKey"

            // Missing required secret
            val missingRequired =
                service
                    .upsert(
                        IntegrationType.SEERR,
                        ExternalIntegrationUpsertInput(baseUrl = "http://seerr.local:5055"),
                        requireSecret = true,
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            missingRequired.message shouldBe "Seerr API key is required"
            missingRequired.fieldErrors shouldContainKey "apiKey"

            // Invalid configJson: malformed, non-object, oversized, unknown keys, and secret keys
            for (badConfig in listOf(
                "{not-json}",
                "[1, 2, 3]",
                """{"syncIntervalMinutes":60}""",
                """{"apiKey":"leaked"}""",
                """{"secret":"leaked"}""",
                """{"nested":[{"Authorization":"Bearer xyz"}]}""",
                """{"pad":"${"a".repeat(20_000)}"}""",
            )) {
                service
                    .upsert(
                        IntegrationType.SEERR,
                        ExternalIntegrationUpsertInput(baseUrl = "http://seerr.local:5055", configJson = badConfig),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                    .fieldErrors shouldContainKey "configJson"
            }

            // Missing encryption key fails cleanly when encrypting a secret
            val noKeyService =
                ExternalIntegrationService(
                    repository = repo,
                    encryptionKey = null,
                    dnsResolver = lanDnsResolver,
                )
            noKeyService
                .upsert(
                    IntegrationType.SEERR,
                    ExternalIntegrationUpsertInput(baseUrl = "http://seerr.local:5055", secret = TestCredentials.apiKey(prefix = "seerr")),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "encryptionKey"
        }

        test("enforces per-integration ExternalIntegrationConfigSpec registry and rejects unregistered types") {
            val repo = InMemoryExternalIntegrationRepository()
            val unregisteredService =
                ExternalIntegrationService(
                    repository = repo,
                    encryptionKey = validEncryptionKey,
                    validateSsrfDns = false,
                    configSpecs = emptyMap(),
                )
            unregisteredService
                .upsert(IntegrationType.SEERR, ExternalIntegrationUpsertInput(baseUrl = "http://seerr.local:5055"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "type"

            val strictEmptySpec =
                object : ExternalIntegrationConfigSpec {
                    override val type: IntegrationType = IntegrationType.SEERR
                    override val requiredFeature: MiruFeature = MiruFeature.SEERR_INTEGRATION
                    override val allowedConfigKeys: Set<String> = emptySet()
                }
            val strictService =
                ExternalIntegrationService(
                    repository = repo,
                    encryptionKey = validEncryptionKey,
                    validateSsrfDns = false,
                    configSpecs = mapOf(IntegrationType.SEERR to strictEmptySpec),
                )
            strictService
                .upsert(
                    IntegrationType.SEERR,
                    ExternalIntegrationUpsertInput(
                        baseUrl = "http://seerr.local:5055",
                        configJson = """{"externalUrl":"https://x.test"}""",
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors["configJson"] shouldContain "none"
            // Default secretFieldName/secretDisplayName on custom spec
            strictService
                .upsert(
                    IntegrationType.SEERR,
                    ExternalIntegrationUpsertInput(baseUrl = "http://seerr.local:5055"),
                    requireSecret = true,
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "secret"
        }

        test(
            "declarative env-managed overlay resolves without encryption key, " +
                "reuses DB row id losslessly, and blocks mutations with 409",
        ) {
            val repo = InMemoryExternalIntegrationRepository()
            val envSecret = TestCredentials.apiKey(prefix = "seerr-env")
            val declared =
                app.hononeko.miru.integration.DeclaredExternalIntegration(
                    type = IntegrationType.SEERR,
                    baseUrl = "http://seerr.local:5055",
                    secret = envSecret,
                    enabled = true,
                    configJson = """{"externalUrl":"https://requests.example.com","showExternalUrlToViewers":true,"issuesEnabled":false}""",
                )
            val service =
                ExternalIntegrationService(
                    repository = repo,
                    encryptionKey = null,
                    dnsResolver = lanDnsResolver,
                    declaredIntegrations = mapOf(IntegrationType.SEERR to declared),
                )

            service.isEnvManaged(IntegrationType.SEERR) shouldBe true

            // No DB row -> synthetic stable id "env:seerr"
            val summary = service.get(IntegrationType.SEERR).shouldBeRight().shouldNotBeNull()
            summary.id shouldBe "env:seerr"
            summary.envManaged shouldBe true
            summary.baseUrl shouldBe "http://seerr.local:5055"
            summary.hasSecret shouldBe true
            summary.createdAtMs.shouldBeNull()

            // Resolves plaintext secret directly without requiring MIRU_ENCRYPTION_KEY
            val resolved = service.resolve(IntegrationType.SEERR).shouldBeRight().shouldNotBeNull()
            resolved.secret shouldBe envSecret
            resolved.envManaged shouldBe true
            service.list().shouldBeRight().single().envManaged shouldBe true

            // When a pre-existing DB row exists, env overlay reuses its ID losslessly for source_instance_id stability
            repo.upsert(
                ExternalIntegrationRecord(
                    id = "legacy-db-seerr-id",
                    integrationType = IntegrationType.SEERR,
                    baseUrl = "http://old-seerr:5055",
                    encryptedSecret = "unused-cipher",
                    configJson = "{}",
                    enabled = false,
                    createdAtMs = 1_000L,
                    updatedAtMs = 2_000L,
                ),
            ).shouldBeRight()
            service.get(IntegrationType.SEERR).shouldBeRight().shouldNotBeNull().id shouldBe "legacy-db-seerr-id"
            service.resolve(IntegrationType.SEERR).shouldBeRight().shouldNotBeNull().secret shouldBe envSecret

            // Mutations rejected with 409 Conflict
            service
                .upsert(IntegrationType.SEERR, ExternalIntegrationUpsertInput(baseUrl = "http://other:5055"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            service
                .delete(IntegrationType.SEERR)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
        }
    })
