package com.finaxis.platform.member.application.dormancy

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.MemberActivity
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.policy.SocietyPolicyErrors
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** How a tenant's members are judged on one day. */
data class DormancyRule(
    val organisationId: UUID,
    val today: LocalDate,
    val months: Long,
    /** The latest day from which a product's history starts. */
    val historyFrom: LocalDate,
    val providers: List<MemberActivity>,
) {
    /** True when a whole period has passed since [since]. */
    fun elapsedSince(since: LocalDate): Boolean = !today.isBefore(since.plusMonths(months))
}

/**
 * Who is due to become dormant (ADR 0062, "Dormancy"): a member whose period, the by-laws'
 * `dormancy_months`, has passed since the latest of their admission, their last becoming `ACTIVE`,
 * their last activity in any product and every product's history start.
 */
@Component
class MemberDormancyClock(
    private val providers: List<MemberActivity>,
    private val policy: SocietyPolicy,
    private val store: MemberDormancyStore,
) {
    /**
     * The rule of [organisationId] on [today], or null when nobody can be dormant: no product
     * reports activity, the by-laws state no period, or a product's history is still too short.
     */
    fun rule(
        organisationId: UUID,
        today: LocalDate,
    ): DormancyRule? {
        val running =
            providers.mapNotNull { provider ->
                provider.coversFrom(organisationId)?.let { provider to it }
            }
        val historyFrom = running.maxOfOrNull { it.second } ?: return null
        val months = months(organisationId, today) ?: return null
        val rule =
            DormancyRule(organisationId, today, months, historyFrom, running.map { it.first })
        return rule.takeIf { it.elapsedSince(historyFrom) }
    }

    /** Which of [candidates] are due under [rule]. */
    fun due(
        rule: DormancyRule,
        candidates: List<DormancyCandidate>,
    ): List<UUID> {
        val quiet = candidates.filter { rule.elapsedSince(it.admittedOn) }
        if (quiet.isEmpty()) return emptyList()
        val ids = quiet.map { it.memberId }.toSet()
        val active = store.lastBecameActive(rule.organisationId, ids)
        val used = rule.providers.map { it.lastActivity(rule.organisationId, ids) }
        return quiet
            .filter { candidate ->
                val id = candidate.memberId
                val latest =
                    (used.mapNotNull { it[id] } + listOfNotNull(active[id]))
                        .fold(maxOf(candidate.admittedOn, rule.historyFrom), ::maxOf)
                rule.elapsedSince(latest)
            }.map { it.memberId }
    }

    private fun months(
        organisationId: UUID,
        today: LocalDate,
    ): Long? =
        try {
            policy.forTenant(organisationId, today).dormancyMonths.toLong()
        } catch (refusal: ConflictException) {
            if (refusal.code !in ABSENT) throw refusal
            null
        }

    private companion object {
        val ABSENT =
            setOf(SocietyPolicyErrors.VERSION_MISSING, SocietyPolicyErrors.PARAMETER_MISSING)
    }
}
