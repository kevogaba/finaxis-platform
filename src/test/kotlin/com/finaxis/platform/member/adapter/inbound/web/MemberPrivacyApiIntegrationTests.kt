package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.MEMBER_CONSENT
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.ConsentChannel
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.MemberConsents
import com.finaxis.platform.member.application.privacy.DataSubjectReminder
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpHeaders
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Full-stack proof of the consent register and the data-subject requests (#542, ADR 0062 D14):
 * consent is appended and never changed, a withdrawal opens a case, late requests are listed and
 * an access request exports everything held of the member.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberPrivacyApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberPrivacyApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Autowired private lateinit var consents: MemberConsents

        @Autowired private lateinit var reminder: DataSubjectReminder

        @Test
        fun `consent is appended, no record means no, and a withdrawal opens a case`() {
            val tenant = tenant()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            val officer = officer(tenant.id)
            val marketing = ConsentPurpose.MARKETING

            assertFalse(consents.allows(tenant.id, id, marketing, ConsentChannel.SMS))
            consent(officer, id, "MARKETING", true).expect(201)
            assertTrue(consents.allows(tenant.id, id, marketing, ConsentChannel.SMS))
            consent(officer, id, "MARKETING", false, "SMS").expect(201)
            assertFalse(consents.allows(tenant.id, id, marketing, ConsentChannel.SMS))
            assertTrue(consents.allows(tenant.id, id, marketing, ConsentChannel.EMAIL))
            // A refusal of what was never granted opens no case.
            consent(officer, id, "CREDIT_BUREAU", false).expect(201)

            dsl.storeSetting(tenant.id, "member_consent_wording_marketing", "v2")
            val read = get(officer, "${ApiPaths.MEMBERS}/$id/consents").expect(200)
            val wordings = read.required("current_wordings")
            assertEquals(setOf("MARKETING"), wordings.fields())
            assertEquals("v2", wordings.text("MARKETING"))
            assertEquals(
                3,
                read
                    .required("history")
                    .required("page")
                    .required("total_items")
                    .asInt(),
            )
            assertEquals(3, read.required("current").size())
            val entry = read.required("history").required("items")[0]
            assertEquals("IN_PERSON", entry.text("method"))
            assertEquals("v1.2", entry.text("wording_version"))
            assertEquals(listOf(officer.userId()), entry.people())

            val cases = get(officer, ApiPaths.DATA_SUBJECT_REQUESTS).expect(200)
            assertEquals(1, cases.required("page").required("total_items").asInt())
            val case = cases.required("items")[0]
            assertEquals("CONSENT_WITHDRAWAL", case.text("kind"))
            assertEquals(listOf(officer.userId()), case.people())
            // No pack states a response period, so the case has no invented deadline.
            assertTrue(case.required("due_on").isNull)

            assertEquals(
                "member.consent_channel_not_allowed",
                consent(officer, id, "PROCESSING", true, "SMS").expect(422).text("code"),
            )
            // The member keeps their membership, and the history cannot be rewritten.
            assertEquals("DRAFT", member(id).status)
            assertFailsWith<DataAccessException> {
                dsl.update(MEMBER_CONSENT).set(MEMBER_CONSENT.GRANTED, true).execute()
            }
            consent(tenant.maker, id, "PROCESSING", true).expect(403)
        }

        @Test
        fun `a late request is listed, and an access request exports the member's data`() {
            val tenant = registry()
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            val group = registered(tenant, id)
            // Every entry's reason is exported, not the latest alone.
            reject(tenant.id, id, today(tenant.id).minusDays(2))
            reject(tenant.id, id, today(tenant.id).minusDays(1))
            val officer = officer(tenant.id)
            val today = today(tenant.id)

            assertEquals(
                "data_subject_request.due_date_required",
                open(officer, id, "ACCESS").expect(422).text("code"),
            )
            val late =
                open(officer, id, "ACCESS", today.minusDays(40), today.minusDays(10))
                    .expect(201)
                    .text("id")
            open(officer, id, "OBJECTION", today, today.plusDays(10)).expect(201)

            val overdue =
                get(officer, "${ApiPaths.DATA_SUBJECT_REQUESTS}?overdue=true").expect(200)
            assertEquals(1, overdue.required("page").required("total_items").asInt())
            assertEquals(late, overdue.required("items")[0].text("id"))
            assertEquals(NAME, overdue.required("items")[0].text("display_name"))
            assertNull(overdue.required("items")[0].nullable("member_number"))
            val route = ApiPaths.DATA_SUBJECT_REQUESTS
            assertEquals(2, get(officer, "$route?member_id=$id").expect(200).total())
            assertEquals(0, get(officer, "$route?member_id=$group").expect(200).total())
            // No pack states a period here, which is why a due date was asked for above.
            val period = get(officer, "$route/response-period").expect(200)
            assertNull(period.nullable("response_days"))
            get(tenant.maker, "$route/response-period").expect(403)
            assertTrue(overdue.required("items")[0].required("overdue").asBoolean())
            assertTrue(reminder.remind() >= 1)

            assertExport(officer, late, group)
            assertEquals(1, audits(tenant.id, "member.data_export"))

            post(officer, "$late/complete", """{"outcome_code":"FULFILLED"}""").expect(200)
            assertEquals(
                "data_subject_request.not_open",
                get(officer, "${ApiPaths.DATA_SUBJECT_REQUESTS}/$late/export")
                    .expect(409)
                    .text("code"),
            )
            assertEquals(
                "data_subject_request.not_open",
                post(officer, "$late/refuse", """{"reason":"Too late"}""")
                    .expect(409)
                    .text("code"),
            )
            assertEquals(
                0,
                get(officer, "${ApiPaths.DATA_SUBJECT_REQUESTS}?overdue=true")
                    .expect(200)
                    .required("page")
                    .required("total_items")
                    .asInt(),
            )
        }

        private fun JsonNode.total(): Int = required("page").required("total_items").asInt()

        /** Gives [id] a replaced number, a next of kin, a job and a group to sign for. */
        private fun registered(
            tenant: Registry,
            id: UUID,
        ): UUID {
            identify(tenant.maker, id).expect(200)
            relate(tenant.maker, id)
            identify(tenant.maker, id, 2, NEW_PHONE).expect(200)
            val employer = approved(tenant, "E-1", "Mlima", "CO-1")
            val job = employments(3, employment(employer, "PAY 77", "01-01-2020"))
            replace(tenant.maker, id, job).expect(200)
            val group = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            signs(tenant.id, group, id)
            return group
        }

        private fun assertExport(
            officer: AppPrincipalAuthenticationToken,
            late: String,
            group: UUID,
        ) {
            val exported = get(officer, "${ApiPaths.DATA_SUBJECT_REQUESTS}/$late/export")
            exported.andExpect {
                header {
                    string(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"data-export-$late.json\"",
                    )
                }
            }
            val export = exported.expect(200)
            assertEquals("Zawadi Neema Mollel", export.required("member").text("display_name"))
            // A late request reads as late here too, and one still in time does not.
            assertEquals(
                mapOf("ACCESS" to true, "OBJECTION" to false),
                export.required("requests").values().associate {
                    it.text("kind") to it.required("overdue").asBoolean()
                },
            )
            // Everything held: the replaced number too, marked with when it ended.
            val numbers = export.required("identifiers").values().toList()
            assertEquals(listOf(PHONE, NEW_PHONE), numbers.map { it.text("value") })
            assertFalse(numbers[0].required("ended_at").isNull)
            assertTrue(numbers[1].required("ended_at").isNull)
            assertEquals(
                listOf(REJECTION, REJECTION),
                export.required("status_history").values().map { it.text("reason") },
            )
            val employment = export.required("employments")[0]
            assertEquals("Mlima", employment.text("employer_name"))
            assertEquals("PAY77", employment.text("payroll_number"))
            assertEquals("$group", export.required("signatory_for")[0].text("member_id"))
            // Another person's contact is masked.
            assertEquals(
                "*********0222",
                export.required("related_parties")[0].text("contact"),
            )
            assertEquals(
                "31-01-1990",
                export.required("member").required("person").text("date_of_birth"),
            )
        }
    }
