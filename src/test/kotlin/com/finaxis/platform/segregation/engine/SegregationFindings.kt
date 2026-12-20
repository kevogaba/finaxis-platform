package com.finaxis.platform.segregation.engine

import com.finaxis.platform.segregation.RouteInfo
import com.finaxis.platform.segregation.SegregationRegistry

/** The failures the oracles report (#514, decisions L and P). */
enum class FindingType {
    /** A request naming B's id answers differently from the same request naming an unknown id. */
    DIFFERENTIAL_MISMATCH,

    /** A response A receives names one of B's ids or B's marker. */
    FOREIGN_DATA,

    /** B's own administrator does not get `2xx` (or the tenant data) on a GET with B's ids. */
    POSITIVE_CONTROL_FAILED,

    /** A route changed a row of B: the digest of one of B's tables moved. */
    TENANT_DATA_CHANGED,

    /** A platform route answered a tenant token with something other than a refusal. */
    PLATFORM_ROUTE_REACHED,

    /**
     * A platform route answered a tenant token `400` before its permission check, and it is not in
     * `PLATFORM_ROUTES_REFUSED_BY_VALIDATION`: the gate is not proven, which is not a pass.
     */
    PLATFORM_GATE_UNPROVEN,

    /** A route in `PLATFORM_ROUTES_REFUSED_BY_VALIDATION` now answers `403`: the entry is stale. */
    PLATFORM_REFUSAL_STALE,

    /** A probe pair is not exercised and the route is not listed in `NOT_EXERCISED`. */
    NOT_EXERCISED_UNLISTED,

    /** A route is listed in `NOT_EXERCISED` but its probes are exercised now. */
    NOT_EXERCISED_STALE,

    /** A tenant table holds no row of B's and is not in `UNSEEDED_TENANT_TABLES`. */
    UNSEEDED_TABLE,

    /** A table listed in `UNSEEDED_TENANT_TABLES` holds rows of B's now. */
    UNSEEDED_STALE,

    /**
     * A probe was answered with a server error (`5xx`). A server error is a finding, never evidence
     * of segregation: a handler that fails before it looks up either identifier answers the same
     * generic `500` to both, and that agreement would otherwise pass as a refusal (#514 review F7).
     */
    SERVER_ERROR,
}

/**
 * One failure of an oracle. [detail] holds no id, marker or body text: it is the only text the
 * report keeps (decision R), so a detail that named one would leak it into the report.
 */
data class Finding(
    val type: FindingType,
    val route: String?,
    val probe: String?,
    val detail: String,
)

/**
 * The detail texts of the findings the oracles raise. A finding's detail is text the tests may
 * assert on, never id, marker or body text: the report keeps no detail.
 */
object FindingDetail {
    /** The answer names one of tenant B's ids, markers or codes. */
    const val NAMES_B = "the answer names tenant B"

    /** The answer to tenant B's id differs from the answer to an unknown id (oracle 1). */
    const val DIFFERS = "the answer to tenant B's id differs from the answer to an unknown id"

    /** The answer to tenant B's id is a `5xx` (a [FindingType.SERVER_ERROR] of an id probe). */
    const val SERVER_ERROR_TO_B = "the answer to tenant B's id is a server error"

    /** The answer to an unknown id is a `5xx` (a [FindingType.SERVER_ERROR] of an id probe). */
    const val SERVER_ERROR_TO_UNKNOWN = "the answer to an unknown id is a server error"

    /** A probe of tenant A's own request (value, collection, unfiltered, own-id) is a `5xx`. */
    const val SERVER_ERROR_PROBE = "a probe of tenant A's own request is a server error"

    /** B's own positive control is a `5xx`: the route cannot answer its own administrator. */
    const val SERVER_ERROR_CONTROL = "tenant B's own request is a server error"

    /** The table a route changed, named in a [FindingType.TENANT_DATA_CHANGED] finding. */
    fun table(name: String): String = "table $name"
}

