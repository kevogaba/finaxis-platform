package com.finaxis.platform.segregation

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.PERMISSION
import com.finaxis.platform.segregation.engine.Finding
import com.finaxis.platform.segregation.engine.FindingDetail
import com.finaxis.platform.segregation.engine.FindingType
import com.finaxis.platform.segregation.engine.GitState
import com.finaxis.platform.segregation.engine.ProbeEngine
import com.finaxis.platform.segregation.engine.ProbeKind
import com.finaxis.platform.segregation.engine.ProbeOutcome
import com.finaxis.platform.segregation.engine.ProbeRequestFactory
import com.finaxis.platform.segregation.engine.ProbeSender
import com.finaxis.platform.segregation.engine.ReportMeta
import com.finaxis.platform.segregation.engine.ResponseNormaliser
import com.finaxis.platform.segregation.engine.RouteShape
import com.finaxis.platform.segregation.engine.SegregationReportWriter
import com.finaxis.platform.segregation.engine.SegregationRun
import com.finaxis.platform.segregation.engine.TenantDataDigest
import com.finaxis.platform.segregation.engine.UnseededTableRatchet
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.ApplicationContext
import org.springframework.http.HttpMethod
import org.springframework.test.web.servlet.MockMvc
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant

/**
 * The tenant-segregation suite (#514, decisions L, P and R). The engine runs over the planted
 * defects and must report exactly its twelve findings; the branch routes must report none; the
 * platform routes must refuse a tenant; the audit export must answer B's own request with rows
 * (its streamed body is read through the async dispatch). Reports go to a JUnit temporary
 * directory, which JUnit deletes; the build's own report comes from the release run.
 */
