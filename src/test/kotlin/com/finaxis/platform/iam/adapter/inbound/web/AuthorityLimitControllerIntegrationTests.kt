package com.finaxis.platform.iam.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ManualJournalFixture
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiDateFormats
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.authority.AuthorityLimitErrors
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.iam.domain.AuthorityLimitAuditActions
import com.finaxis.platform.iam.domain.AuthorityLimitPermissions
import com.finaxis.platform.iam.support.AuthorityLimitRows
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.AUTHORITY_LIMIT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/tenant/authority-limits` (#508, Task 9): a proposer proposes, a
 * second person approves, rejects or the proposer withdraws, the lists and details answer over
 * HTTP, the second-person and self rules answer 403 and are audited `DENIED`, and a manual journal
 * approval over the approver's limit is refused and, once a successor limit is raised, succeeds on
 * a retry with the same `Idempotency-Key` (a refusal commits no idempotency record).
 *
 * Every tenant is fresh and every assertion filters by the test's own organisation. Labels carry
 * the reserved prefix `AL-API`; amounts are in `KES`, the tenant's functional currency.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LargeClass", "TooManyFunctions")
class AuthorityLimitControllerIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    private val apiJsonCodec: ApiJsonCodec,
    manual: ManualJournalService,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val rows = AuthorityLimitRows(dsl)
    private val manualFx = ManualJournalFixture(dsl, manual, fixture, JournalSchemaFixture(dsl))

    @Test
    fun `AL-API propose, approve, read and list a limit over the API`() {
        val tenant = tenant("propose")
        val proposer = seedUser(tenant, PROPOSE)
        val approver = seedUser(tenant, APPROVE)
        val subject = seedUser(tenant, JOURNAL_VIEW)
        val from = businessDate(tenant)

        val proposed =
            propose(
                token(tenant, proposer, PROPOSE, VIEW),
                body(from, subjectType = "USER", userId = subject, maxAmount = "250000.5"),
            ).expect(201)
        assertEquals("PENDING", proposed.text("status"))
        assertEquals("USER", proposed.text("subject_type"))
        assertEquals(subject.toString(), proposed.text("user_id"))
        assertEquals("JOURNAL_APPROVE", proposed.text("operation_class"))
        assertEquals("KES", proposed.text("currency_code"))
        assertEquals("250000.500000", proposed.text("max_amount"))
        assertEquals(dd(from), proposed.text("effective_from"))
        assertEquals(proposer.toString(), proposed.text("proposed_by"))
        val id = proposed.text("id")

        val approved = act(token(tenant, approver, APPROVE, VIEW), id, "approve").expect(200)
        assertEquals("APPROVED", approved.text("status"))
        assertEquals(approver.toString(), approved.text("decided_by"))

        val listed =
            read("?subject_type=USER&status=APPROVED", token(tenant, approver, VIEW)).expect(200)
        assertEquals(listOf(id), listed.ids())
        assertEquals(1, listed.path("page").path("total_items").asLong())
        val detail = read("/$id", token(tenant, approver, VIEW)).expect(200)
        assertEquals("APPROVED", detail.text("status"))
        assertEquals("250000.500000", detail.text("max_amount"))
    }

    @Test
    fun `AL-API the proposer approving their own limit is a 403 and audited DENIED`() {
        val tenant = tenant("self")
        val maker = seedUser(tenant, PROPOSE, APPROVE)
        val makerToken = token(tenant, maker, PROPOSE, APPROVE, VIEW)
        val other = seedUser(tenant, JOURNAL_VIEW)
        val id =
            propose(
                makerToken,
                body(businessDate(tenant), userId = other),
            ).expect(201).text("id")

        val refused = act(makerToken, id, "approve").expect(403)
        assertEquals(AuthorityLimitErrors.SELF_DECISION, refused.text("code"))
        assertEquals(
            1,
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(tenant)
                    .and(AUDIT_EVENT.ACTION.eq(AuthorityLimitAuditActions.APPROVE))
                    .and(AUDIT_EVENT.ENTITY_ID.eq(UUID.fromString(id)))
                    .and(AUDIT_EVENT.OUTCOME.eq("DENIED")),
            ),
        )
    }

    @Test
    fun `AL-API a body amount with seven decimals is refused as a validation failure`() {
        val tenant = tenant("amount")
        val maker = seedUser(tenant, PROPOSE)

        val refused =
            propose(
                token(tenant, maker, PROPOSE, VIEW),
                body(
                    businessDate(tenant),
                    userId = seedUser(tenant, JOURNAL_VIEW),
                    maxAmount = "1.0000001",
                ),
            ).expect(400)

        assertEquals("validation_failed", refused.text("code"))
        assertEquals(0, count(tenant))
    }

    @Test
    fun `AL-API a caller without the view gets a named 403 on the list and the detail`() {
        val tenant = tenant("no-view")
        val reader = seedUser(tenant, JOURNAL_VIEW)
        val readerToken = token(tenant, reader, VIEW)

        val list = read("", readerToken).expect(403)
        assertEquals("Missing permission: authority_limit.view.", list.text("detail"))
        val detail = read("/${uuidV7()}", readerToken).expect(403)
        assertEquals("Missing permission: authority_limit.view.", detail.text("detail"))
    }

    @Test
    fun `AL-API a caller without the propose grant gets a named 403 on propose`() {
        val tenant = tenant("no-propose")
        val viewer = seedUser(tenant, JOURNAL_VIEW)

        val denied =
            propose(token(tenant, viewer, PROPOSE, VIEW), body(businessDate(tenant))).expect(403)

        assertEquals("Missing permission: authority_limit.propose.", denied.text("detail"))
        assertEquals(0, count(tenant))
    }

    @Test
    fun `AL-API a request without a bearer token is a 401`() {
        val result = mockMvc.get(LIMITS).andReturn()

        assertEquals(401, result.response.status)
    }

    @Test
    fun `AL-API the list is bounded and refuses an out-of-range page or size`() {
        val tenant = tenant("paging")
        val maker = seedUser(tenant, PROPOSE)
        val makerToken = token(tenant, maker, PROPOSE, VIEW)
        val from = businessDate(tenant)
        propose(
            makerToken,
            body(from, subjectType = "USER", userId = seedUser(tenant, JOURNAL_VIEW)),
        ).expect(201)
        propose(
            makerToken,
            body(from, subjectType = "USER", userId = seedUser(tenant, JOURNAL_VIEW)),
        ).expect(201)

        assertEquals(400, read("?size=0", makerToken).andReturn().response.status)
        assertEquals(400, read("?size=101", makerToken).andReturn().response.status)
        assertEquals(400, read("?page=-1", makerToken).andReturn().response.status)
        val firstPage = read("?size=1", makerToken).expect(200)
        assertEquals(1, firstPage.path("items").size())
        assertEquals(2, firstPage.path("page").path("total_items").asLong())
        assertTrue(firstPage.path("page").path("has_next").asBoolean())
    }

    @Test
    fun `AL-API an unknown limit and another tenant's limit are 404 to a tenant-wide holder`() {
        val owner = tenant("owner")
        val maker = seedUser(owner, PROPOSE)
        val id =
            propose(
                token(owner, maker, PROPOSE, VIEW),
                body(businessDate(owner), userId = seedUser(owner, JOURNAL_VIEW)),
            ).expect(201)
                .text("id")

        val other = tenant("other")
        val reader = seedUser(other, VIEW, APPROVE)
        val readerToken = token(other, reader, VIEW, APPROVE)

        read("/$id", readerToken).expect(404)
        act(readerToken, id, "approve").expect(404)
        read("/${uuidV7()}", readerToken).expect(404)
    }

    @Test
    fun `AL-API a proposal the rules refuse is a 422 that names no amount or date`() {
        val tenant = tenant("refusals")
        val maker = seedUser(tenant, PROPOSE)
        val makerToken = token(tenant, maker, PROPOSE, VIEW)
        val from = businessDate(tenant)
        val user = seedUser(tenant, JOURNAL_VIEW)
        val role = roleOf(tenant, user)

        propose(
            makerToken,
            body(from, userId = user, currency = "TZS"),
        ).expect(
            422,
        ).assertRefusedWithoutValues("iam.authority_limit_currency_not_functional", from)
        propose(makerToken, body(from, userId = user, roleId = role))
            .expect(422)
            .assertRefusedWithoutValues("iam.authority_limit_subject_invalid", from)
        propose(makerToken, body(from.minusDays(1), userId = user))
            .expect(422)
            .assertRefusedWithoutValues("iam.authority_limit_effective_from_past", from)
        propose(makerToken, body(from, userId = user, to = dd(from.minusDays(1))))
            .expect(422)
            .assertRefusedWithoutValues("iam.authority_limit_window_invalid", from)
        propose(makerToken, body(from, userId = user, fromText = "01-01-+10000"))
            .expect(422)
            .assertRefusedWithoutValues("iam.authority_limit_window_invalid", from)
        propose(makerToken, body(from, userId = user, to = "01-01-+10000"))
            .expect(422)
            .assertRefusedWithoutValues("iam.authority_limit_window_invalid", from)
        assertEquals(0, count(tenant))
    }

    @Test
    fun `AL-API an unknown filter value on the list is a 400`() {
        val tenant = tenant("bad-filter")
        val reader = viewer(tenant)

        for (filter in listOf("subject_type=BOGUS", "operation_class=BOGUS", "status=BOGUS")) {
            assertEquals(400, read("?$filter", reader).andReturn().response.status, filter)
        }
    }

    @Test
    fun `AL-API the list filters by role, user, operation class and their combination`() {
        val tenant = tenant("filters")
        val maker = seedUser(tenant, PROPOSE)
        val makerToken = token(tenant, maker, PROPOSE, VIEW)
        val from = businessDate(tenant)
        val userOne = seedUser(tenant, JOURNAL_VIEW)
        val userTwo = seedUser(tenant, JOURNAL_VIEW)
        val roleHolder = seedUser(tenant, JOURNAL_VIEW)
        val role = roleOf(tenant, roleHolder)
        val userApprove =
            propose(makerToken, body(from, userId = userOne)).expect(201).text("id")
        val userReverse =
            propose(
                makerToken,
                body(from, userId = userTwo, operationClass = "JOURNAL_REVERSE"),
            ).expect(201).text("id")
        val roleApprove = propose(makerToken, body(from, roleId = role)).expect(201).text("id")
        val reader = token(tenant, maker, VIEW)

        assertEquals(listOf(roleApprove), read("?role_id=$role", reader).expect(200).ids())
        assertEquals(listOf(userApprove), read("?user_id=$userOne", reader).expect(200).ids())
        assertEquals(
            listOf(userReverse),
            read("?operation_class=JOURNAL_REVERSE", reader).expect(200).ids(),
        )
        assertEquals(
            listOf(roleApprove),
            read(
                "?subject_type=ROLE&role_id=$role&operation_class=JOURNAL_APPROVE",
                reader,
            ).expect(200).ids(),
        )
        assertEquals(
            listOf(userApprove),
            read("?subject_type=USER&operation_class=JOURNAL_APPROVE", reader).expect(200).ids(),
        )
    }

    @Test
    fun `AL-API a reject with a reason over 500 characters is a 422`() {
        val tenant = tenant("long-reason")
        val maker = seedUser(tenant, PROPOSE)
        val checker = seedUser(tenant, APPROVE)
        val id =
            propose(
                token(tenant, maker, PROPOSE, VIEW),
                body(businessDate(tenant), userId = seedUser(tenant, JOURNAL_VIEW)),
            ).expect(201).text("id")

        val refused =
            act(
                token(tenant, checker, APPROVE, VIEW),
                id,
                "reject",
                """{"reason":"${"x".repeat(501)}"}""",
            ).expect(422)

        assertEquals(AuthorityLimitErrors.REASON_TOO_LONG, refused.text("code"))
        assertEquals("PENDING", read("/$id", viewer(tenant)).expect(200).text("status"))
    }

    @Test
    fun `AL-API withdrawing or rejecting another tenant's limit is a 404`() {
        val owner = tenant("cross-owner")
        val maker = seedUser(owner, PROPOSE)
        val id =
            propose(
                token(owner, maker, PROPOSE, VIEW),
                body(businessDate(owner), userId = seedUser(owner, JOURNAL_VIEW)),
            ).expect(201).text("id")

        val other = tenant("cross-other")
        val actor = seedUser(other, PROPOSE, APPROVE, VIEW)
        val actorToken = token(other, actor, PROPOSE, APPROVE, VIEW)

        act(actorToken, id, "withdraw").expect(404)
        act(actorToken, id, "reject", """{"reason":"Not this tenant"}""").expect(404)
        assertEquals("PENDING", read("/$id", viewer(owner)).expect(200).text("status"))
    }

    @Test
    fun `AL-API a caller with no grant at all is refused on propose and on the reads`() {
        val tenant = tenant("no-grant")
        val nobody = rows.newUser()

        assertEquals(
            403,
            propose(token(tenant, nobody), body(businessDate(tenant)))
                .andReturn()
                .response
                .status,
        )
        assertEquals(0, count(tenant))
        val list = read("", token(tenant, nobody)).expect(403)
        assertEquals("Missing permission: authority_limit.view.", list.text("detail"))
    }

    @Test
    fun `AL-API a limit on the caller's own role needs user assign_self, a named 403`() {
        val tenant = tenant("self-role-denied")
        val maker = seedUser(tenant, PROPOSE)

        val refused =
            propose(
                token(tenant, maker, PROPOSE, VIEW),
                body(businessDate(tenant), roleId = roleOf(tenant, maker)),
            ).expect(403)

        assertEquals("Missing permission: $SELF_ASSIGN.", refused.text("detail"))
        assertEquals(0, count(tenant))
    }

    @Test
    fun `AL-API the same limit on the caller's own role is a 201 with user assign_self`() {
        val tenant = tenant("self-role-allowed")
        val maker = seedUser(tenant, PROPOSE, SELF_ASSIGN)

        val proposed =
            propose(
                token(tenant, maker, PROPOSE, SELF_ASSIGN, VIEW),
                body(businessDate(tenant), roleId = roleOf(tenant, maker)),
            ).expect(201)

        assertEquals("PENDING", proposed.text("status"))
        assertEquals(1, count(tenant))
    }

    @Test
    fun `AL-API a replayed proposal with the same Idempotency-Key is one row`() {
        val tenant = tenant("replay")
        val maker = seedUser(tenant, PROPOSE)
        val makerToken = token(tenant, maker, PROPOSE, VIEW)
        val key = uuidV7().toString()
        val user = seedUser(tenant, JOURNAL_VIEW)
        val payload = body(businessDate(tenant), userId = user)

        val first = propose(makerToken, payload, key).expect(201)
        val replay = propose(makerToken, payload, key).expect(201)

        assertEquals(first.text("id"), replay.text("id"))
        assertEquals(1, count(tenant))
    }

    @Test
    fun `AL-API a reject needs a reason, and only the proposer withdraws`() {
        val tenant = tenant("decide")
        val maker = seedUser(tenant, PROPOSE)
        val checker = seedUser(tenant, APPROVE)
        val stranger = seedUser(tenant, PROPOSE)
        val makerToken = token(tenant, maker, PROPOSE, VIEW)
        val from = businessDate(tenant)
        val rejectedId =
            propose(makerToken, body(from, userId = seedUser(tenant, JOURNAL_VIEW)))
                .expect(201)
                .text("id")
        val withdrawnId =
            propose(makerToken, body(from, userId = seedUser(tenant, JOURNAL_VIEW)))
                .expect(201)
                .text("id")

        val noReason =
            act(token(tenant, checker, APPROVE, VIEW), rejectedId, "reject", "{}").expect(422)
        assertEquals(AuthorityLimitErrors.REASON_REQUIRED, noReason.text("code"))

        val rejected =
            act(
                token(tenant, checker, APPROVE, VIEW),
                rejectedId,
                "reject",
                """{"reason":"Too high"}""",
            ).expect(200)
        assertEquals("REJECTED", rejected.text("status"))
        assertEquals("Too high", rejected.text("decision_reason"))

        val refused =
            act(token(tenant, stranger, PROPOSE, VIEW), withdrawnId, "withdraw").expect(403)
        assertEquals(AuthorityLimitErrors.NOT_PROPOSER, refused.text("code"))
        val withdrawn = act(makerToken, withdrawnId, "withdraw").expect(200)
        assertEquals("WITHDRAWN", withdrawn.text("status"))
    }

    @Test
    fun `AL-API a journal over its approver's limit is 403, then approved on the same key`() {
        val tenant =
            manualFx.provisionTenant("AL-API journal", maker = manualFx.newUser("AL-API maker"))
        val organisation = tenant.organisationId
        val checker = seedUser(organisation, JOURNAL_APPROVE)
        val proposer = seedUser(organisation, PROPOSE)
        val limitApprover = seedUser(organisation, APPROVE)
        val draft = manualFx.create(tenant, tenant.maker, "250.00")
        manualFx.submit(tenant, tenant.maker, draft.id)
        val checkerToken = journalToken(tenant, checker)
        val key = uuidV7().toString()

        val roleLimit =
            propose(
                token(organisation, proposer, PROPOSE, VIEW),
                body(
                    tenant.businessDate,
                    subjectType = "ROLE",
                    roleId = roleOf(organisation, checker),
                    operationClass = "JOURNAL_APPROVE",
                    maxAmount = "100",
                ),
            ).expect(201).text("id")
        act(token(organisation, limitApprover, APPROVE, VIEW), roleLimit, "approve").expect(200)

        val refused = approveJournal(checkerToken, draft.id, key).expect(403)
        assertEquals(PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED, refused.text("code"))
        assertEquals(ManualJournalStatus.PENDING_APPROVAL, statusOf(draft.id))

        val userLimit =
            propose(
                token(organisation, proposer, PROPOSE, VIEW),
                body(
                    tenant.businessDate,
                    subjectType = "USER",
                    userId = checker,
                    operationClass = "JOURNAL_APPROVE",
                    maxAmount = "300",
                ),
            ).expect(201).text("id")
        act(token(organisation, limitApprover, APPROVE, VIEW), userLimit, "approve").expect(200)

        approveJournal(checkerToken, draft.id, key).expect(200)
        assertEquals(ManualJournalStatus.POSTED, statusOf(draft.id))
        assertEquals(1, manualFx.journalCount(tenant))
    }

    /** A fresh ACTIVE tenant, administered by a fresh platform operator. */
    private fun tenant(label: String): UUID {
        val admin = fixture.createPlatformOperator("AL-API $label admin")
        return withRequestContext { fixture.createActiveOrganisation("AL-API $label", admin) }
    }

    /** A fresh user holding [codes] in [organisation], with the views they imply. */
    private fun seedUser(
        organisation: UUID,
        vararg codes: String,
    ): UUID {
        val user = rows.newUser()
        fixture.grantTenantPermissionsWithViews(organisation, user, *codes)
        return user
    }

    /** A token of a fresh user holding the view only, for the reads of [organisation]. */
    private fun viewer(organisation: UUID) = token(organisation, seedUser(organisation, VIEW), VIEW)

    private fun businessDate(organisation: UUID): LocalDate =
        requireNotNull(
            dsl
                .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                .from(BUSINESS_DATE)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisation))
                .fetchOne(BUSINESS_DATE.CURRENT_BUSINESS_DATE),
        )

    private fun roleOf(
        organisation: UUID,
        user: UUID,
    ): UUID =
        requireNotNull(
            dsl
                .select(USER_ROLE_ASSIGNMENT.ROLE_ID)
                .from(USER_ROLE_ASSIGNMENT)
                .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(organisation))
                .and(USER_ROLE_ASSIGNMENT.USER_ID.eq(user))
                .and(USER_ROLE_ASSIGNMENT.STATUS.eq("ACTIVE"))
                .fetchOne(USER_ROLE_ASSIGNMENT.ROLE_ID),
        ) { "the role of $user is missing" }

    private fun count(organisation: UUID): Int =
        dsl.fetchCount(AUTHORITY_LIMIT, AUTHORITY_LIMIT.ORGANISATION_ID.eq(organisation))

    private fun statusOf(journalId: UUID): ManualJournalStatus =
        ManualJournalStatus.valueOf(
            requireNotNull(
                dsl
                    .select(MANUAL_JOURNAL.STATUS)
                    .from(MANUAL_JOURNAL)
                    .where(MANUAL_JOURNAL.ID.eq(journalId))
                    .fetchOne(MANUAL_JOURNAL.STATUS),
            ),
        )

    /** A JSON body of a proposal; a null field is omitted, so a test can send an invalid one. */
    @Suppress("LongParameterList")
    private fun body(
        from: LocalDate,
        roleId: UUID? = null,
        userId: UUID? = null,
        subjectType: String? = if (roleId != null) "ROLE" else "USER",
        operationClass: String? = "JOURNAL_APPROVE",
        currency: String? = "KES",
        maxAmount: String? = "250.00",
        to: String? = null,
        fromText: String? = null,
    ): String =
        apiJsonCodec.mapper.writeValueAsString(
            mapOf(
                "subject_type" to subjectType,
                "role_id" to roleId?.toString(),
                "user_id" to userId?.toString(),
                "operation_class" to operationClass,
                "currency_code" to currency,
                "max_amount" to maxAmount,
                "effective_from" to (fromText ?: dd(from)),
                "effective_to" to to,
            ).filterValues { it != null },
        )

    private fun propose(
        token: AppPrincipalAuthenticationToken,
        body: String,
        key: String = uuidV7().toString(),
    ): ResultActionsDsl =
        mockMvc.post(LIMITS) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
            json(body)
            with(authentication(token))
        }

    private fun act(
        token: AppPrincipalAuthenticationToken,
        id: String,
        action: String,
        body: String? = null,
    ): ResultActionsDsl =
        mockMvc.post("$LIMITS/$id/$action") {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            if (body != null) json(body)
            with(authentication(token))
        }

    private fun approveJournal(
        token: AppPrincipalAuthenticationToken,
        journalId: UUID,
        key: String,
    ): ResultActionsDsl =
        mockMvc.post("${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$journalId/approve") {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
            json("""{"reason":"Reviewed"}""")
            with(authentication(token))
        }

    private fun read(
        pathAndQuery: String,
        token: AppPrincipalAuthenticationToken,
    ): ResultActionsDsl =
        mockMvc.get("$LIMITS$pathAndQuery") {
            with(authentication(token))
        }

    /** Asserts the status and reads the JSON body, so a failed status names itself. */
    private fun ResultActionsDsl.expect(code: Int): JsonNode {
        val result = andReturn()
        val body = result.response.contentAsString
        assertEquals(code, result.response.status, body)
        return apiJsonCodec.mapper.readTree(body)
    }

    private fun JsonNode.text(field: String): String = path(field).asString()

    /**
     * Asserts a 422 carries [code] and that its detail names neither the proposal's amount nor
     * any part of its start date, so a refusal of the rules echoes no value of the request.
     */
    private fun JsonNode.assertRefusedWithoutValues(
        code: String,
        from: LocalDate,
    ) {
        assertEquals(code, text("code"))
        val detail = text("detail")
        assertFalse(detail.contains("250"), detail)
        assertFalse(detail.contains(from.year.toString()), detail)
        assertFalse(detail.contains(dd(from)), detail)
    }

    private fun JsonNode.ids(): List<String> =
        path("items").let { items -> List(items.size()) { items[it].text("id") } }

    private fun MockHttpServletRequestDsl.json(body: String) {
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    /** A token for [userId] in [organisation]; the route's `@PreAuthorize` reads [permissions]. */
    private fun token(
        organisation: UUID,
        userId: UUID,
        vararg permissions: String,
    ) = principal(organisation, userId, null, permissions.toSet())

    /** A token for the approver of a journal, selected on the journal's own branch. */
    private fun journalToken(
        tenant: ManualJournalFixture.Tenant,
        userId: UUID,
    ) = principal(
        tenant.organisationId,
        userId,
        tenant.branchId,
        setOf(JOURNAL_APPROVE, JOURNAL_VIEW),
    )

    private fun principal(
        organisation: UUID,
        userId: UUID,
        branchId: UUID?,
        permissions: Set<String>,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = userId,
            keycloakSubject = "user-$userId",
            organisationId = organisation,
            membershipId = uuidV7(),
            branchId = branchId,
            email = "$userId@authority-limit-api.test",
            fullName = "Authority Limit API user",
            permissions = permissions,
        ),
    )

    private fun dd(date: LocalDate): String = date.format(ApiDateFormats.DATE)

    private companion object {
        const val VIEW = AuthorityLimitPermissions.VIEW
        const val PROPOSE = AuthorityLimitPermissions.PROPOSE
        const val APPROVE = AuthorityLimitPermissions.APPROVE
        const val SELF_ASSIGN = "user.assign_self"
        const val JOURNAL_VIEW = "journal.view"
        const val JOURNAL_APPROVE = "journal.approve"
        const val LIMITS = ApiPaths.AUTHORITY_LIMITS
    }
}