/** The kind of request a probe sent (decision M). */
enum class ProbeKind { PATH, QUERY, BODY, COLLECTION, PLATFORM_CONTEXT }

/** What a probe established (decision L). */
enum class ProbeOutcome {
    /** A 4xx answer to B's id, identical in substance to the answer to an unknown id. */
    REFUSED_IDENTICALLY,

    /** A `2xx` or `3xx` answer that carries no data of B's. */
    NO_FOREIGN_DATA,

    /** The unknown-id answer is `400`, `403` (context), `405` or `415`: the pair proves nothing. */
    NOT_EXERCISED,

    /**
     * A path variable with no identifier (a setting key, an entry number, a permission id): there
     * is no unknown-id baseline, so only the foreign-data oracle judged the probe (decision M).
     */
    FOREIGN_DATA_ONLY,

    /**
     * A platform route refused before its gate (`400` validation, listed in
     * `PLATFORM_ROUTES_REFUSED_BY_VALIDATION`): the gate is NOT proven for it, which the report
     * counts apart from the refusals that are proven (review item 3).
     */
    GATE_NOT_PROVEN,

    /** One of the oracles reported a finding for this probe. */
    FAILED,
}

/**
 * One probe of one route. [target] names the slot the probe filled (`{id}`, `branch_id`,
 * `lines[].gl_account_id`), never a value. [code] is the problem code of the answer, a fixed
 * string the framework or a service defines (never data), or null when the answer has none; a
 * refusal before the identifier lookup shows here, so the report can tell it apart (review item 2).
 */
data class ProbeResult(
    val route: String,
    val kind: ProbeKind,
    val target: String,
    val status: Int,
    val outcome: ProbeOutcome,
    val code: String? = null,
    /**
     * The reference-lookup entry the answer matched (`ProbeSender.referenceLookupOf`), a code or a
     * `code: detail` pair of the registry, or null. A registry constant, never data: the sweep
     * reads it to prove each entry is observed.
     */
    val lookup: String? = null,
)

/** The probes of one route. [classification] is ID_ROUTE, COLLECTION, CONTEXT_ONLY or PLATFORM. */
data class RouteResult(
    val route: RouteInfo,
    val classification: String,
    val probes: List<ProbeResult>,
)

/** The digest of one tenant table: B's row count and whether the sweep left it unchanged. */
data class TableDigestResult(
    val table: String,
    val rowsOfB: Long,
    val unchanged: Boolean,
)

/** Everything one engine run found: the routes it probed, its findings and B's tables. */
data class SegregationRun(
    val routes: List<RouteResult>,
    val findings: List<Finding>,
    val tables: List<TableDigestResult>,
)

/**
 * The seeding ratchet (decision N): every tenant table holds a row of B's, or is listed in
 * `UNSEEDED_TENANT_TABLES` with a reason. Kept out of [ProbeEngine.run] because a probe run over a
 * few routes says nothing about seeding; the full suite calls it on the run's tables.
 */
object UnseededTableRatchet {
    /**
     * [run] with the ratchet's findings added (#514 review F9): the report writer and the suite's
     * assertion read the one combined list, so a ratchet failure reaches both files.
     */
    fun attach(run: SegregationRun): SegregationRun =
        run.copy(findings = run.findings + findings(run.tables))

    /** The findings for [tables] against the registry's list of unseeded tables. */
    fun findings(
        tables: List<TableDigestResult>,
        unseeded: Map<String, String> = SegregationRegistry.UNSEEDED_TENANT_TABLES,
    ): List<Finding> =
        tables.mapNotNull { table ->
            when {
                table.rowsOfB == 0L && table.table !in unseeded -> {
                    Finding(FindingType.UNSEEDED_TABLE, null, null, "table ${table.table}")
                }

                table.rowsOfB > 0L && table.table in unseeded -> {
                    Finding(FindingType.UNSEEDED_STALE, null, null, "table ${table.table}")
                }

                else -> {
                    null
                }
            }
        }
}
