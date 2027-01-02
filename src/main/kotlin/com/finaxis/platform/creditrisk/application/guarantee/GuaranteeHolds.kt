package com.finaxis.platform.creditrisk.application.guarantee

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.creditrisk.CreditRiskTenantLookup
import com.finaxis.platform.creditrisk.application.CreditRiskAuditCommands
import com.finaxis.platform.creditrisk.application.CreditRiskErrors
import com.finaxis.platform.creditrisk.application.conflict
import com.finaxis.platform.creditrisk.application.requireBusinessDate
import com.finaxis.platform.creditrisk.domain.CreditRiskAuditActions
import com.finaxis.platform.creditrisk.domain.GuaranteeMovementType
import com.finaxis.platform.creditrisk.domain.GuaranteeStatus
import com.finaxis.platform.deposits.DepositHolds
import com.finaxis.platform.deposits.DepositPledge
import com.finaxis.platform.deposits.PledgeKind
import com.finaxis.platform.member.GuarantorEligibility
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** A guarantee that begins to hold money, and the principal it falls with. */
data class GuaranteeActivation(
    val guarantee: Guarantee,
    val securedPrincipal: BigDecimal,
) {
    override fun toString(): String = "GuaranteeActivation(guarantee=${guarantee.id})"
}

/**
 * The one place where a guarantee begins and ceases to hold the guarantor's money (ADR 0070 N2).
 * It joins the caller's transaction, in which the members and the guarantees are locked, checks no
 * permission, and writes one audit row for each guarantee it changes.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // The guarantee, the money behind it and the record.
class GuaranteeHolds(
    private val store: GuaranteeStore,
    private val moneyStore: GuaranteeMoneyStore,
    private val money: GuarantorMoney,
    private val eligibility: GuarantorEligibility,
    private val holds: DepositHolds,
    private val tenants: CreditRiskTenantLookup,
    private val auditService: AuditService,
) {
    /** Locks the accounts that [activations] may take from and [ending] hold, in one order. */
    fun lockAccounts(
        activations: List<Guarantee>,
        ending: List<Guarantee> = emptyList(),
    ) {
        val organisationId = (activations + ending).firstOrNull()?.organisationId ?: return
        val accounts =
            activations.flatMap { guarantee ->
                money.accounts(organisationId, guarantee.terms).map { it.depositAccountId }
            } +
                ending.flatMap { guarantee ->
                    moneyStore.liens(guarantee).map { it.depositAccountId }
                }
        holds.lockAccounts(organisationId, accounts.toSet())
    }

    /**
     * Holds the money of every one of [activations], or of none: a guarantor who may not guarantee
     * or has less than they agreed to is refused. All of one loan's go in one call.
     */
    fun place(
        activations: List<GuaranteeActivation>,
        actorId: UUID,
    ): List<Guarantee> {
        val first = activations.firstOrNull() ?: return emptyList()
        val organisationId = first.guarantee.organisationId
        val liens = activations.associate { it.guarantee.id to liensFor(it.guarantee) }
        holds.place(
            organisationId,
            actorId,
            liens.values.flatten().map {
                DepositPledge(
                    it.depositAccountId,
                    PledgeKind.GUARANTEE_LIEN,
                    it.reference,
                    it.amount,
                )
            },
        )
        val today = tenants.requireBusinessDate(organisationId)
        return activations.map { activation ->
            val guarantee = activation.guarantee
            liens
                .getValue(
                    guarantee.id,
                ).forEach { moneyStore.saveLien(organisationId, it, actorId) }
            val amount = guarantee.terms.amount
            val active =
                store.update(
                    guarantee.copy(
                        status = GuaranteeStatus.ACTIVE,
                        exposure =
                            GuaranteeExposure(
                                activation.securedPrincipal,
                                amount,
                                shortfall = BigDecimal.ZERO,
                            ),
                        activatedOn = today,
                    ),
                    actorId,
                )
            moneyStore.append(
                active,
                GuaranteeMovement(GuaranteeMovementType.PLACED, amount, amount, today),
                actorId,
            )
            audit(CreditRiskAuditActions.GUARANTEE_ACTIVATE, active, actorId)
            active
        }
    }

    /** Ends [guarantee]: what it holds is free again, and one that held nothing is cancelled. */
    fun end(
        guarantee: Guarantee,
        actorId: UUID,
    ): Guarantee {
        if (guarantee.status == GuaranteeStatus.REQUESTED) {
            val cancelled =
                store.update(guarantee.copy(status = GuaranteeStatus.CANCELLED), actorId)
            audit(CreditRiskAuditActions.GUARANTEE_CANCEL, cancelled, actorId)
            return cancelled
        }
        check(guarantee.status == GuaranteeStatus.ACTIVE) { "The guarantee has ended already." }
        val organisationId = guarantee.organisationId
        moneyStore.liens(guarantee).filter { it.amount.signum() > 0 }.forEach {
            holds.lower(
                organisationId,
                actorId,
                PledgeKind.GUARANTEE_LIEN,
                it.reference,
                BigDecimal.ZERO,
            )
            moneyStore.saveLien(organisationId, it.copy(amount = BigDecimal.ZERO), actorId)
        }
        val today = tenants.requireBusinessDate(organisationId)
        val stoodFor = guarantee.exposure.amount
        val released =
            store.update(
                guarantee.copy(
                    status = GuaranteeStatus.RELEASED,
                    exposure =
                        guarantee.exposure.copy(
                            amount = BigDecimal.ZERO,
                            shortfall = BigDecimal.ZERO,
                        ),
                    endedOn = today,
                ),
                actorId,
            )
        if (stoodFor.signum() > 0) {
            moneyStore.append(
                released,
                GuaranteeMovement(
                    GuaranteeMovementType.RELEASED,
                    stoodFor.negate(),
                    BigDecimal.ZERO,
                    today,
                ),
                actorId,
            )
        }
        audit(CreditRiskAuditActions.GUARANTEE_RELEASE, released, actorId)
        return released
    }

    private fun liensFor(guarantee: Guarantee): List<GuaranteeLien> {
        val organisationId = guarantee.organisationId
        val terms = guarantee.terms
        if (eligibility.check(organisationId, terms.guarantorId)?.eligible != true) {
            conflict(
                CreditRiskErrors.GUARANTOR_NOT_ELIGIBLE,
                "A guarantor may not guarantee at present.",
            )
        }
        var missing = terms.amount
        val liens =
            money.accounts(organisationId, terms).mapNotNull { account ->
                val taken = missing.min(account.available)
                missing -= taken
                GuaranteeLien(guarantee.id, account.depositAccountId, taken)
                    .takeIf { taken.signum() > 0 }
            }
        if (missing.signum() > 0) {
            conflict(
                CreditRiskErrors.GUARANTOR_MONEY_TOO_LOW,
                "A guarantor has not enough free deposits and savings.",
            )
        }
        return liens
    }

    private fun audit(
        action: String,
        guarantee: Guarantee,
        actorId: UUID,
    ) = auditService.record(CreditRiskAuditCommands.done(action, actorId, guarantee))
}
