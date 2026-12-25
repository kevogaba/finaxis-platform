package com.finaxis.platform.segregation

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.ImportBatchStatus
import java.util.UUID

/**
 * One import of [organisation] that waits for its decision: its id and the version its routes
 * take. Uploaded and marked in one transaction, so the queued dry run leaves it alone.
 */
internal fun SeedingServices.seedMemberImport(
    organisation: UUID,
    admin: UUID,
    marker: String,
): Pair<Map<ResourceKind, UUID>, Map<String, String>> {
    val pending =
        TenantDataScope.within(organisation) {
            checkNotNull(
                transactions.execute {
                    val uploaded =
                        imports.upload(
                            MemberActor(admin, organisation),
                            "#$marker\n".toByteArray(),
                        )
                    importStore.update(
                        uploaded.copy(status = ImportBatchStatus.PENDING),
                        admin,
                    )
                },
            )
        }
    return mapOf(ResourceKind.MEMBER_IMPORT to pending.id) to
        mapOf("import_row_version" to pending.rowVersion.toString())
}
