package app.hononeko.miru.importer.cli

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.config.DatabaseAndSessionConfig
import app.hononeko.miru.config.loadEnabledMediaFeatures
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.CanonicalHistoryImportPort
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.core.createPostImportInvalidator
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaGraphReadRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPersonalHighlightsSnapshotRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.ExposedWrappedSnapshotRepository
import arrow.core.Either
import org.slf4j.Logger
import java.io.PrintStream
import java.time.Instant

/**
 * Convenience factory wiring a [MiruCanonicalHistoryImportPort] directly from a [DatabaseHandle]
 * for standalone CLI subcommands so `:miru-importers` stays completely decoupled from `:miru-persistence`.
 */
fun createCanonicalHistoryImportPort(
    handle: DatabaseHandle,
    includeAuthAccounts: Boolean = false,
    logger: Logger? = null,
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
): CanonicalHistoryImportPort {
    val wrappedSnapshotRepository = ExposedWrappedSnapshotRepository(handle)
    val personalHighlightsSnapshotRepository = ExposedPersonalHighlightsSnapshotRepository(handle)
    return MiruCanonicalHistoryImportPort(
        mediaServerRepository = ExposedMediaServerRepository(handle),
        userRepository = ExposedUserRepository(handle),
        playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
        authAccountRepository = if (includeAuthAccounts) ExposedAuthAccountRepository(handle) else null,
        onHistoryImported =
            createPostImportInvalidator(
                wrappedSnapshotRepository = wrappedSnapshotRepository,
                personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
                onHistoryOptimized = {
                    handle.optimizeQueryPlanner().fold(ifLeft = {}, ifRight = {})
                    handle.checkpointWalTruncate().fold(ifLeft = {}, ifRight = {})
                },
                logger = logger,
            ),
        historyReadRepository = ExposedHistoryReadRepository(handle),
        featurePolicy = featurePolicy,
        mediaGraphReadRepository = ExposedMediaGraphReadRepository(handle),
    )
}

/**
 * Bootstrapped runtime resources for an offline `miru import <source>` CLI invocation.
 * The owning [dbHandle] is closed automatically by [ImportCliBootstrap.withDatabase].
 */
data class ImportCliContext(
    val config: DatabaseAndSessionConfig,
    val featurePolicy: MediaFeaturePolicy,
    val dbHandle: DatabaseHandle,
) {
    /** Creates a persistence-backed [CanonicalHistoryImportPort] wired with [featurePolicy]. */
    fun createImportPort(includeAuthAccounts: Boolean = true): CanonicalHistoryImportPort =
        createCanonicalHistoryImportPort(
            handle = dbHandle,
            includeAuthAccounts = includeAuthAccounts,
            featurePolicy = featurePolicy,
        )
}

/**
 * Stateful cursor for parsing GNU-style CLI options (`--flag`, `--flag value`, `--flag=value`,
 * and optional short aliases like `-f value`) with consistent error reporting.
 */
class CliArgScanner(
    private val args: List<String>,
    private val usage: String,
    private val err: PrintStream,
) {
    private var index: Int = 0
    var failed: Boolean = false
        private set

    fun hasNext(): Boolean = index < args.size && !failed

    fun peek(): String = args[index]

    fun isHelpFlag(arg: String = peek()): Boolean = arg == "--help" || arg == "-h"

    /** Consumes an exact boolean flag (e.g. `--dry-run`) and invokes [onMatched]. */
    fun consumeFlag(
        flag: String,
        onMatched: () -> Unit,
    ): Boolean {
        if (peek() != flag) return false
        onMatched()
        index++
        return true
    }

    /**
     * Consumes a string option in `--flag value` (or optional [shortFlag] `value`) or
     * `--flag=value` form, passing the trimmed non-empty value to [onValue].
     */
    fun consumeValue(
        longFlag: String,
        shortFlag: String? = null,
        valueDescription: String = "a value",
        onValue: (String) -> Unit,
    ): Boolean =
        consumeParsedValue(
            longFlag = longFlag,
            shortFlag = shortFlag,
            valueDescription = valueDescription,
        ) { value ->
            onValue(value)
            true
        }

    /**
     * Consumes a value option and validates/stores it via [parseAndStore]; returning `false` from
     * [parseAndStore] marks this scanner as [failed].
     */
    fun consumeParsedValue(
        longFlag: String,
        shortFlag: String? = null,
        valueDescription: String = "a value",
        parseAndStore: (String) -> Boolean,
    ): Boolean {
        val arg = peek()
        val inlinePrefix = "$longFlag="
        val rawValue: String? =
            when {
                arg == longFlag || (shortFlag != null && arg == shortFlag) -> {
                    val rawNext = args.getOrNull(index + 1)
                    if (rawNext == null) {
                        fail("Option '$arg' requires $valueDescription.")
                        return true
                    }
                    val next = rawNext.trim()
                    if (next.isEmpty()) {
                        fail("Option '$arg' value must not be blank.")
                        return true
                    }
                    index += 2
                    next
                }

                arg.startsWith(inlinePrefix) -> {
                    val inline = arg.removePrefix(inlinePrefix).trim()
                    if (inline.isEmpty()) {
                        fail("Option '$inlinePrefix' value must not be blank.")
                        return true
                    }
                    index += 1
                    inline
                }

                else -> null
            }
        if (rawValue == null) return false
        if (!parseAndStore(rawValue)) {
            failed = true
        }
        return true
    }

    fun failUnknownOption(arg: String = peek()): Nothing? {
        err.println("Unknown option '$arg'.")
        err.println(usage)
        failed = true
        return null
    }

    fun fail(
        message: String,
        includeUsage: Boolean = false,
    ): Nothing? {
        err.println(message)
        if (includeUsage) {
            err.println(usage)
        }
        failed = true
        return null
    }
}

