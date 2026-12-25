package com.finaxis.platform.segregation

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.adapter.outbound.persistence.JooqIdentityVerificationStore
import com.finaxis.platform.member.application.IdentityEvidence
import com.finaxis.platform.member.application.NewIdentityVerification
import com.finaxis.platform.member.application.bylaw.BylawParameterInput
import com.finaxis.platform.member.application.bylaw.BylawPolicyVersion
import com.finaxis.platform.member.application.bylaw.ProposeBylawCommand
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.DocumentSeen
import com.finaxis.platform.member.domain.VerificationOutcome
import com.finaxis.platform.regulatory.application.policy.IdentityVerificationSource
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.util.UUID

/** A PENDING by-law version the administrator proposed, starting next month. */
internal fun SeedingServices.seedBylaw(
    organisation: UUID,
    admin: UUID,
): BylawPolicyVersion =
    withRequestContext {
        TenantDataScope.within(organisation) {
            bylaws.propose(
                ProposeBylawCommand(
                    actor = MemberActor(admin, organisation),
                    effectiveFrom =
                        requireNotNull(businessDates.currentBusinessDate(organisation))
                            .plusMonths(1),
                    parameters =
                        listOf(
                            BylawParameterInput(
                                "entrance_fee",
                                mapOf("amount" to "500", "currency" to "KES"),
                            ),
                            BylawParameterInput("exit_notice_days", 60),
                            BylawParameterInput("dormancy_months", 12),
                            BylawParameterInput(
                                "allowed_member_types",
                                listOf("INDIVIDUAL"),
                            ),
                            BylawParameterInput(
                                "minimum_share_capital",
                                mapOf("amount" to "1000", "currency" to "KES"),
                            ),
                        ),
                ),
            )
        }
    }

/**
 * One check of the member's identifier, written directly: the route needs a submitted member,
 * which nothing submits yet (#543). Returns the identifier's id.
 */
internal fun seedVerification(
    dsl: DSLContext,
    organisation: UUID,
    admin: UUID,
    memberId: UUID,
): UUID {
    val identifier =
        checkNotNull(
            dsl.fetchValue(
                DSL
                    .select(MEMBER_IDENTIFIER.ID)
                    .from(MEMBER_IDENTIFIER)
                    .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(organisation))
                    .and(MEMBER_IDENTIFIER.MEMBER_ID.eq(memberId)),
            ),
        )
    JooqIdentityVerificationStore(dsl).append(
        NewIdentityVerification(
            organisationId = organisation,
            identifierId = identifier,
            source = IdentityVerificationSource.MANUAL,
            evidence =
                IdentityEvidence(
                    outcome = VerificationOutcome.NOT_VERIFIED,
                    documentSeen = DocumentSeen.NATIONAL_ID_CARD,
                    externalReference = null,
                ),
            fallbackReason = null,
            verifiedBy = admin,
        ),
    )
    return identifier
}
