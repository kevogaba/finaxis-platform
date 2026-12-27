package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.IDENTITY_VERIFICATION
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.MockMvc
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Full-stack proof that approving a change applies it, or refuses it (#545c). */
class MemberChangeApprovalApiIntegrationTests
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
        fun `an approval applies every main detail, by a second person only`() {
            val case = admittedMember()
            val other = branch(case.tenant)
            val change =
                propose(
                    case,
                    "home_branch_id" to other,
                    "preferred_language" to "sw",
                    "identity" to mapOf("person" to person("Asha")),
                    "addresses" to listOf(address("Arusha")),
                )
            val before = version(case.member)

            val approved = approveChange(case.checker, case, change, 0).expect(200)

            assertEquals(setOf("id", "member_id", "status", "row_version"), approved.fields())
            assertEquals("APPROVED", approved.text("status"))
            val row = member(case.member)
            assertEquals(other, row.homeBranchId)
            assertEquals("Asha Mollel", row.displayName)
            assertEquals("sw", row.preferredLanguage)
            assertTrue(row.rowVersion!! > before)
            val read = get(case.checker, "${path(case)}/changes/$change").expect(200)
            assertEquals("APPROVED", read.text("status"))
            assertEquals(1, audits(case.tenant, "member.change_approve"))
            assertTrue(
                dsl.fetchCount(
                    CONFIGURATION_CHANGE,
                    CONFIGURATION_CHANGE.ORGANISATION_ID
                        .eq(case.tenant)
                        .and(CONFIGURATION_CHANGE.ENTITY_ID.eq(case.member))
                        .and(CONFIGURATION_CHANGE.APPROVED_BY.eq(case.checker.userId())),
                ) > 0,
            )
            assertEquals(
                "member.change_not_pending",
                approveChange(case.checker, case, change, 1).expect(409).text("code"),
            )
        }

        @Test
        fun `the proposer cannot approve their own change`() {
            val case = admittedMember()
            val both =
                society(case, MemberPermissions.CAPTURE, MemberPermissions.CHANGE_APPROVE)
            val change =
                send(
                    both,
                    "${path(case)}/changes",
                    json("row_version" to version(case.member), "preferred_language" to "sw"),
                ).expect(201).text("id")

            assertEquals(
                "member.change_checker_is_proposer",
                approveChange(both, case, change, 0).expect(403).text("code"),
            )
            assertEquals(1, denied(case, "member.change_approve"))
            assertEquals("en", member(case.member).preferredLanguage)
        }

        @Test
        fun `a changed number is typed again, verified and announced to the old phone`() {
            val case = admittedMember()
            val change =
                propose(
                    case,
                    "identifiers" to identifierList(NEW_ID, NEW_PHONE),
                    "documents" to true,
                )
            val oldPhone = identifierId(case, "PHONE")
            val oldScan = currentDocument(case, "ID_SCAN")
            val scan = upload(case, change, "ID_SCAN", 0, oldScan)

            fun refused(
                status: Int,
                vararg typed: Pair<String, String>,
            ) = approveChange(case.checker, case, change, scan.second, *typed)
                .expect(status)
                .text("code")

            assertEquals(
                "member.confirmation_required",
                refused(422, "PHONE" to NEW_PHONE),
            )
            assertEquals(
                "member.confirmation_mismatch",
                refused(422, "NATIONAL_ID" to "19991231ZZ", "PHONE" to NEW_PHONE),
            )
            assertEquals(1, denied(case, "member.change_approve"))
            assertEquals(
                "member.confirmation_not_expected",
                refused(
                    422,
                    "NATIONAL_ID" to NEW_ID,
                    "PHONE" to NEW_PHONE,
                    "PASSPORT" to "AB123456",
                ),
            )
            // The phone changes, so the member's signed request is required too.
            assertEquals(
                "member.document_required",
                refused(422, "NATIONAL_ID" to NEW_ID, "PHONE" to NEW_PHONE),
            )
            val signed = upload(case, change, "SIGNED_FORM", scan.second)

            approveChange(
                case.checker,
                case,
                change,
                signed.second,
                "NATIONAL_ID" to NEW_ID,
                "PHONE" to NEW_PHONE,
            ).expect(200)

            assertNewNumbersLive(case)
            assertDocumentsPromoted(oldScan, scan.first, signed.first)
            assertNoticeToOldPhone(case, oldPhone)
            assertNoTypedValueWritten(case)
            assertIdentifierValueMasked(case)

            // The old number is free for another member; the first keeps its tax number.
            admittedMember(case.society, OLD_ID, "+255712000333", taxId = "A$NEW_ID")
        }

        @Test
        fun `a change keeps an entry by its id and says what it still needs`() {
            val case = admittedMember()
            val kept = listOf("NATIONAL_ID", "TAX_ID").map { identifierId(case, it) }
            val change =
                propose(
                    case,
                    "identifiers" to
                        listOf(mapOf("identifier_type" to "PHONE", "value" to NEW_PHONE)),
                    "kept_identifier_ids" to kept,
                    "documents" to true,
                )

            fun unmet(): List<String?> {
                val readiness =
                    get(case.checker, "${path(case)}/changes/$change")
                        .expect(200)
                        .required("readiness")
                assertEquals(0, readiness.required("blocked_by").size())
                return readiness.required("requirements").toList().map { it.nullable("item") }
            }

            assertEquals(listOf<String?>("SIGNED_FORM"), unmet())
            val signed = upload(case, change, "SIGNED_FORM", 0)
            assertEquals(emptyList(), unmet())

            // Only the phone is typed again: the numbers kept are not new.
            approveChange(case.checker, case, change, signed.second, "PHONE" to NEW_PHONE)
                .expect(200)
            assertEquals(kept, listOf("NATIONAL_ID", "TAX_ID").map { identifierId(case, it) })
            val decided = get(case.checker, "${path(case)}/changes/$change").expect(200)
            assertTrue(decided.required("readiness").isNull)
        }

        @Test
        fun `a move to a branch that closed meanwhile is told before the approval`() {
            val case = admittedMember()
            val other = branch(case.tenant)
            val change = propose(case, "home_branch_id" to other)

            fun unmet() =
                get(case.checker, "${path(case)}/changes/$change")
                    .expect(200)
                    .required("readiness")
                    .required("requirements")
                    .toList()
                    .map { it.text("code") }

            assertEquals(emptyList(), unmet())
            database.ownerDsl
                .update(BRANCH)
                .set(BRANCH.STATUS, "SUSPENDED")
                .where(BRANCH.ID.eq(other))
                .execute()

            assertEquals(listOf("member.home_branch_not_active"), unmet())
            assertEquals(
                "member.home_branch_not_active",
                approveChange(case.checker, case, change, 0).expect(422).text("code"),
            )
        }

        @Test
        fun `a tenant may turn the notice to the old phone off`() {
            val case = admittedMember()
            transactions.executeWithoutResult {
                settings.updateSettings(
                    case.tenant,
                    mapOf("member_contact_change_notice_enabled" to "false"),
                    uuidV7(),
                )
            }
            val change =
                propose(
                    case,
                    "identifiers" to identifierList(OLD_ID, NEW_PHONE),
                    "documents" to true,
                )
            val signed = upload(case, change, "SIGNED_FORM", 0)

            approveChange(case.checker, case, change, signed.second, "PHONE" to NEW_PHONE)
                .expect(200)

            assertEquals(
                0,
                dsl.fetchCount(
                    NOTIFICATION_DISPATCH,
                    NOTIFICATION_DISPATCH.ORGANISATION_ID
                        .eq(case.tenant)
                        .and(
                            NOTIFICATION_DISPATCH.EVENT_CODE.eq(MemberEvents.CONTACT_CHANGED),
                        ),
                ),
            )
        }

        @Test
        fun `a number another member holds refuses the whole change and leaves no trace`() {
            val society = society()
            val case = admittedMember(society)
            admittedMember(society, NEW_ID, "+255712000333")
            val change =
                propose(
                    case,
                    "identifiers" to identifierList(NEW_ID, OLD_PHONE),
                    "preferred_language" to "sw",
                    "documents" to true,
                )
            val scan = upload(case, change, "ID_SCAN", 0)
            val before = version(case.member)

            assertEquals(
                "member.identifier_duplicate",
                approveChange(
                    case.checker,
                    case,
                    change,
                    scan.second,
                    "NATIONAL_ID" to NEW_ID,
                ).expect(409).text("code"),
            )

            assertEquals(before, version(case.member))
            assertEquals("en", member(case.member).preferredLanguage)
            assertEquals(1, denied(case, "member.change_approve"))
            assertEquals("PROPOSED", documentStatus(scan.first))
            assertEquals("PENDING", revisionStatus(change))
            assertEquals(
                0,
                dsl.fetchCount(
                    IDENTITY_VERIFICATION,
                    IDENTITY_VERIFICATION.ORGANISATION_ID
                        .eq(case.tenant)
                        .and(IDENTITY_VERIFICATION.VERIFIED_BY.eq(case.checker.userId())),
                ),
            )
        }
    }
