package com.finaxis.platform.architecture

import com.finaxis.platform.common.web.idempotency.BodyCarriedRead
import com.finaxis.platform.creditrisk.adapter.inbound.web.GuaranteeController
import com.finaxis.platform.deposits.adapter.inbound.web.BosaAccountController
import com.finaxis.platform.deposits.adapter.inbound.web.BosaAccountRequestController
import com.finaxis.platform.deposits.adapter.inbound.web.BosaProductController
import com.finaxis.platform.deposits.adapter.inbound.web.BosaProductVersionController
import com.finaxis.platform.deposits.adapter.inbound.web.ContributionArrearsController
import com.finaxis.platform.deposits.adapter.inbound.web.SavingsAccountController
import com.finaxis.platform.deposits.adapter.inbound.web.SavingsAccountRequestController
import com.finaxis.platform.deposits.adapter.inbound.web.SavingsProductController
import com.finaxis.platform.deposits.adapter.inbound.web.SavingsProductVersionController
import com.finaxis.platform.iam.adapter.inbound.web.RoleAssignmentController
import com.finaxis.platform.lending.adapter.inbound.web.CoreCapitalController
import com.finaxis.platform.lending.adapter.inbound.web.LoanApprovalPolicyController
import com.finaxis.platform.lending.adapter.inbound.web.LoanInsiderController
import com.finaxis.platform.lending.adapter.inbound.web.LoanProductController
import com.finaxis.platform.lending.adapter.inbound.web.LoanProductVersionController
import com.finaxis.platform.lifecycle.adapter.inbound.web.BranchAssignmentController
import com.finaxis.platform.lifecycle.adapter.inbound.web.BranchController
import com.finaxis.platform.member.adapter.inbound.web.BylawPolicyController
import com.finaxis.platform.member.adapter.inbound.web.MemberController
import com.finaxis.platform.member.adapter.inbound.web.MemberIdentifierController
import com.finaxis.platform.member.adapter.inbound.web.MemberRelatedPartyController
import com.finaxis.platform.member.adapter.inbound.web.MemberSignatoryController
import com.finaxis.platform.member.adapter.inbound.web.MemberStandingController
import com.finaxis.platform.notifications.adapter.inbound.web.NotificationTemplateController
import com.finaxis.platform.payments.adapter.inbound.web.CashTransferController
import com.finaxis.platform.payments.adapter.inbound.web.FileProfileController
import com.finaxis.platform.payments.adapter.inbound.web.SettlementAccountController
import com.finaxis.platform.payments.adapter.inbound.web.TillController
import com.finaxis.platform.payments.adapter.inbound.web.TillSessionController
import com.finaxis.platform.shares.adapter.inbound.web.DividendDeclarationController
import com.finaxis.platform.shares.adapter.inbound.web.ShareAccountController
import com.finaxis.platform.shares.adapter.inbound.web.ShareBuildupController
import com.finaxis.platform.shares.adapter.inbound.web.ShareOffsetController
import com.finaxis.platform.shares.adapter.inbound.web.ShareProductController
import com.finaxis.platform.shares.adapter.inbound.web.ShareProductVersionController
import com.finaxis.platform.shares.adapter.inbound.web.ShareReversalController
import com.finaxis.platform.shares.adapter.inbound.web.ShareTransferController
import org.junit.jupiter.api.Test
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * ADR 0030 point 5: the branch-resource reads are authorised at the branch they concern, by the
 * application layer alone. An endpoint-level `@PreAuthorize("hasAuthority('...view')")` would test
 * the *selected* branch's authority set and answer 403 to a caller pinned to A who holds the view
 * only through a role scoped to B, before the target-aware check ran. This pins the absence of
 * that gate on exactly those routes; the application-layer 403 for a caller with no grant is
 * covered by `TargetAwareReadsIntegrationTests`, which also proves no route is open.
 */
