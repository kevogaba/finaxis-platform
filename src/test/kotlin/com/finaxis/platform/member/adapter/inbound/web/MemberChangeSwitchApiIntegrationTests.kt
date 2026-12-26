package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.MockMvc
import kotlin.test.assertEquals

/**
 * The member-changes switch (ADR 0066, #550): what a proposer may do with it off, and that it
 * does not let them verify a number alone while the identity-verification switch is on.
 */
class MemberChangeSwitchApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberChangeApprovalTestSupport(
            mockMvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @Test
        fun `with the switch off the proposer approves and rejects, audited as their own`() {
            val case = proposerApproves()
            switchOff(case, CHANGES)
            val approved = propose(case, "preferred_language" to "sw")
            approveChange(case.maker, case, approved, 0).expect(200)
            val rejected = propose(case, "preferred_language" to "en")
            reject(case, rejected).expect(200)

            assertEquals("sw", member(case.member).preferredLanguage)
            listOf("member.change_approve", "member.change_reject").forEach {
                assertEquals(listOf("HIGH" to true), dsl.selfApprovals(case.tenant, it))
            }
        }

        @Test
        fun `with the switch off a proposer without the approve permission is still refused`() {
            val case = admittedMember()
            switchOff(case, CHANGES)
            val change = propose(case, "preferred_language" to "sw")

            approveChange(case.maker, case, change, 0).expect(403)
            reject(case, change).expect(403)
            assertEquals("PENDING", revisionStatus(change))
        }

        @Test
        fun `the identity switch alone does not let a proposer approve their own change`() {
            val case = proposerApproves()
            switchOff(case, IDENTITY)
            val change = propose(case, "preferred_language" to "sw")

            assertEquals(
                "member.change_checker_is_proposer",
                approveChange(case.maker, case, change, 0).expect(403).text("code"),
            )
        }

        @Test
        fun `a proposer approves no new number while the identity switch is on`() {
            val case = proposerApproves()
            switchOff(case, CHANGES)
            val (change, version) = newNationalId(case)

            val refusal = approveChange(case.maker, case, change, version, NEW_NUMBER)

            assertEquals("member.verifier_is_maker", refusal.expect(403).text("code"))
            assertEquals(1, denied(case, "member.change_approve"))
            assertEquals("PENDING", revisionStatus(change))
            assertEquals(emptyList(), dsl.selfApprovals(case.tenant, "member.identifier_verify"))
        }

        @Test
        fun `a proposer approves a new phone number, which no document proves`() {
            val case = proposerApproves()
            switchOff(case, CHANGES)
            val change =
                propose(
                    case,
                    "identifiers" to identifierList(OLD_ID, NEW_PHONE),
                    "documents" to true,
                )
            val signed = upload(case, change, "SIGNED_FORM", 0)

            approveChange(case.maker, case, change, signed.second, "PHONE" to NEW_PHONE)
                .expect(200)
        }

        @Test
        fun `with both switches off the number is still typed again and its file required`() {
            val case = proposerApproves()
            switchOff(case, CHANGES)
            switchOff(case, IDENTITY)
            val change =
                propose(
                    case,
                    "identifiers" to identifierList(NEW_ID, OLD_PHONE),
                    "documents" to true,
                )

            fun refused(vararg typed: Pair<String, String>) =
                approveChange(case.maker, case, change, 0, *typed).expect(422).text("code")

            assertEquals("member.confirmation_required", refused())
            assertEquals("member.document_required", refused(NEW_NUMBER))
            val scan = upload(case, change, "ID_SCAN", 0, currentDocument(case, "ID_SCAN"))
            approveChange(case.maker, case, change, scan.second, NEW_NUMBER).expect(200)

            listOf("member.change_approve", "member.identifier_verify").forEach {
                assertEquals(listOf("HIGH" to true), dsl.selfApprovals(case.tenant, it))
            }
        }

        @Test
        fun `with both switches off a second person's approval is not a self-approval`() {
            val case = admittedMember()
            switchOff(case, CHANGES)
            switchOff(case, IDENTITY)
            val (change, version) = newNationalId(case)

            approveChange(case.checker, case, change, version, NEW_NUMBER).expect(200)

            listOf("member.change_approve", "member.identifier_verify").forEach { action ->
                assertEquals(
                    listOf(false),
                    dsl.selfApprovals(case.tenant, action).map { it.second },
                )
            }
        }

        /** An admitted member whose proposer also holds `member_change.approve`. */
        private fun proposerApproves(): Case {
            val case = admittedMember()
            val both =
                society(case, MemberPermissions.CAPTURE, MemberPermissions.CHANGE_APPROVE)
            return Case(case.society, case.member, both)
        }

        private fun newNationalId(case: Case): Pair<String, Long> {
            val change =
                propose(
                    case,
                    "identifiers" to identifierList(NEW_ID, OLD_PHONE),
                    "documents" to true,
                )
            val scan = upload(case, change, "ID_SCAN", 0, currentDocument(case, "ID_SCAN"))
            return change to scan.second
        }

        private fun reject(
            case: Case,
            change: String,
        ) = send(
            case.maker,
            "${path(case)}/changes/$change/reject",
            json("row_version" to 0, "reason" to "No"),
        )

        private fun switchOff(
            case: Case,
            key: String,
        ) = dsl.switchSecondPersonOff(case.tenant, key)

        private companion object {
            const val CHANGES = "require_maker_checker_for_member_changes"
            const val IDENTITY = "require_maker_checker_for_identity_verification"
            val NEW_NUMBER = "NATIONAL_ID" to NEW_ID
        }
    }
