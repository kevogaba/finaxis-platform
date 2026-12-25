package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.API_IDEMPOTENCY_RECORD
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.application.checkoff.CheckOffMembers
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Full-stack proof of a draft member's employments and of the check-off read port (#540, ADR 0062
 * P15): payroll numbers are encrypted, periods do not overlap and an inactive employer takes no
 * new employment.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberEmploymentApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
        private val checkOff: CheckOffMembers,
    ) : EmployerApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Test
        fun `payroll numbers are encrypted, masked from others and never recorded`() {
            val tenant = registry()
            val employer = approved(tenant, "E-1", "Mlima", "CO-1")
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())

            val body = employments(0, employment(employer, "pay 0012345", "01-01-2020"))
            val written = replace(tenant.maker, id, body).expect(200)
            assertEquals(setOf("id", "status", "row_version"), written.fields())

            val row = rows(id).single()
            assertTrue(row.payrollNumberEnc!!.startsWith(TenantCiphertext.PREFIX))
            assertEquals(32, row.payrollBlindIndex!!.size)

            val own = readEmployments(tenant.maker, id).expect(200)
            assertEquals("PAY0012345", own.required("employments").get(0).text("payroll_number"))
            val other = readEmployments(tenant.checker, id).expect(200)
            assertTrue(other.required("masked").asBoolean())
            assertEquals("******2345", other.required("employments").get(0).text("payroll_number"))
            listOf(own, other).forEach {
                val shown = it.required("employments").get(0)
                assertEquals("E-1", shown.text("employer_code"))
                assertEquals("Mlima", shown.text("employer_name"))
            }

            val records =
                listOf(
                    dsl
                        .selectFrom(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                        .fetch()
                        .formatJSON(),
                    dsl
                        .selectFrom(CONFIGURATION_CHANGE)
                        .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(tenant.id))
                        .fetch()
                        .formatJSON(),
                    dsl
                        .selectFrom(API_IDEMPOTENCY_RECORD)
                        .where(API_IDEMPOTENCY_RECORD.SCOPE_ORGANISATION_ID.eq(tenant.id))
                        .fetch()
                        .formatJSON(),
                )
            records.forEach { assertFalse(it.contains("0012345")) }
        }

        @Test
        fun `periods of one employer do not overlap and several employments are kept`() {
            val tenant = registry()
            val first = approved(tenant, "E-1", "Mlima", "CO-1")
            val second = approved(tenant, "E-2", "Pwani", "CO-1")
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())

            val overlapping =
                employments(
                    0,
                    employment(first, null, "31-12-2021"),
                    employment(first, null, "01-01-2020", "31-12-2021"),
                )
            val refused = replace(tenant.maker, id, overlapping).expect(422)
            assertEquals("member.employment_periods_overlap", refused.text("code"))
            assertEquals("employments[0]", refused.required("violations").get(0).text("field"))
            assertEquals(
                "member.employment_period_invalid",
                replace(
                    tenant.maker,
                    id,
                    employments(0, employment(first, null, "02-01-2020", "01-01-2020")),
                ).expect(422).text("code"),
            )
            replace(
                tenant.maker,
                id,
                employments(
                    0,
                    employment(first, "A1", "01-01-2020", "31-12-2021"),
                    employment(first, "A1", "01-01-2022"),
                    employment(second, "B7", "01-01-2022"),
                ),
            ).expect(200)
            val before = rows(id).map { it.id }
            assertEquals(3, before.size)

            // An unchanged employment keeps its row; a removed one is ended, not deleted.
            replace(
                tenant.maker,
                id,
                employments(1, employment(first, "A1", "01-01-2022")),
            ).expect(200)
            val after = rows(id)
            assertEquals(3, after.size)
            assertEquals(1, after.count { it.endedAt == null })
        }

        @Test
        fun `an inactive or unapproved employer takes no new employment and keeps old ones`() {
            val tenant = registry()
            val employer = approved(tenant, "E-1", "Mlima", "CO-1")
            val pending = create(tenant.maker, "E-2", "Pwani", null).expect(201).id()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            val old = employment(employer, "A1", "01-01-2020")
            replace(tenant.maker, id, employments(0, old)).expect(200)
            status(tenant.maker, employer, "deactivate", 1).expect(200)
            decide(tenant.checker, employer, "approve", 2).expect(200)

            listOf(pending, uuidV7()).forEach {
                assertEquals(
                    "member.employment_employer_unavailable",
                    replace(
                        tenant.maker,
                        id,
                        employments(1, old, employment(it, null, "01-01-2023")),
                    ).expect(422)
                        .text("code"),
                )
            }
            assertEquals(
                "employments[1]",
                replace(
                    tenant.maker,
                    id,
                    employments(1, old, employment(pending, null, "01-01-2023")),
                ).expect(422)
                    .required("violations")
                    .get(0)
                    .text("field"),
            )
            val other = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            assertEquals(
                "member.employment_employer_unavailable",
                replace(tenant.maker, other, employments(0, old)).expect(422).text("code"),
            )
            // The old one is kept, and may be closed but not reopened.
            replace(tenant.maker, id, employments(1, old)).expect(200)
            replace(
                tenant.maker,
                id,
                employments(2, employment(employer, "A1", "01-01-2020", "31-12-2023")),
            ).expect(200)
            assertEquals(
                "member.employment_employer_unavailable",
                replace(tenant.maker, id, employments(3, old)).expect(422).text("code"),
            )
        }

        @Test
        fun `a payroll number is unique per employer among open employments`() {
            val tenant = registry()
            val employer = approved(tenant, "E-1", "Mlima", "CO-1")
            val first = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            val second = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            replace(tenant.maker, first, employments(0, employment(employer, "A1", "01-01-2020")))
                .expect(200)

            val refused =
                replace(
                    tenant.maker,
                    second,
                    employments(0, employment(employer, "a 1", "01-01-2021")),
                ).expect(409)
            assertEquals("member.payroll_number_duplicate", refused.text("code"))
            assertEquals(
                "employments[0]",
                refused.required("violations").get(0).text("field"),
            )
            assertFalse(refused.toString().contains(first.toString()))
            assertTrue(
                audits(tenant.id).any {
                    it.first == "member.employments_replace" && it.second == "DENIED"
                },
            )
        }

        @Test
        fun `only the draft's author replaces employments`() {
            val tenant = registry()
            val employer = approved(tenant, "E-1", "Mlima", "CO-1")
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            val body = employments(0, employment(employer, "A1", "01-01-2020"))

            assertEquals(
                "member.not_author",
                replace(tenant.checker, id, body).expect(403).text("code"),
            )
            assertEquals(
                "member.stale",
                replace(tenant.maker, id, employments(4)).expect(409).text("code"),
            )
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "WITHDRAWN")
                .where(MEMBER.ID.eq(id))
                .execute()
            assertEquals(
                "member.not_draft",
                replace(tenant.maker, id, body).expect(409).text("code"),
            )
        }

        @Test
        fun `the check-off port returns admitted members by employer and by code`() {
            val tenant = registry()
            val first = approved(tenant, "E-1", "Mlima", "CO-1")
            val second = approved(tenant, "E-2", "Pwani", "CO-1")
            val one = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            val two = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            replace(tenant.maker, one, employments(0, employment(first, "A1", "01-01-2020")))
                .expect(200)
            replace(
                tenant.maker,
                two,
                employments(0, employment(second, "A2", "01-01-2020", "31-12-2024")),
            ).expect(200)
            val today = LocalDate.of(2024, 6, 1)
            // Drafts are not members yet.
            assertEquals(emptyList(), checkOff.byCheckOffCode(tenant.id, "CO-1", today, null, 10))

            listOf(one, two).forEachIndexed { index, id -> admit(id, "M-$index") }
            val both = listOf(one, two).sorted()
            assertEquals(both, checkOff.byCheckOffCode(tenant.id, "CO-1", today, null, 10))
            assertEquals(
                both.drop(1),
                checkOff.byCheckOffCode(tenant.id, "CO-1", today, both[0], 10),
            )
            assertEquals(listOf(one), checkOff.byEmployer(tenant.id, first, today, null, 10))
            assertEquals(
                listOf(one),
                checkOff.byCheckOffCode(tenant.id, "CO-1", LocalDate.of(2025, 1, 1), null, 10),
            )
            assertEquals(
                emptyList(),
                checkOff.byEmployer(registry().id, first, today, null, 10),
            )
        }

        @Test
        fun `a fixed-term employment holds its payroll number until it ends`() {
            val tenant = registry()
            val employer = approved(tenant, "E-1", "Mlima", "CO-1")
            val first = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            val second = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            replace(
                tenant.maker,
                first,
                employments(0, employment(employer, "A1", "01-01-2020", "31-12-2099")),
            ).expect(200)

            assertEquals(
                "member.payroll_number_duplicate",
                replace(
                    tenant.maker,
                    second,
                    employments(0, employment(employer, "A1", "31-12-2099")),
                ).expect(409).text("code"),
            )
            replace(
                tenant.maker,
                second,
                employments(0, employment(employer, "A1", "01-01-2100")),
            ).expect(200)
        }

        @Test
        fun `another branch's holder neither reads nor replaces employments`() {
            val tenant = registry()
            val home = branch(tenant.id)
            val id = captureId(tenant.maker, Form(home).capture())
            val elsewhere = seedUser("employer-elsewhere")
            fixture.grantBranchPermissionsWithViews(
                tenant.id,
                branch(tenant.id),
                elsewhere,
                MemberPermissions.CAPTURE,
            )
            val principal = token(tenant.id, elsewhere)

            assertEquals(
                "forbidden",
                readEmployments(principal, id).expect(403).text("code"),
            )
            assertEquals(
                "forbidden",
                replace(principal, id, employments(0)).expect(403).text("code"),
            )
        }

        @Test
        fun `a null employment is refused`() {
            val tenant = registry()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())

            replace(tenant.maker, id, """{"row_version": 0, "employments": [null]}""").expect(400)
        }
    }
