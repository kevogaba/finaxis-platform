package com.finaxis.platform.common.datakeys

/**
 * The audit actions of tenant data key operations (#505, ADR 0060 D11). Each action is written
 * through `auditService`: rotate, destroy and the KEK re-wrap in [TenantDataKeyService], the view
 * refusal in `TenantDataKeyAdministrationService` (`requireNotPlatformOrganisation`), and the
 * re-key in `TenantDataRekeyService`. The operator's rows carry the ids, the version numbers, the
 * counts and the reason the operator typed (`reason`); the re-key row is written by the system and
 * carries counts only. No row carries key material, a plaintext or a wrapped key.
 *
 * The reason is kept on purpose. A key operation is a person-only platform act, and the reason is
 * the operator's account of why a version was rotated, destroyed or re-wrapped; the accounting
 * rule that bars free text from `audit_event` (ADR 0007 amendment, #366) is not applied here.
 * Because `audit_event` is kept for years and read by every `audit.view` holder, an operator must
 * not write a secret or personal data as a reason.
 */
object TenantDataKeyAuditActions {
    /** A tenant's data key was rotated: a new version became active and the old one retired. */
    const val ROTATE = "tenant_data_key.rotate"

    /** A retired version was destroyed: its material is gone. */
    const val DESTROY = "tenant_data_key.destroy"

    /** The KEK re-wrap ran as a batch under the platform organisation. */
    const val KEK_REWRAP = "tenant_data_key.kek_rewrap"

    /** A re-key of a retired version completed for a tenant. */
    const val REKEY = "tenant_data_key.rekey"

    /** A key-version read refused in the platform organisation. A successful read writes no row. */
    const val VIEW = "tenant_data_key.view"
}
