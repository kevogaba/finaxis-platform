package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.SecurityKind
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.product.LoanProductVersionStore
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.security.LoanPledges
import com.finaxis.platform.lending.application.security.LoanSecurityChecks
import com.finaxis.platform.lending.application.security.PledgedLoan
import com.finaxis.platform.lending.domain.AcceptanceMethod
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanApplicationTransition
import com.finaxis.platform.lending.domain.LoanDocumentType
import com.finaxis.platform.member.MemberMandates
import com.finaxis.platform.member.MemberStandings
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The agreement a member signed, for the offer of one application. */
class AcceptLoanCommand(
    val target: LoanApplicationTarget,
    val agreement: LoanFile,
    /** Who signed for a member that is not an individual. */
    val signedBy: Set<UUID>,
)

/** Whether an offer can be accepted, and by whom (ADR 0069 N4). */
@Component
@Suppress("LongParameterList") // Everything an acceptance depends on is asked again here.
class LoanAcceptanceChecks(
    private val submissions: LoanSubmissionChecks,
    private val standings: MemberStandings,
    private val mandates: MemberMandates,
    private val versions: LoanProductVersionStore,
    private val reviews: LoanReviewStore,
    private val security: LoanSecurityChecks,
    private val pledges: LoanPledges,
    private val changes: LoanChangeChecks,
    private val tenants: LendingTenantLookup,
) {
    /** Requires an offer that still stands and that a signed agreement may accept. */
    fun requireOpen(application: LoanApplication) =
        requireOpen(application, tenants.requireBusinessDate(application.organisationId))

    /**
     * Holds the member of [seen], who may take a loan, and the members who stand behind it, in the
     * order of their ids; returns whom it held beside the member.
     */
    fun holdMembers(seen: LoanApplication): Set<UUID> {
        val behind = security.membersBehind(seen.credit)
        (behind + seen.memberId).sorted().forEach {
            val standing = standings.lockForAct(seen.organisationId, it)
            if (it == seen.memberId) submissions.requireEligible(standing)
        }
        return behind
    }

    /** Requires that nobody but those [held] came to stand behind the locked [application]. */
    fun requireHeld(
        application: LoanApplication,
        held: Set<UUID>,
    ) {
        if (!held.containsAll(security.membersBehind(application.credit))) {
            conflict(
                LoanApplicationErrors.STALE,
                "The application changed since it was read. Read it again.",
            )
        }
    }

    /** Requires everything of the locked [application] again, and [signedBy] to bind it. */
    fun requireAcceptable(
        application: LoanApplication,
        signedBy: Set<UUID>,
    ) {
        val today = tenants.requireBusinessDate(application.organisationId, lock = true)
        requireOpen(application, today)
        requireSigned(application, signedBy)
    }

    /**
     * Requires the security the offer of [application] names, pledges the member's deposits for
     * the part that they cover (N11) and holds what others pledged. An amount that is pledged can
     * back no second loan. What is pledged for a loan that this one pays off moves over when it is
     * paid out, and a running loan that gets another schedule keeps the pledges it has.
     */
    fun secure(
        application: LoanApplication,
        actorId: UUID,
    ) {
        // Reading the offer also checks that it is the one that was made.
        val offer = checkNotNull(reviews.offer(application)) { "An offered loan has no offer." }
        val principal = offer.amounts.principal
        if (application.kind.reschedules) return
        security.requireMet(application, offer.terms.security, principal)
        offer.terms.security.firstOrNull { it.kind == SecurityKind.DEPOSITS }?.let {
            val cover = LoanPledges.coverOf(principal, it.coverPercent, application.currencyCode)
            val freed = changes.replacedBy(application)?.let(pledges::pledgedFor)
            val now = (cover - (freed ?: BigDecimal.ZERO)).max(BigDecimal.ZERO)
            val missing = pledges.raiseTo(PledgedLoan.of(application), now, actorId)
            check(missing.signum() == 0) { "The deposits changed while they were pledged." }
        }
        security.accepted(application, principal, actorId)
    }

    private fun requireOpen(
        application: LoanApplication,
        today: LocalDate,
    ) {
        if (checkNotNull(application.offer).expiresOn < today) {
            conflict(LoanApplicationErrors.OFFER_EXPIRED, "The offer can be accepted no longer.")
        }
        val version =
            checkNotNull(
                versions.find(application.organisationId, application.productVersionId),
            )
        if (AcceptanceMethod.SIGNED_AGREEMENT !in version.terms.offer.acceptanceMethods) {
            conflict(
                LoanApplicationErrors.ACCEPTANCE_METHOD,
                "The product's offers are not accepted by a signed agreement.",
            )
        }
    }

    private fun requireSigned(
        application: LoanApplication,
        signedBy: Set<UUID>,
    ) {
        val mandate = mandates.of(application.organisationId, application.memberId)
        val enough =
            if (mandate == null) {
                signedBy.isEmpty()
            } else {
                signedBy.size >= mandate.requiredSignatories &&
                    mandate.signatoryMemberIds.containsAll(signedBy)
            }
        if (!enough) {
            invalid(
                LoanApplicationErrors.SIGNATORIES_INVALID,
                "Name as many of the member's signatories as their rule asks for, and nobody " +
                    "for an individual, who signs alone.",
                "signed_by",
            )
        }
    }
}

/**
 * Records that a member accepted an offer: the agreement they signed (#610, ADR 0069 N4), under
 * `loan_application.capture` at the application's branch.
 */
@Service
class LoanAcceptanceService(
    private val access: LoanApplicationPermissionGuard,
    private val checks: LoanAcceptanceChecks,
    private val documents: LoanDocumentStore,
    private val files: DocumentStore,
    private val states: LoanApplicationStateChange,
    private val auditService: AuditService,
) {
    /**
     * Accepts the offer. The file is stored before any row lock ([DocumentStore]), so everything
     * is checked before it and again under the locks: the members, then the application.
     */
    @Transactional
    fun accept(
        actor: LendingActor,
        command: AcceptLoanCommand,
    ): LoanApplication {
        val seen = access.find(actor, command.target.id)
        access.requireCurrent(seen, command.target, OFFERED)
        checks.requireOpen(seen)
        val stored =
            files.store(
                actor.organisationId,
                command.agreement.content,
                command.agreement.contentType,
                actor.actorId,
            )
        val held = checks.holdMembers(seen)
        val offered = access.lock(actor, command.target, OFFERED)
        checks.requireHeld(offered, held)
        checks.requireAcceptable(offered, command.signedBy)
        checks.secure(offered, actor.actorId)
        val agreement =
            documents.insert(offered, LoanDocumentType.AGREEMENT, stored, actor.actorId)
        val accepted =
            states.apply(
                actor.actorId,
                offered,
                LoanApplicationTransition.ACCEPT,
                offered.copy(
                    acceptance =
                        LoanAcceptance(
                            method = AcceptanceMethod.SIGNED_AGREEMENT,
                            acceptedAt = Instant.now(),
                            recordedBy = actor.actorId,
                            signedByMemberIds = command.signedBy,
                        ),
                ),
            )
        auditService.record(
            LendingAuditCommands.created(
                LendingAuditActions.OFFER_ACCEPT,
                actor.actorId,
                accepted,
                agreement.auditFacts() + ("signatories" to command.signedBy.size),
            ),
        )
        return accepted
    }

    private companion object {
        val OFFERED = setOf(LoanApplicationStatus.OFFERED)
    }
}
