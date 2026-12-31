package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.dayend.DayLeftTask
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanApplicationTransition
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** Ends one offer that nobody accepted in time. It checks no permission: only the task calls it. */
@Component
class LoanOfferExpiry(
    private val records: LoanApplicationRecords,
    private val auditService: AuditService,
) {
    /** Ends the offer of the application [id] unless it was accepted or ended meanwhile. */
    @Transactional
    fun expire(
        organisationId: UUID,
        id: UUID,
        today: LocalDate,
    ) {
        val offered =
            records.applications
                .find(organisationId, id, forUpdate = true)
                ?.takeIf { it.status == LoanApplicationStatus.OFFERED }
                ?.takeIf { it.offer?.expiresOn?.isBefore(today) == true }
                ?: return
        val expired =
            records.states.apply(SystemActor.ID, offered, LoanApplicationTransition.EXPIRE)
        auditService.record(
            LendingAuditCommands.created(LendingAuditActions.OFFER_EXPIRE, SystemActor.ID, expired),
        )
    }
}

/**
 * Ends the offers whose last day is over once the business date has moved (ADR 0069 N4), each in a
 * transaction of its own.
 */
@Component
class LoanOfferExpiryTask(
    private val reviews: LoanReviewStore,
    private val expiry: LoanOfferExpiry,
    private val tenants: LendingTenantLookup,
) : DayLeftTask {
    override val name = "loan-offer-expiry"

    /** One offer that cannot be ended stops no other. */
    override fun dayLeft(
        organisationId: UUID,
        businessDate: LocalDate,
    ) {
        val today = tenants.currentBusinessDate(organisationId) ?: return
        val failures = mutableListOf<Throwable>()
        var after: UUID? = null
        do {
            val lapsed = reviews.lapsed(organisationId, today, after, PAGE_SIZE)
            lapsed.forEach { id ->
                runCatching { expiry.expire(organisationId, id, today) }.onFailure {
                    logger.warn(
                        "lending.offer_expiry_failed organisation={} application={} failure={}",
                        organisationId,
                        id,
                        it.javaClass.name,
                    )
                    failures += it
                }
            }
            after = lapsed.lastOrNull()
        } while (lapsed.size == PAGE_SIZE)
        failures.firstOrNull()?.let { throw it }
    }

    private companion object {
        const val PAGE_SIZE = 200
        val logger: Logger = LoggerFactory.getLogger(LoanOfferExpiryTask::class.java)
    }
}
