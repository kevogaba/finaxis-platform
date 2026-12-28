package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.DepositProductErrors
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.DeclarationKind
import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.InterestPaymentRequested
import com.finaxis.platform.deposits.domain.InterestRoute
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Has the members paid what was declared (#593, ADR 0068 N6): once the minute of the general
 * meeting that declared the rate is attached, and the regulatory pack states the tax to withhold.
 * Asking again pays those who are still owed.
 */
@Service
@Transactional
@Suppress("LongParameterList") // What one payment is checked against.
class InterestPaymentService(
    private val guard: DepositPermissionGuard,
    private val access: InterestDeclarationAccess,
    private val auditService: AuditService,
    private val declarations: InterestDeclarationStore,
    private val shares: InterestPaymentStore,
    private val mapping: InterestDeclarationMapping,
    private val documents: DocumentStore,
    private val society: SocietyPolicy,
    private val regulations: RegulatoryPolicy,
    private val tenants: DepositTenantLookup,
    private val events: TransitionEventPublisher,
) {
    /**
     * Attaches [content] as the minute of the general meeting, in place of an earlier one, which
     * is destroyed. It is fixed once the first payment is asked for.
     */
    fun attachMinute(
        actor: DepositActor,
        id: UUID,
        content: ByteArray,
        contentType: String,
    ): InterestDeclaration {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            DepositPermissions.BOSA_INTEREST_PREPARE,
        )
        requireOpen(access.find(actor, id, forUpdate = false))
        // The document store asks to be called before any row lock.
        val stored = documents.store(actor.organisationId, content, contentType, actor.actorId)
        val declaration = requireOpen(access.find(actor, id, forUpdate = true))
        val after = declarations.attachMinute(declaration, stored, actor.actorId)
        declaration.meetingDocumentId?.let {
            documents.requestPurge(actor.organisationId, it, actor.actorId)
        }
        auditService.record(
            DepositAuditCommands.declaration(
                DepositAuditActions.DECLARATION_ATTACH_MINUTE,
                actor.actorId,
                after,
            ),
        )
        return after
    }

    /** Has those paid in the background whom [id] still owes. */
    fun request(
        actor: DepositActor,
        id: UUID,
    ): InterestDeclaration {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            DepositPermissions.BOSA_INTEREST_APPROVE,
        )
        val declaration = access.find(actor, id, forUpdate = true)
        if (declaration.status !in PAYABLE) {
            conflict(
                InterestDeclarationErrors.NOT_POSTED,
                "Only interest that is posted and not paid whole can be paid.",
            )
        }
        if (declaration.meetingDocumentId == null) {
            conflict(
                InterestDeclarationErrors.MINUTE_REQUIRED,
                "Attach the minute of the general meeting that declared the rate first.",
            )
        }
        val today =
            tenants.currentBusinessDate(actor.organisationId)
                ?: conflict(
                    DepositProductErrors.BUSINESS_DATE_MISSING,
                    "The organisation has no business date.",
                )
        val default =
            InterestRoute.valueOf(
                society.forTenant(actor.organisationId, today).depositInterestDefaultRoute,
            )
        val routes = shares.routes(declaration, default)
        if (routes.none { it != InterestRoute.PAYABLE }) {
            conflict(
                InterestDeclarationErrors.NOTHING_TO_PAY,
                "Nobody is owed anything, or all of them want it kept until they ask.",
            )
        }
        val tax = declaration.tax ?: taxOn(actor.organisationId, today)
        mapping.toPay(declaration, routes, tax.percent, today)
        val after =
            declarations.advance(declaration, DeclarationStatus.PAYING, actor.actorId, tax)
        events.publish(
            InterestPaymentRequested(after.organisationId, after.id, uuidV7(), actor.actorId),
        )
        auditService.record(
            DepositAuditCommands.declaration(
                DepositAuditActions.DECLARATION_PAY,
                actor.actorId,
                after,
            ),
        )
        return after
    }

    /** The tax the first payment fixes for all of them. */
    private fun taxOn(
        organisationId: UUID,
        today: LocalDate,
    ): InterestTax {
        val policy = regulations.forTenant(organisationId, today)
        return InterestTax(policy.deposits.interestWithholdingTaxPercent(), policy.packVersionId)
    }

    private fun requireOpen(declaration: InterestDeclaration): InterestDeclaration {
        if (declaration.terms.kind != DeclarationKind.YEAR || declaration.status !in UNPAID) {
            conflict(
                InterestDeclarationErrors.MINUTE_FIXED,
                "The declaration takes no minute: it is an interim one, ended or being paid.",
            )
        }
        return declaration
    }

    private companion object {
        val PAYABLE = setOf(DeclarationStatus.POSTED, DeclarationStatus.PAYING)
        val UNPAID =
            setOf(
                DeclarationStatus.DRAFT,
                DeclarationStatus.PENDING,
                DeclarationStatus.APPROVED,
                DeclarationStatus.POSTED,
            )
    }
}