/**
 * Shared CLI bootstrap, argument parsing, error printing, and summary formatting helpers used by
 * all `miru import <tautulli|tracearr|server|reconcile>` subcommands.
 */
object ImportCliBootstrap {
    /**
     * Loads database/session config, optionally resolves [MediaFeaturePolicy], opens and migrates
     * the configured database, runs [block], and guarantees database teardown on completion.
     */
    fun withDatabase(
        env: Map<String, String> = System.getenv(),
        hocon: ConfigSource? = ConfigSource.fromClasspathResource(),
        err: PrintStream = System.err,
        loadMediaFeatures: Boolean = true,
        block: (ImportCliContext) -> Int,
    ): Int {
        val config =
            AppConfigLoader
                .loadDatabaseAndSessionConfig(env = env, hocon = hocon)
                .fold(
                    ifLeft = { error ->
                        printConfigError(error, err)
                        return 1
                    },
                    ifRight = { it },
                )

        val featurePolicy =
            if (loadMediaFeatures) {
                val enabledFeatures =
                    loadEnabledMediaFeatures(env = env, hocon = hocon)
                        .fold(
                            ifLeft = { error ->
                                printConfigError(error, err)
                                return 1
                            },
                            ifRight = { it },
                        )
                MediaFeaturePolicy(enabledFeatures)
            } else {
                MediaFeaturePolicy.NONE
            }

        val dbHandle =
            DatabaseFactory
                .createAndMigrate(config.database)
                .fold(
                    ifLeft = { error ->
                        err.println("Database initialization failed: ${error.message}")
                        return 1
                    },
                    ifRight = { it },
                )

        return dbHandle.use { handle ->
            block(
                ImportCliContext(
                    config = config,
                    featurePolicy = featurePolicy,
                    dbHandle = handle,
                ),
            )
        }
    }

    /** Prints a [MiruError.ValidationError] from config loading with field-level details. */
    fun printConfigError(
        error: MiruError.ValidationError,
        err: PrintStream,
    ) {
        err.println("Configuration error: ${error.message}")
        error.fieldErrors.forEach { (field, detail) ->
            err.println("  - $field: $detail")
        }
    }

    /** Prints a failed operation message and returns exit code `1`. */
    fun failOperation(
        operationLabel: String,
        error: MiruError,
        err: PrintStream,
    ): Int {
        err.println("$operationLabel: ${error.message}")
        return 1
    }

    /** Parses an ISO-8601 UTC timestamp (and optionally positive epoch ms) for `--since`/`--until`. */
    fun parseTimestampOption(
        raw: String,
        flag: String,
        err: PrintStream,
        allowEpochMs: Boolean = true,
    ): Long? {
        val trimmed = raw.trim()
        val parsed =
            if (allowEpochMs) {
                trimmed.toLongOrNull()?.takeIf { it > 0L }
                    ?: Either.catch { Instant.parse(trimmed).toEpochMilli() }.getOrNull()?.takeIf { it > 0L }
            } else {
                Either.catch { Instant.parse(trimmed).toEpochMilli() }.getOrNull()?.takeIf { it > 0L }
            }
        if (parsed == null) {
            val expected =
                if (allowEpochMs) {
                    "ISO-8601 timestamp (e.g. 2025-01-01T00:00:00Z) or epoch ms"
                } else {
                    "ISO-8601 UTC timestamp after 1970-01-01T00:00:00Z"
                }
            err.println("Invalid $flag value '$trimmed'. Expected $expected.")
            return null
        }
        return parsed
    }

    /** Parses an integer within [range] for bounded numeric CLI flags. */
    fun parseIntInRange(
        raw: String,
        flag: String,
        range: IntRange,
        err: PrintStream,
        expectedDescription: String = "integer in ${range.first}..${range.last}",
    ): Int? {
        val parsed = raw.trim().toIntOrNull()?.takeIf { it in range }
        if (parsed == null) {
            err.println("Invalid $flag '$raw': expected $expectedDescription.")
            return null
        }
        return parsed
    }

    /** Prints aligned `  <label><value>` summary lines to [out]. */
    fun printAlignedFields(
        out: PrintStream,
        fields: List<Pair<String, Any>>,
        labelWidth: Int,
    ) {
        fields.forEach { (label, value) ->
            out.println("  ${label.padEnd(labelWidth)}$value")
        }
    }

    /** Prints an optional warnings block to [out] when [warnings] is non-empty. */
    fun printWarnings(
        warnings: List<String>,
        out: PrintStream,
    ) {
        if (warnings.isNotEmpty()) {
            out.println("  warnings (${warnings.size}):")
            warnings.forEach { warning ->
                out.println("    - $warning")
            }
        }
    }
}
