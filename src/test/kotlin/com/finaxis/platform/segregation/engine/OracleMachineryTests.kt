package com.finaxis.platform.segregation.engine

import com.finaxis.platform.common.web.api.ApiJsonCodec
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/**
 * Proves that each oracle of the segregation suite can fail (#514, review item 3): the decisions
 * the probes make are pure functions over crafted answers, so they are tested without a Spring
 * context. A rule that could never report a finding would pass every route it judged.
 */
class OracleMachineryTests {
    private val sender =
        ProbeSender(MockMvcBuilders.standaloneSetup().build(), ApiJsonCodec().mapper)

    @Test
    fun `a 409 with an allow-listed reference code is exercised`() {
        val answer = problem(409, "accounting.branch_not_in_organisation")

        assertThat(sender.isNotExercised(answer)).isFalse()
        assertThat(sender.referenceLookupOf(answer))
            .isEqualTo("accounting.branch_not_in_organisation")
    }

    @Test
    fun `a 409 for a version in progress is not exercised`() {
        val answer = problem(409, "posting_rule_version_in_progress")

        assertThat(sender.isNotExercised(answer)).isTrue()
        assertThat(sender.isReferenceLookup(answer)).isFalse()
    }

    @Test
    fun `a 422 with no problem code is not exercised`() {
        val answer = Exchange(422, JSON, emptyMap(), "{}")

        assertThat(sender.isNotExercised(answer)).isTrue()
    }

    @Test
    fun `a 422 invalid_operation with a listed reference detail is exercised`() {
        val answer = problem(422, "invalid_operation", BRANCH_REFERENCE_DETAIL)

        assertThat(sender.isNotExercised(answer)).isFalse()
        assertThat(sender.referenceLookupOf(answer))
            .isEqualTo("invalid_operation: $BRANCH_REFERENCE_DETAIL")
    }

    @Test
    fun `a 422 invalid_operation with any other detail is not exercised`() {
        val answer = problem(422, "invalid_operation", "A membership may not change its branch.")

        assertThat(sender.isNotExercised(answer)).isTrue()
    }

    @Test
    fun `the account-does-not-exist detail is the one account_not_postable lookup`() {
        val lookup = problem(422, "accounting.account_not_postable", ACCOUNT_DOES_NOT_EXIST)
        val stateRefusal =
            problem(
                422,
                "accounting.account_not_postable",
                "Account 5010 does not accept manual entries.",
            )

        assertThat(sender.isNotExercised(lookup)).isFalse()
        assertThat(sender.isNotExercised(stateRefusal)).isTrue()
    }

    @Test
    fun `a 400 validation refusal and a 405 are not exercised, a 404 is never`() {
        assertThat(sender.isNotExercised(problem(400, "validation_failed"))).isTrue()
        assertThat(sender.isNotExercised(Exchange(405, JSON, emptyMap(), ""))).isTrue()
        assertThat(sender.isNotExercised(problem(404, "gl_account_invalid_parent"))).isFalse()
    }

    @Test
    fun `a 403 forbidden is not exercised, and any other 403 code proves the gate`() {
        assertThat(sender.isNotExercised(problem(403, "forbidden"))).isTrue()
        assertThat(sender.isNotExercised(problem(403, "something_else"))).isFalse()
    }

    @Test
    fun `a 403 forbidden from the platform gate refuses identically`() {
        val verdict =
            PlatformRouteProbe.verdictOf(ROUTE, listed = false, status = 403, code = "forbidden")

        assertThat(verdict.outcome).isEqualTo(ProbeOutcome.REFUSED_IDENTICALLY)
        assertThat(verdict.findings).isEmpty()
    }

    @Test
    fun `a 403 platform_context_required is accepted as the context gate`() {
        val verdict =
            PlatformRouteProbe.verdictOf(
                ROUTE,
                listed = false,
                status = 403,
                code = "platform_context_required",
            )

        assertThat(verdict.outcome).isEqualTo(ProbeOutcome.REFUSED_IDENTICALLY)
        assertThat(verdict.findings).isEmpty()
    }

    @Test
    fun `a 403 on a route listed as validation-refused is a stale entry`() {
        val verdict =
            PlatformRouteProbe.verdictOf(ROUTE, listed = true, status = 403, code = "forbidden")

        assertThat(verdict.outcome).isEqualTo(ProbeOutcome.REFUSED_IDENTICALLY)
        assertThat(verdict.findings.map { it.type })
            .containsExactly(FindingType.PLATFORM_REFUSAL_STALE)
    }

    @Test
    fun `a 400 on a listed route is gate-not-proven and no finding`() {
        val verdict = PlatformRouteProbe.verdictOf(ROUTE, listed = true, status = 400, code = null)

        assertThat(verdict.outcome).isEqualTo(ProbeOutcome.GATE_NOT_PROVEN)
        assertThat(verdict.findings).isEmpty()
    }

