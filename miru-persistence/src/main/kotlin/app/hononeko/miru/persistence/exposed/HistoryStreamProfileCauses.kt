package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.TranscodeCause
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.jdbcConnection
import app.hononeko.miru.persistence.table.HistoryStreamProfileCausesTable
import app.hononeko.miru.persistence.table.HistoryStreamProfileDimTable
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager

private const val CAUSE_QUERY_CHUNK_SIZE = 500

internal fun parseTranscodeCauseCodes(raw: String?): List<String> =
    raw
        ?.split(',')
        ?.asSequence()
        ?.map { it.trim().lowercase() }
        ?.filter { it.isNotEmpty() }
        ?.distinct()
        ?.toList()
        .orEmpty()

internal fun insertStreamProfileCauses(profiles: List<HistoryStreamProfileDimRow>) {
    val pairs = ArrayList<Pair<Int, String>>()
    for (row in profiles) {
        for (code in parseTranscodeCauseCodes(row.key.transcodeCauses)) {
            pairs += row.id to code
        }
    }
    if (pairs.isEmpty()) return
    for (chunk in pairs.chunked(CAUSE_QUERY_CHUNK_SIZE)) {
        HistoryStreamProfileCausesTable.batchInsert(
            data = chunk,
            ignore = true,
            shouldReturnGeneratedValues = false,
        ) { (profileId, causeCode) ->
            this[HistoryStreamProfileCausesTable.profileId] = profileId
            this[HistoryStreamProfileCausesTable.causeCode] = causeCode
        }
    }
}

internal fun findMatchingStreamProfileIdsByCauses(
    causeSets: List<Set<TranscodeCause>>,
    onFallbackRow: (HistoryStreamProfileDimRow) -> Unit,
): List<Int> {
    val tx = TransactionManager.current()
    val jdbc = tx.jdbcConnection()
    val dialect = SqlDialectOps.forConnection(jdbc)
    val matching = LinkedHashSet<Int>()

    if (causeSets.isEmpty()) {
        val allNonDirectQuery =
            buildSql(dialect) {
                append(
                    """
                    SELECT id
                    FROM history_stream_profile_dim
                    WHERE LOWER(TRIM(stream_decision)) NOT IN ('direct_play', 'directplay')
                    """.trimIndent(),
                )
            }
        allNonDirectQuery.forEachRow(jdbc, dialect) { rs ->
            matching += rs.getInt(1)
        }
        return matching.toList()
    }
    if (causeSets.any { it.isEmpty() }) return emptyList()

    // Filter classified profiles purely in SQL via the normalized bridge table.
    val sqlMatchedQuery =
        buildSql(dialect) {
            append(
                """
                SELECT p.id
                FROM history_stream_profile_dim p
                WHERE LOWER(TRIM(p.stream_decision)) NOT IN ('direct_play', 'directplay')
                """.trimIndent(),
            )
            for (causeSet in causeSets) {
                val codes = causeSet.map { it.code }.distinct()
                append(" AND EXISTS (SELECT 1 FROM history_stream_profile_causes c WHERE c.profile_id = p.id AND ")
                inStrings("c.cause_code", codes)
                append(")")
            }
        }
    sqlMatchedQuery.forEachRow(jdbc, dialect) { rs ->
        matching += rs.getInt(1)
    }

    // Only inspect rows without bridge entries (legacy NULL/blank transcode_causes or rows
    // inserted by an older pod during a rolling update).
    val unindexedQuery =
        buildSql(dialect) {
            append(
                """
                SELECT p.id
                FROM history_stream_profile_dim p
                WHERE LOWER(TRIM(p.stream_decision)) NOT IN ('direct_play', 'directplay')
                  AND NOT EXISTS (SELECT 1 FROM history_stream_profile_causes c WHERE c.profile_id = p.id)
                """.trimIndent(),
            )
        }
    val unindexedIds = ArrayList<Int>()
    unindexedQuery.forEachRow(jdbc, dialect) { rs ->
        unindexedIds += rs.getInt(1)
    }
    if (unindexedIds.isNotEmpty()) {
        for (chunk in unindexedIds.chunked(CAUSE_QUERY_CHUNK_SIZE)) {
            HistoryStreamProfileDimTable
                .selectAll()
                .where { HistoryStreamProfileDimTable.id inList chunk }
                .forEach { resultRow ->
                    val row = resultRow.toHistoryStreamProfileDimRow()
                    val actual = row.resolvedTranscodeCauses()
                    if (causeSets.all { expected -> actual.any { it in expected } }) {
                        onFallbackRow(row)
                        matching += row.id
                    }
                }
        }
    }
    return matching.toList()
}
