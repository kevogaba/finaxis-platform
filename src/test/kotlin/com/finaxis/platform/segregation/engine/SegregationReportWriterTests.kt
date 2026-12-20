package com.finaxis.platform.segregation.engine

import com.finaxis.platform.segregation.RouteInfo
import com.finaxis.platform.segregation.RouteScope
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpMethod
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/**
 * The report holds no id, marker or tenant code (#514, decision R): a run whose finding names one
 * in its detail writes neither into either file, and the Markdown lists every route once.
 */
class SegregationReportWriterTests {
    private val id = UUID.fromString("0190a3c2-7d4e-7f10-9a3b-5c6d7e8f9012")
    private val marker = "SEGBMARKERQ7"

    @Test
    fun `the report holds no id, marker or tenant code`(
        @TempDir dir: Path,
    ) {
        val run = run(detail = "names $id and $marker")

        SegregationReportWriter.write(run, null, dir, meta())

        for (file in listOf("segregation-report.json", "segregation-report.md")) {
            val text = Files.readString(dir.resolve(file))
            assertThat(text).describedAs(file).doesNotContain(id.toString(), marker)
        }
    }

    @Test
    fun `the Markdown lists every route once`(
        @TempDir dir: Path,
    ) {
        val run = run(detail = "no id")

        SegregationReportWriter.write(run, null, dir, meta())

        val markdown = Files.readString(dir.resolve("segregation-report.md"))
        for (route in run.routes) {
            val cell = "| ${route.route.pattern} |"
            val occurrences = markdown.split(cell).size - 1
            assertThat(occurrences).describedAs(route.route.key).isEqualTo(1)
        }
    }

    @Test
    fun `each finding is listed by type, route and probe label`(
        @TempDir dir: Path,
    ) {
        val run = run(detail = "no id")

        SegregationReportWriter.write(run, null, dir, meta())

        val json = Files.readString(dir.resolve("segregation-report.json"))
        val markdown = Files.readString(dir.resolve("segregation-report.md"))
        val route = checkNotNull(run.findings.single().route)
        assertThat(
            json,
        ).describedAs("the JSON finding").contains(route, "FOREIGN_DATA", "{branch_id}")
        assertThat(
            markdown,
        ).describedAs("the Markdown finding").contains("| FOREIGN_DATA | $route |")
    }

    @Test
    fun `a ratchet finding merged into the run reaches both report files`(
        @TempDir dir: Path,
    ) {
        // A table with no row of B's that is not listed as unseeded: the ratchet's finding has no
        // route, so only the merged run can carry it into the reports (review F9).
        val base =
            run(detail = "no id").copy(
                tables = listOf(TableDigestResult("zz_unseeded_probe_table", 0, true)),
            )
        val combined = UnseededTableRatchet.attach(base)

        SegregationReportWriter.write(combined, null, dir, meta())

        for (file in listOf("segregation-report.json", "segregation-report.md")) {
            assertThat(Files.readString(dir.resolve(file)))
                .describedAs(file)
                .contains("UNSEEDED_TABLE")
        }
    }

    private fun run(detail: String): SegregationRun {
        val route = route("/api/{version}/tenant/branches/{branch_id}", listOf("branch_id"))
        val other = route("/api/{version}/tenant/branches", emptyList())
        val probe =
            ProbeResult(
                route.key,
                ProbeKind.PATH,
                "{branch_id}",
                404,
                ProbeOutcome.REFUSED_IDENTICALLY,
            )
        return SegregationRun(
            routes =
                listOf(
                    RouteResult(route, "ID_ROUTE", listOf(probe)),
                    RouteResult(other, "COLLECTION", emptyList()),
                ),
            findings = listOf(Finding(FindingType.FOREIGN_DATA, route.key, "{branch_id}", detail)),
            tables = listOf(TableDigestResult("branch", 1, true)),
        )
    }

    private fun route(
        pattern: String,
        variables: List<String>,
    ) = RouteInfo(
        method = HttpMethod.GET,
        pattern = pattern,
        controller = "com.example.Controller",
        handler = "Controller#get",
        scope = RouteScope.TENANT,
        pathVariables = variables,
    )

    private fun meta() =
        ReportMeta(
            generatedAt = Instant.parse("2026-12-19T10:00:00Z"),
            commit = "abc1234",
            dirty = false,
            flywayVersion = "65",
        )
}
