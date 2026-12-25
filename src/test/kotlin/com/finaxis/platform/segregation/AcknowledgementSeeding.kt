package com.finaxis.platform.segregation

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.member.AcknowledgementPurpose
import com.finaxis.platform.member.RequestAcknowledgement
import com.finaxis.platform.member.application.UploadedFile
import com.finaxis.platform.member.application.acknowledgement.AcknowledgementActCommand
import com.finaxis.platform.member.application.query.MemberActor
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * One request of [memberId] whose signed form waits for a second person: the ids and the values
 * its routes take.
 */
internal fun SeedingServices.seedSignedForm(
    organisation: UUID,
    admin: UUID,
    memberId: UUID,
): Pair<Map<ResourceKind, UUID>, Map<String, String>> {
    val recorded =
        TenantDataScope.within(organisation) {
            val opened =
                acknowledgements.request(
                    RequestAcknowledgement(
                        organisation,
                        memberId,
                        AcknowledgementPurpose.GUARANTEE,
                        UUID.randomUUID(),
                        Instant.now().plus(Duration.ofDays(1)),
                        admin,
                    ),
                )
            acknowledgementDesk.recordSignedForm(
                AcknowledgementActCommand(
                    MemberActor(admin, organisation),
                    memberId,
                    opened.id,
                    opened.rowVersion,
                ),
                UploadedFile("application/pdf", "%PDF-1.7 form".toByteArray()),
            )
        }
    return mapOf(
        ResourceKind.ACKNOWLEDGED_MEMBER to memberId,
        ResourceKind.MEMBER_ACKNOWLEDGEMENT to recorded.id,
    ) to mapOf("acknowledgement_row_version" to recorded.rowVersion.toString())
}