class TargetAwareReadGateRuleTests {
    @Test
    fun `target aware read routes carry no pinned context view gate`() {
        val routes =
            mapOf(
                BranchController::class.java to listOf("searchBranches", "getBranch"),
                BranchAssignmentController::class.java to
                    listOf("searchBranchAssignments", "getBranchAssignment"),
                RoleAssignmentController::class.java to
                    listOf("searchRoleAssignments", "getRoleAssignment"),
                MemberController::class.java to listOf("list", "get"),
                MemberIdentifierController::class.java to listOf("getIdentifiers"),
                MemberRelatedPartyController::class.java to listOf("getRelatedParties"),
                MemberSignatoryController::class.java to
                    listOf("getSignatories", "getMandates"),
                MemberStandingController::class.java to listOf("standing"),
                BylawPolicyController::class.java to listOf("list", "get"),
                NotificationTemplateController::class.java to listOf("list"),
                SettlementAccountController::class.java to listOf("list", "get"),
                FileProfileController::class.java to listOf("list", "get"),
                TillController::class.java to listOf("list", "get", "sessions"),
                TillSessionController::class.java to listOf("get", "movements"),
                CashTransferController::class.java to listOf("list", "get"),
                BosaProductController::class.java to listOf("list", "get", "listVersions"),
                BosaProductVersionController::class.java to listOf("get"),
                SavingsProductController::class.java to listOf("list", "get", "listVersions"),
                SavingsProductVersionController::class.java to listOf("get"),
                BosaAccountController::class.java to
                    listOf("list", "get", "movements", "contributionPlans"),
                BosaAccountRequestController::class.java to listOf("list", "get"),
                ContributionArrearsController::class.java to listOf("overdue"),
                SavingsAccountController::class.java to listOf("list", "get", "movements"),
                SavingsAccountRequestController::class.java to listOf("list", "get"),
                GuaranteeController::class.java to listOf("list", "get"),
                ShareProductController::class.java to listOf("list", "get", "listVersions"),
                ShareProductVersionController::class.java to listOf("get"),
                LoanApprovalPolicyController::class.java to listOf("list", "get", "route"),
                LoanInsiderController::class.java to listOf("list", "get"),
                LoanProductController::class.java to listOf("list", "get", "versions"),
                LoanProductVersionController::class.java to listOf("get"),
                CoreCapitalController::class.java to listOf("list", "get"),
                ShareAccountController::class.java to listOf("list", "get", "movements"),
                ShareReversalController::class.java to listOf("list", "get"),
                ShareTransferController::class.java to listOf("list", "get"),
                ShareOffsetController::class.java to listOf("list", "get"),
                ShareBuildupController::class.java to listOf("overdue"),
                DividendDeclarationController::class.java to
                    listOf("list", "get", "allocations"),
            )

        routes.forEach { (controller, names) ->
            names.forEach { name ->
                val method = controller.methods.single { it.name == name }
                assertNotNull(method.getAnnotation(GetMapping::class.java), "$name is a GET read")
                assertNull(
                    method.getAnnotation(PreAuthorize::class.java),
                    "${controller.simpleName}.$name must not carry a coarse view gate (ADR 0030)",
                )
            }
        }
    }

    @Test
    fun `the body carried member search carries no pinned context view gate`() {
        val method = MemberController::class.java.methods.single { it.name == "search" }

        assertNotNull(method.getAnnotation(BodyCarriedRead::class.java), "search is a read")
        assertNull(method.getAnnotation(PreAuthorize::class.java), "target-aware only (ADR 0030)")
    }

    @Test
    fun `mutation routes of the same controllers keep their coarse gates`() {
        val gated =
            mapOf(
                BranchController::class.java to listOf("createDraft", "update", "suspend"),
                BranchAssignmentController::class.java to listOf("assign", "revoke"),
                RoleAssignmentController::class.java to listOf("assignRole", "revokeRole"),
            )

        gated.forEach { (controller, names) ->
            names.forEach { name ->
                val method = controller.methods.single { it.name == name }
                assertEquals(
                    true,
                    method.isAnnotationPresent(PreAuthorize::class.java),
                    "${controller.simpleName}.$name keeps its coarse gate",
                )
            }
        }
    }
}