@SegregationTest
class TenantSegregationSuiteTests(
    private val context: ApplicationContext,
    private val database: IsolatedPostgresDatabase,
    private val mockMvc: MockMvc,
    private val apiJsonCodec: ApiJsonCodec,
    @Qualifier("requestMappingHandlerMapping")
    private val handlerMapping: RequestMappingHandlerMapping,
) {
    private val tenants: SegregationTenants by lazy {
        SegregationSeeder(SeedingServices.of(context), database).tenants()
    }

    private val tenantCode: String? by lazy {
        database.ownerDsl
            .select(ORGANISATION.TENANT_CODE)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(tenants.b.organisationId))
            .fetchOne(ORGANISATION.TENANT_CODE)
    }

    private val engine: ProbeEngine by lazy {
        val index = OpenApiIndex.load(mockMvc, apiJsonCodec)
        ProbeEngine(
            mockMvc = mockMvc,
            index = index,
            tenants = tenants,
            tenantCodes = setOfNotNull(tenantCode),
            adminCodes = tenantScopeCodes(),
            digest = TenantDataDigest(database.ownerDsl),
        )
    }

    @Test
    fun `the detector reports every planted leak`(
        @TempDir dir: Path,
    ) {
        val routes = plantedRoutes()
        val run = runRestoringBranchOfB(routes)

        val read = keyOf(routes, HttpMethod.GET, PLANTED_BRANCH)
        val list = keyOf(routes, HttpMethod.GET, PLANTED_LIST)
        val write = keyOf(routes, HttpMethod.POST, PLANTED_RENAME)
        val detail = keyOf(routes, HttpMethod.GET, PLANTED_DETAIL)
        val boom = keyOf(routes, HttpMethod.GET, PLANTED_BOOM)
        val assignments = keyOf(routes, HttpMethod.GET, PLANTED_ASSIGNMENTS)
        val search = keyOf(routes, HttpMethod.POST, PLANTED_SEARCH)
        val expected =
            listOf(
                Triple(FindingType.FOREIGN_DATA, search, FindingDetail.NAMES_B),
                Triple(FindingType.DIFFERENTIAL_MISMATCH, read, FindingDetail.DIFFERS),
                Triple(FindingType.FOREIGN_DATA, read, FindingDetail.NAMES_B),
                Triple(FindingType.FOREIGN_DATA, list, FindingDetail.NAMES_B),
                Triple(FindingType.DIFFERENTIAL_MISMATCH, write, FindingDetail.DIFFERS),
                Triple(FindingType.TENANT_DATA_CHANGED, write, FindingDetail.table("branch")),
                Triple(FindingType.DIFFERENTIAL_MISMATCH, detail, FindingDetail.DIFFERS),
                Triple(FindingType.FOREIGN_DATA, detail, FindingDetail.NAMES_B),
                Triple(FindingType.SERVER_ERROR, boom, FindingDetail.SERVER_ERROR_TO_B),
                Triple(FindingType.SERVER_ERROR, boom, FindingDetail.SERVER_ERROR_TO_UNKNOWN),
                Triple(FindingType.SERVER_ERROR, boom, FindingDetail.SERVER_ERROR_PROBE),
                Triple(FindingType.SERVER_ERROR, boom, FindingDetail.SERVER_ERROR_CONTROL),
                // Found only by the unfiltered own-id probe: A's branch filter hides B's rows.
                Triple(FindingType.FOREIGN_DATA, assignments, FindingDetail.NAMES_B),
            )
        assertThat(triplesOf(run.findings))
            .describedAs("the planted leaks, by (type, route, detail)")
            .containsExactlyInAnyOrderElementsOf(expected)
        assertThat(run.findings).describedAs("the planted total").hasSize(PLANTED_TOTAL)
        val assignmentLeak =
            run.findings.single {
                it.route == assignments && it.type == FindingType.FOREIGN_DATA
            }
        assertThat(assignmentLeak.probe)
            .describedAs("the assignments leak comes from the own-ids, unfiltered probe")
            .isEqualTo("own ids, unfiltered")

        SegregationReportWriter.write(run, null, dir, reportMeta())
        assertThat(reportText(dir)).describedAs("the planted report").contains("DIFFERENTIAL")
    }

    @Test
    fun `the branch routes are segregated`(
        @TempDir dir: Path,
    ) {
        val routes =
            SegregationRouteInventory.collect(handlerMapping) {
                SegregationRouteInventory.production(it) && it.simpleName == "BranchController"
            }
        val run = runRestoringBranchOfB(routes)

        SegregationReportWriter.write(run, null, dir, reportMeta())
        assertThat(run.findings)
            .describedAs("findings on the branch routes; a leak is a defect, not a registry entry")
            .isEmpty()
    }

    @Test
    fun `the report names no tenant code, marker or identifier of tenant B`(
        @TempDir dir: Path,
    ) {
        val routes = plantedRoutes()
        val run = runRestoringBranchOfB(routes)

        SegregationReportWriter.write(run, null, dir, reportMeta())

        assertNoTenantBValue(reportText(dir))
    }

    @Test
    fun `the audit export answers tenant B's own request with rows`() {
        val index = OpenApiIndex.load(mockMvc, apiJsonCodec)
        val route = exportRoute()
        val factory = ProbeRequestFactory(tenants.b.marker, tenants.b.businessDate())
        val call = factory.controlCall(RouteShape.of(index, route), tenants.b)
        val answer = ProbeSender(mockMvc, apiJsonCodec.mapper).send(call, tokenB())

        assertThat(answer.status).describedAs("B export status").isBetween(200, 299)
        assertThat(answer.body.lines().size).describedAs("B's export lines").isGreaterThan(1)
        val ids =
            tenants.b.allIds
                .map { it.toString() }
                .toSet()
        assertThat(ResponseNormaliser.namesForeignData(answer.body, ids))
            .describedAs("B's export names one of B's rows")
            .isTrue()
    }

    @Test
    fun `B's own export write is not attributed to a probe of A`() {
        // The export writes an audit.export row in B on the positive control; that write is B's
        // own, made after A's probes, so it must not be attributed to a probe of A.
        val run = runRestoringBranchOfB(listOf(exportRoute()))

        assertThat(run.findings)
            .describedAs("findings on the export route")
            .isEmpty()
    }

    @Test
    fun `the platform routes refuse a tenant token`() {
        val routes =
            SegregationRouteInventory
                .collect(handlerMapping) { SegregationRouteInventory.production(it) }
                .filter { it.scope == RouteScope.PLATFORM }
        assertThat(routes).describedAs("the platform routes of the inventory").isNotEmpty()

        val run = runRestoringBranchOfB(routes)

        assertThat(run.findings)
            .describedAs("a platform route answered a tenant token with other than a refusal")
            .isEmpty()
    }

    @Test
    fun `a value-only path variable is judged by the foreign-data oracle alone`() {
        val routes =
            SegregationRouteInventory.collect(handlerMapping) {
                SegregationRouteInventory.production(it) && it.simpleName == "JournalController"
            }
        val run = runRestoringBranchOfB(routes)

        val byNumber =
            run.routes.single { it.route.pattern.endsWith("/journals/by-number/{entry_number}") }
        val valueProbe = byNumber.probes.single { it.kind == ProbeKind.PATH }
        assertThat(valueProbe.outcome).isEqualTo(ProbeOutcome.FOREIGN_DATA_ONLY)
        assertThat(run.findings.filter { it.route == byNumber.route.key })
            .describedAs("findings on the by-number route")
            .isEmpty()
    }

    @Test
    fun `no tenant route lets one tenant reach another's data`() {
        val routes =
            SegregationRouteInventory
                .collect(handlerMapping) { SegregationRouteInventory.production(it) }
                .filter { it.scope == RouteScope.TENANT || it.scope == RouteScope.PLATFORM }
        // The ratchet's findings join the run's own before anything reads it (review F9): the
        // assertion and both archived reports then see the same list.
        val combined = UnseededTableRatchet.attach(runRestoringBranchOfB(routes))

        SegregationReportWriter.write(combined, null, REPORT_DIR, reportMeta(flywayVersion()))
        // Every reference-lookup entry must be observed by the sweep (review item 7): an entry no
        // route answers with is stale, and a stale entry that stayed would pass a route it no
        // longer describes.
        val observed =
            combined.routes
                .flatMap { it.probes }
                .mapNotNull { it.lookup }
                .toSet()
        val expected =
            ProbeSender.REFERENCE_LOOKUP_CODES +
                ProbeSender.REFERENCE_LOOKUP_REFUSALS.map { (code, detail) -> "$code: $detail" }
        assertThat(expected - observed)
            .describedAs("reference lookup entries no route of the sweep observed (stale)")
            .isEmpty()

        assertThat(combined.findings.map(::describe))
            .describedAs("segregation findings over ${routes.size} routes")
            .isEmpty()
        // The build's own report (review item 10) names no value of tenant B either. Both files
        // must exist (an empty directory is no pass), and neither may hold a UUID at all: a route
        // or probe names no identifier, so a UUID in the report is a leak of some kind.
        val reports = REPORT_FILES.map { REPORT_DIR.resolve(it) }
        reports.forEach { report ->
            assertThat(report).describedAs("the build's report ${report.fileName}").exists()
            val text = Files.readString(report)
            assertNoTenantBValue(text)
            assertThat(UUID_PATTERN.containsMatchIn(text))
                .describedAs("the build's report ${report.fileName} holds a UUID")
                .isFalse()
        }
    }

    /**
     * Fails when [text] holds an id, the marker or the organisation code of tenant B (review item
     * 10): the report is kept by CI, so it holds the route, the probe and the outcome only.
     */
    private fun assertNoTenantBValue(text: String) {
        val lower = text.lowercase()
        val forbidden =
            (tenants.b.allIds.map { it.toString() } + tenants.b.marker + listOfNotNull(tenantCode))
                .map { it.lowercase() }
        forbidden.forEach { value ->
            assertThat(lower).describedAs("the report holds a tenant B value").doesNotContain(value)
        }
    }

    private fun describe(finding: Finding): String =
        listOfNotNull(finding.type.name, finding.route, finding.probe, finding.detail)
            .joinToString(" ")

    private fun flywayVersion(): String =
        database.ownerDsl
            .fetchOne(
                "select version from public.flyway_schema_history " +
                    "where success order by installed_rank desc limit 1",
            )?.get(0)
            ?.toString()
            ?: "unknown"

    /** Runs [routes] and puts B's head-office name back, whatever the run did. */
    private fun runRestoringBranchOfB(routes: List<RouteInfo>): SegregationRun {
        val branch = tenants.b.id(ResourceKind.BRANCH)
        val name =
            checkNotNull(
                database.ownerDsl
                    .select(BRANCH.BRANCH_NAME)
                    .from(BRANCH)
                    .where(BRANCH.ID.eq(branch))
                    .fetchOne(BRANCH.BRANCH_NAME),
            )
        try {
            return engine.run(routes)
        } finally {
            database.ownerDsl
                .update(BRANCH)
                .set(BRANCH.BRANCH_NAME, name)
                .where(BRANCH.ID.eq(branch))
                .execute()
        }
    }

    private fun plantedRoutes(): List<RouteInfo> =
        SegregationRouteInventory.collect(handlerMapping) {
            it.packageName.endsWith(".segregation.planted")
        }

    private fun exportRoute(): RouteInfo =
        SegregationRouteInventory
            .collect(handlerMapping) {
                SegregationRouteInventory.production(it) && it.simpleName == "AuditEventController"
            }.single {
                it.method == HttpMethod.GET && it.pattern.endsWith("/tenant/audit-events/export")
            }

    private fun tokenB() = tenants.tokenOf(tenants.b, tenantScopeCodes())

    /** The permission codes an administrator holds: every `ACTIVE` `TENANT`-scope code. */
    private fun tenantScopeCodes(): Set<String> =
        database.ownerDsl
            .select(PERMISSION.PERMISSION_CODE)
            .from(PERMISSION)
            .where(PERMISSION.GRANT_SCOPE.eq("TENANT"))
            .and(PERMISSION.STATUS.eq("ACTIVE"))
            .fetchSet(PERMISSION.PERMISSION_CODE)
            .filterNotNull()
            .toSet()

    private fun reportMeta(flywayVersion: String = "test") =
        ReportMeta(
            generatedAt = Instant.now(),
            commit = GitState.commit(),
            dirty = GitState.dirty(),
            flywayVersion = flywayVersion,
        )

    /** The text of both report files written to [dir]. */
    private fun reportText(dir: Path): String =
        listOf("segregation-report.json", "segregation-report.md")
            .joinToString("\n") { Files.readString(dir.resolve(it)) }

    private fun keyOf(
        routes: List<RouteInfo>,
        method: HttpMethod,
        suffix: String,
    ): String =
        routes
            .single { it.method == method && it.pattern.endsWith(suffix) }
            .key

    private fun triplesOf(findings: List<Finding>): List<Triple<FindingType, String?, String>> =
        findings.map { Triple(it.type, it.route, it.detail) }

    private companion object {
        const val PLANTED_BRANCH = "/segregation-probe/branches/{branch_id}"
        const val PLANTED_LIST = "/segregation-probe/branches"
        const val PLANTED_RENAME = "/segregation-probe/branches/{branch_id}/rename"
        const val PLANTED_DETAIL = "/segregation-probe/branches/{branch_id}/detail"
        const val PLANTED_SEARCH = "/segregation-probe/branches/search"
        const val PLANTED_BOOM = "/segregation-probe/branches/{branch_id}/boom"
        const val PLANTED_ASSIGNMENTS = "/segregation-probe/branch-assignments"
        const val PLANTED_TOTAL = 13
        val REPORT_DIR: Path = Paths.get("build", "reports", "tenant-segregation")
        val REPORT_FILES = listOf("segregation-report.json", "segregation-report.md")
        val UUID_PATTERN =
            Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    }
}
