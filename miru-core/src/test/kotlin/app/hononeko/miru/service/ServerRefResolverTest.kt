package app.hononeko.miru.service

import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.NameUpdate
import app.hononeko.miru.persistence.model.SlugUpdate
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.ServerDataCounts
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

private class InMemoryServerRepo(
    private val servers: List<MediaServerRecord>,
) : MediaServerRepository {
    override suspend fun upsert(server: MediaServerRecord) = Either.Right(server)

    override suspend fun updateCredentials(
        id: String,
        name: String,
        baseUrl: String,
        encryptedToken: String?,
        clientIdentifier: String?,
        updatedAtMs: Long,
    ) = Either.Right(null)

    override suspend fun clearCredentials(
        id: String,
        updatedAtMs: Long,
    ) = Either.Right(null)

    override suspend fun updateExternalUrl(
        id: String,
        externalUrl: String?,
        updatedAtMs: Long,
    ) = Either.Right(null)

    override suspend fun updateSlug(
        id: String,
        slug: String,
        updatedAtMs: Long,
    ) = Either.Right(null)

    override suspend fun updateSettings(
        id: String,
        externalUrl: ExternalUrlUpdate,
        slug: SlugUpdate,
        name: NameUpdate,
        updatedAtMs: Long,
    ) = Either.Right(null)

    override suspend fun countServerData(id: String) = Either.Right(ServerDataCounts())

    override suspend fun countAllServerData() = Either.Right(emptyMap<String, ServerDataCounts>())

    override suspend fun findById(id: String) = Either.Right(servers.firstOrNull { it.id == id })

    override suspend fun findBySlug(slug: String) = Either.Right(servers.firstOrNull { it.slug.equals(slug, ignoreCase = true) })

    override suspend fun findByIdOrSlug(ref: String): Either<MiruError.PersistenceError, MediaServerRecord?> =
        Either.Right(
            servers.firstOrNull { it.id == ref }
                ?: servers.firstOrNull { it.slug.equals(ref, ignoreCase = true) },
        )

    override suspend fun findByMachineId(machineId: String) = Either.Right(servers.firstOrNull { it.machineId == machineId })

    override suspend fun findAll() = Either.Right(servers)

    override suspend fun delete(id: String) = Either.Right(false)
}

class ServerRefResolverTest :
    FunSpec({
        val repo =
            InMemoryServerRepo(
                listOf(
                    MediaServerRecord(
                        id = "srv-uuid-1",
                        slug = "plex-main",
                        name = "Plex Main",
                        serverType = "plex",
                        machineId = "mach-1",
                        baseUrl = "http://plex:32400",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ),
            )

        test("resolveOptionalServerId resolves null, blank, UUID, persistent slug, and passes unknown refs through") {
            repo.resolveOptionalServerId(null).shouldBeRight().shouldBeNull()
            repo.resolveOptionalServerId("   ").shouldBeRight().shouldBeNull()
            repo.resolveOptionalServerId("srv-uuid-1").shouldBeRight() shouldBe "srv-uuid-1"
            repo.resolveOptionalServerId("plex-main").shouldBeRight() shouldBe "srv-uuid-1"
            repo.resolveOptionalServerId("  PLEX-MAIN  ").shouldBeRight() shouldBe "srv-uuid-1"
            repo.resolveOptionalServerId("unknown-ref").shouldBeRight() shouldBe "unknown-ref"

            val nullRepo: MediaServerRepository? = null
            nullRepo.resolveOptionalServerId("  plex-main ").shouldBeRight() shouldBe "plex-main"
            nullRepo.resolveOptionalServerId(" ").shouldBeRight().shouldBeNull()
        }

        test("MediaProviderGuid.parseLookupInput accepts canonical URIs and shorthand and rejects malformed inputs") {
            MediaProviderGuid.parseLookupInput("tmdb://1399") shouldBe "tmdb://1399"
            MediaProviderGuid.parseLookupInput("TMDB:1399") shouldBe "tmdb://1399"
            MediaProviderGuid.parseLookupInput("imdb:TT0944947") shouldBe "imdb://tt0944947"
            MediaProviderGuid.parseLookupInput("tvdb://121361") shouldBe "tvdb://121361"
            MediaProviderGuid.parseLookupInput("mbid:5b11f4ce-a62d-471e-81fc-a69a8278c7da") shouldBe
                "mbid://5b11f4ce-a62d-471e-81fc-a69a8278c7da"

            MediaProviderGuid.parseLookupInput(null).shouldBeNull()
            MediaProviderGuid.parseLookupInput("").shouldBeNull()
            MediaProviderGuid.parseLookupInput("imdb:12345").shouldBeNull()
            MediaProviderGuid.parseLookupInput("plex://movie/abc").shouldBeNull()
            MediaProviderGuid.parseLookupInput("tmdb:/1399").shouldBeNull()
            MediaProviderGuid.parseLookupInput("tmdb://13 99").shouldBeNull()
        }
    })
