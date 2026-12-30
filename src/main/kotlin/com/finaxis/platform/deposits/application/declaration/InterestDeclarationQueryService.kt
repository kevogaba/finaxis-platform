package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.accounting.PeriodCloseCheck
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.documents.StoredDocument
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.interest.InterestPayments
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Something of a declaration, with the declaration. */
data class DeclarationView<T>(
    val declaration: InterestDeclaration,
    val content: T,
)

/** What a declaration came to, and what its tax is or would be. */
data class DeclarationOutcome(
    val totals: DeclarationTotals,
    /** The rate the first payment fixed, or today's; null when the pack in force states none. */
    val taxPercent: BigDecimal?,
    /** The tax of every share, paid or not; null with [taxPercent]. */
    val expectedTax: BigDecimal?,
) {
    /** What the members get of the whole, once it is all paid; null with [taxPercent]. */
    val expectedNet: BigDecimal? = expectedTax?.let { totals.gross - it }

    override fun toString(): String = "DeclarationOutcome(totals=$totals)"
}

/**
 * The gated reads of declared interest (#593): the family's account `view` code, tenant-wide,
 * because a declaration is of the whole society. These checks are the only gate of the GET routes.
 */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class InterestDeclarationQueryService(
    private val guard: DepositPermissionGuard,
    private val declarations: InterestDeclarationStore,
    private val reader: InterestDeclarationReader,
    private val documents: DocumentStore,
    private val payments: InterestPayments,
    private val tenants: DepositTenantLookup,
) {
    /** A page of the declarations, newest first. */
    @GatedRead
    fun list(
        actor: DepositActor,
        policy: FamilyPolicy,
        filter: DeclarationFilter,
        page: Int,
        size: Int,
    ): DepositPage<InterestDeclaration> {
        requireView(actor, policy)
        requireValidPage(page, size)
        val scope = FamilyScope(actor.organisationId, policy.family)
        return reader.page(scope, filter, page, size)
    }

    /** One declaration. */
    @GatedRead
    fun get(
        actor: DepositActor,
        policy: FamilyPolicy,
        id: UUID,
    ): InterestDeclaration {
        requireView(actor, policy)
        return seen(actor, policy, id)
    }

    /**
     * What the declaration came to, which its approver reads first, with the tax the members would
     * bear if it were paid today.
     */
    @GatedRead
    fun totals(
        actor: DepositActor,
        policy: FamilyPolicy,
        id: UUID,
    ): DeclarationView<DeclarationOutcome> {
        requireView(actor, policy)
        val declaration = seen(actor, policy, id)
        val taxPercent =
            declaration.tax?.percent
                ?: tenants
                    .currentBusinessDate(actor.organisationId)
                    ?.let { payments.taxPercent(actor.organisationId, it) }
        return DeclarationView(
            declaration,
            DeclarationOutcome(
                totals = reader.totals(declaration),
                taxPercent = taxPercent,
                expectedTax = taxPercent?.let { reader.taxAt(declaration, it) },
            ),
        )
    }

    /** A page of what the accounts get, or only of what is still owed. */
    @GatedRead
    @Suppress("LongParameterList") // The caller, the declaration, a filter and the page.
    fun allocations(
        actor: DepositActor,
        policy: FamilyPolicy,
        id: UUID,
        owedOnly: Boolean,
        page: Int,
        size: Int,
    ): DeclarationView<DepositPage<InterestAllocation>> {
        requireView(actor, policy)
        requireValidPage(page, size)
        val declaration = seen(actor, policy, id)
        return DeclarationView(
            declaration,
            reader.allocations(declaration, owedOnly, page, size),
        )
    }

    /** The minute of the general meeting that declared the rate. */
    @GatedRead
    fun minute(
        actor: DepositActor,
        policy: FamilyPolicy,
        id: UUID,
    ): StoredDocument {
        requireView(actor, policy)
        val attached =
            seen(actor, policy, id).meetingDocumentId ?: throw ResourceNotFoundException()
        return documents.read(actor.organisationId, attached)
    }

    private fun requireView(
        actor: DepositActor,
        policy: FamilyPolicy,
    ) = guard.requireTenantPermission(actor.actorId, actor.organisationId, policy.accountView)

    private fun seen(
        actor: DepositActor,
        policy: FamilyPolicy,
        id: UUID,
    ): InterestDeclaration =
        declarations.find(actor.organisationId, id)?.takeIf { it.product.family == policy.family }
            ?: throw ResourceNotFoundException()
}

/** A year waits for the interest it bears, once that is declared (ADR 0068 N6). */
@Component
class DeclaredInterestCloseCheck(
    private val reader: InterestDeclarationReader,
) : PeriodCloseCheck {
    override fun outstanding(
        organisationId: UUID,
        startDate: LocalDate,
        endDate: LocalDate,
    ): String? =
        "The yearly interest on member deposits is declared and not posted yet.".takeIf {
            reader.unposted(organisationId, startDate, endDate)
        }
}