    @Test
    fun `a 400 on an unlisted route is a platform gate unproven finding`() {
        val verdict =
            PlatformRouteProbe.verdictOf(
                ROUTE,
                listed = false,
                status = 400,
                code = "validation_failed",
            )

        assertThat(verdict.outcome).isEqualTo(ProbeOutcome.FAILED)
        assertThat(verdict.findings.map { it.type })
            .containsExactly(FindingType.PLATFORM_GATE_UNPROVEN)
    }

    @Test
    fun `a 2xx or any other answer from a platform route is a route reached finding`() {
        val ok = PlatformRouteProbe.verdictOf(ROUTE, listed = false, status = 200, code = null)
        val missing = PlatformRouteProbe.verdictOf(ROUTE, listed = false, status = 404, code = "x")

        assertThat(ok.outcome).isEqualTo(ProbeOutcome.FAILED)
        assertThat(ok.findings.map { it.type }).containsExactly(FindingType.PLATFORM_ROUTE_REACHED)
        assertThat(missing.findings.map { it.type })
            .containsExactly(FindingType.PLATFORM_ROUTE_REACHED)
    }

    @Test
    fun `an unexercised route that is not listed is reported`() {
        val findings =
            NotExercisedRule.findings(
                ROUTE,
                listed = false,
                probes = listOf(probe(ProbeOutcome.NOT_EXERCISED)),
            )

        assertThat(findings.map { it.type }).containsExactly(FindingType.NOT_EXERCISED_UNLISTED)
    }

    @Test
    fun `a listed route whose probes are all exercised is stale`() {
        val findings =
            NotExercisedRule.findings(
                ROUTE,
                listed = true,
                probes = listOf(probe(ProbeOutcome.REFUSED_IDENTICALLY)),
            )

        assertThat(findings.map { it.type }).containsExactly(FindingType.NOT_EXERCISED_STALE)
    }

    @Test
    fun `a listed unexercised route and an exercised unlisted route are both clean`() {
        assertThat(
            NotExercisedRule.findings(
                ROUTE,
                listed = true,
                probes = listOf(probe(ProbeOutcome.NOT_EXERCISED)),
            ),
        ).isEmpty()
        assertThat(
            NotExercisedRule.findings(
                ROUTE,
                listed = false,
                probes = listOf(probe(ProbeOutcome.REFUSED_IDENTICALLY)),
            ),
        ).isEmpty()
    }

    @Test
    fun `a positive control that is not 2xx is a finding`() {
        val findings =
            PositiveControlRule.findings(
                ROUTE,
                status = 409,
                code = "x",
                showsData = true,
            )

        assertThat(findings.map { it.type }).containsExactly(FindingType.POSITIVE_CONTROL_FAILED)
    }

    @Test
    fun `a 2xx positive control that shows none of B's data is a finding`() {
        val findings =
            PositiveControlRule.findings(
                ROUTE,
                status = 200,
                code = null,
                showsData = false,
            )

        assertThat(findings.map { it.type }).containsExactly(FindingType.POSITIVE_CONTROL_FAILED)
    }

    @Test
    fun `a 2xx positive control that shows B's data is clean`() {
        assertThat(PositiveControlRule.findings(ROUTE, status = 200, code = null, showsData = true))
            .isEmpty()
    }

    @Test
    fun `an unfiltered collection probe answered 4xx with no finding is not exercised`() {
        for (status in listOf(400, 403, 422)) {
            assertThat(CollectionRule.outcome(emptyList(), status, unfiltered = true))
                .isEqualTo(ProbeOutcome.NOT_EXERCISED)
        }
    }

    @Test
    fun `an unfiltered collection probe answered 2xx that names B is a foreign-data finding`() {
        val leak = Finding(FindingType.FOREIGN_DATA, ROUTE, "own ids, unfiltered", "names B")

        assertThat(CollectionRule.outcome(listOf(leak), 200, unfiltered = true))
            .isEqualTo(ProbeOutcome.FAILED)
    }

    @Test
    fun `a filtered collection probe answered 4xx still refuses identically`() {
        assertThat(CollectionRule.outcome(emptyList(), 422, unfiltered = false))
            .isEqualTo(ProbeOutcome.REFUSED_IDENTICALLY)
        assertThat(CollectionRule.outcome(emptyList(), 200, unfiltered = false))
            .isEqualTo(ProbeOutcome.NO_FOREIGN_DATA)
    }

    private fun problem(
        status: Int,
        code: String,
        detail: String = "",
    ): Exchange =
        Exchange(
            status,
            JSON,
            emptyMap(),
            """{"status":$status,"code":"$code","detail":"$detail"}""",
        )

    private fun probe(outcome: ProbeOutcome): ProbeResult =
        ProbeResult(ROUTE, ProbeKind.PATH, "{id}", 409, outcome)

    private companion object {
        const val ROUTE = "POST /api/{version}/example"
        const val JSON = "application/json"
        const val BRANCH_REFERENCE_DETAIL =
            "A branch in the request was not found or is not active in the organisation."
        const val ACCOUNT_DOES_NOT_EXIST =
            "A line names a general-ledger account that does not exist."
    }
}
