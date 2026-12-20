package com.finaxis.platform.segregation.engine

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.segregation.RouteScope
import com.finaxis.platform.segregation.SegregationRegistry
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * What the report says about the build it came from (decision R): the time of the run, the git
 * commit and whether the tree was dirty, and the latest applied Flyway version.
 */
data class ReportMeta(
    val generatedAt: Instant,
    val commit: String,
    val dirty: Boolean,
    val flywayVersion: String,
)

/**
 * Writes `segregation-report.json` and `segregation-report.md` (#514, decision R) from one run:
 * the routes with their probes and outcomes, the not-exercised routes with their reasons, the
 * findings by type, the platform refusals, the table digests and the planted-leak result.
 *
 * It keeps no finding's [Finding.detail] and no id, marker, tenant code or name: the report is
 * kept by CI and read by an auditor, so what it holds is the route, the probe and the outcome. A
 * finding is listed as its type, its route key and its probe label (for example `{branch_id}`).
 *
 * The JSON is written by the application's own mapper ([ApiJsonCodec], the one every API response
 * uses), pretty-printed, so the report is the same JSON shape the API speaks.
 */
object SegregationReportWriter {
    private val mapper: JsonMapper = ApiJsonCodec().mapper

    /** Writes both files into [dir], creating it. [planted] is the self-test run, if any. */
    fun write(
        run: SegregationRun,
        planted: SegregationRun?,
        dir: Path,
        meta: ReportMeta,
    ) {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve(JSON_FILE), json(run, planted, meta) + "\n")
        Files.writeString(dir.resolve(MARKDOWN_FILE), markdown(run, planted, meta))
    }

    /** The JSON document of one run. */
    private fun json(
        run: SegregationRun,
        planted: SegregationRun?,
        meta: ReportMeta,
    ): String {
        val document =
            linkedMapOf<String, Any?>(
                "generated_at" to meta.generatedAt.toString(),
                "git_commit" to meta.commit,
                "git_dirty" to meta.dirty,
                "flyway_version" to meta.flywayVersion,
                "route_counts" to routeCounts(run),
                "routes" to run.routes.map { routeJson(it) },
                "not_exercised" to
                    notExercised(run).map { (key, reason) ->
                        mapOf("route" to key, "reason" to reason)
                    },
                "findings_by_type" to typeCounts(run),
                "findings" to run.findings.map { findingJson(it) },
                "platform_refusals" to platformRefusals(run),
                "tables" to run.tables.map { tableJson(it) },
                "planted_leak" to planted?.let { plantedJson(it) },
            )
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(document)
    }

    /** The Markdown document of one run: one row per route, and the digest per table. */
    private fun markdown(
        run: SegregationRun,
        planted: SegregationRun?,
        meta: ReportMeta,
    ): String =
        buildString {
            appendLine("# Tenant segregation report")
            appendLine()
            appendLine("- Generated at: ${meta.generatedAt} (UTC)")
            appendLine("- Git commit: ${meta.commit}${if (meta.dirty) " (dirty tree)" else ""}")
            appendLine("- Latest Flyway version: ${meta.flywayVersion}")
            appendLine()
            appendLine("## Routes")
            appendLine()
            appendLine("| Method | Pattern | Scope | Classification | Probes | Outcome | Reason |")
            appendLine("| --- | --- | --- | --- | --- | --- | --- |")
            run.routes.forEach { appendLine(routeRow(it)) }
            appendLine()
            appendLine("## Findings by type")
            appendLine()
            appendLine("| Type | Count |")
            appendLine("| --- | --- |")
            typeCounts(run).forEach { (type, count) -> appendLine("| $type | $count |") }
            appendLine()
            appendLine("## Findings")
            appendLine()
            appendLine("| Type | Route | Probe |")
            appendLine("| --- | --- | --- |")
            run.findings.forEach {
                appendLine("| ${it.type.name} | ${it.route.orEmpty()} | ${it.probe.orEmpty()} |")
            }
            appendLine()
            appendLine("## Tenant tables (tenant B)")
            appendLine()
            appendLine("| Table | Rows of B | Unchanged |")
            appendLine("| --- | --- | --- |")
            run.tables.forEach {
                appendLine("| ${it.table} | ${it.rowsOfB} | ${it.unchanged} |")
            }
            if (planted != null) {
                appendLine()
                appendLine("## Planted leak self-test")
                appendLine()
                appendLine("Findings: ${planted.findings.size}.")
            }
        }

    private fun routeRow(result: RouteResult): String {
        val route = result.route
        val outcomes =
            result.probes
                .map { it.outcome.name }
                .distinct()
                .joinToString(", ")
        val reason = SegregationRegistry.NOT_EXERCISED[route.key].orEmpty()
        return "| ${route.method.name()} | ${route.pattern} | ${route.scope} | " +
            "${result.classification} | ${result.probes.size} | $outcomes | $reason |"
    }

    private fun routeJson(result: RouteResult): Map<String, Any?> =
        linkedMapOf(
            "method" to result.route.method.name(),
            "pattern" to result.route.pattern,
            "scope" to result.route.scope.name,
            "classification" to result.classification,
            "probes" to
                result.probes.map {
                    mapOf(
                        "kind" to it.kind.name,
                        "target" to it.target,
                        "status" to it.status,
                        "code" to it.code,
                        "outcome" to it.outcome.name,
                    )
                },
        )

    private fun routeCounts(run: SegregationRun): Map<String, Any?> {
        val byScope =
            run.routes
                .groupingBy { it.route.scope.name }
                .eachCount()
                .toSortedMap()
        val byKind =
            run.routes
                .flatMap { it.probes }
                .groupingBy { it.kind.name }
                .eachCount()
                .toSortedMap()
        val byOutcome =
            run.routes
                .flatMap { it.probes }
                .groupingBy { it.outcome.name }
                .eachCount()
                .toSortedMap()
        val lookups =
            run.routes
                .flatMap { it.probes }
                .mapNotNull { it.lookup }
                .groupingBy { it }
                .eachCount()
                .toSortedMap()
        return mapOf(
            "by_scope" to byScope,
            "by_probe_kind" to byKind,
            "by_outcome" to byOutcome,
            "reference_lookups_observed" to lookups,
        )
    }

    private fun notExercised(run: SegregationRun): List<Pair<String, String>> =
        run.routes
            .filter { result -> result.probes.any { it.outcome == ProbeOutcome.NOT_EXERCISED } }
            .map { it.route.key to SegregationRegistry.NOT_EXERCISED[it.route.key].orEmpty() }

    /**
     * The platform routes by what their gate showed: refused by the gate (proven), and not proven
     * because a validation refusal answered first (listed in
     * `PLATFORM_ROUTES_REFUSED_BY_VALIDATION`).
     */
    private fun platformRefusals(run: SegregationRun): Map<String, Any?> {
        val platform = run.routes.filter { it.route.scope == RouteScope.PLATFORM }
        val refused =
            platform.count { result ->
                result.probes.all { it.outcome == ProbeOutcome.REFUSED_IDENTICALLY }
            }
        val notProven =
            platform.count { result ->
                result.probes.any { it.outcome == ProbeOutcome.GATE_NOT_PROVEN }
            }
        return mapOf(
            "routes" to platform.size,
            "refused" to refused,
            "gate_not_proven" to notProven,
        )
    }

    /** One finding as the report lists it: its type, its route key and its probe label. */
    private fun findingJson(finding: Finding): Map<String, Any?> =
        mapOf("type" to finding.type.name, "route" to finding.route, "probe" to finding.probe)

    private fun plantedJson(run: SegregationRun): Map<String, Any?> =
        mapOf("findings_by_type" to typeCounts(run))

    private fun typeCounts(run: SegregationRun): Map<String, Int> =
        run.findings
            .groupingBy { it.type.name }
            .eachCount()
            .toSortedMap()

    private fun tableJson(table: TableDigestResult): Map<String, Any?> =
        mapOf("table" to table.table, "rows_of_b" to table.rowsOfB, "unchanged" to table.unchanged)

    private const val JSON_FILE = "segregation-report.json"
    private const val MARKDOWN_FILE = "segregation-report.md"
}
