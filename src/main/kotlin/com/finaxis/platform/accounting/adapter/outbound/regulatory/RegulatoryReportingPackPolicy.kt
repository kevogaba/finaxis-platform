package com.finaxis.platform.accounting.adapter.outbound.regulatory

import com.finaxis.platform.accounting.application.classification.ReportingPack
import com.finaxis.platform.accounting.application.classification.ReportingPackPolicy
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The tenant's pack for reporting, read from the policy (#521, ADR 0061 A4, A5, R6).
 *
 * Two refusals of the policy are permissive, and only those two: a tenant with no binding has no
 * pack, and a version that holds no `required_classification_schemes` requires none. Every other
 * refusal and every fault propagates, so an account is never approved on rules that could not be
 * read. It opens no transaction of its own, as the policy does not.
 */
@Component
class RegulatoryReportingPackPolicy(
    private val policy: RegulatoryPolicy,
) : ReportingPackPolicy {
    override fun packOf(
        organisationId: UUID,
        date: LocalDate,
    ): ReportingPack? {
        val snapshot =
            try {
                policy.forTenant(organisationId, date)
            } catch (refusal: ApplicationException) {
                if (refusal.code != RegulatoryPolicyErrors.BINDING_MISSING) throw refusal
                return null
            }
        return ReportingPack(
            snapshot.packId,
            requiredOf(snapshot),
            snapshot.supportedLanguages(),
            snapshot.packVersionId,
            snapshot.defaultLanguage(),
        )
    }

    private fun requiredOf(snapshot: PolicySnapshot): Set<ClassificationScheme> =
        try {
            snapshot
                .requiredClassificationSchemes()
                .map { ClassificationScheme.valueOf(it) }
                .toSet()
        } catch (refusal: ApplicationException) {
            if (refusal.code != RegulatoryPolicyErrors.PARAMETER_MISSING) throw refusal
            emptySet()
        }
}
