package com.finaxis.platform.regulatory.application.bindings

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.regulatory.domain.OrganisationRegulatoryBinding
import com.finaxis.platform.regulatory.domain.RegulatoryBindingAuditActions
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionException
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * The acts of a tenant's regulatory binding whose refusal the audit writer records (#512, decision
 * N). A closed set, so no caller names an action string. Each entry carries its registry constant,
 * the reference the HIGH-risk coverage scan reads.
 */
enum class RegulatoryBindingAct(
    /** The audit action a refusal of this act is recorded under. */
    val action: String,
) {
    /** Requesting a binding: a tenant draft's pack, or a change or an initial binding. */
    REQUEST(RegulatoryBindingAuditActions.REQUEST),

    /** Withdrawing a requested binding on the draft path. */
    WITHDRAW(RegulatoryBindingAuditActions.WITHDRAW),

    /** Approving a pending binding. */
    APPROVE(RegulatoryBindingAuditActions.APPROVE),

    /** Rejecting a pending binding. */
    REJECT(RegulatoryBindingAuditActions.REJECT),
}

/**
 * Where a binding request came from (#512, decision N's `origin` key): a tenant draft's pack, or a
 * change request made on a bound or an operating tenant.
 */
enum class BindingOrigin {
    /** The pack named on a tenant draft, which the tenant's approval activates. */
    TENANT_DRAFT,

    /** A change of a bound tenant's pack, or an initial binding of an existing tenant. */
    CHANGE_REQUEST,
}

/**
 * Writes the HIGH audit rows of a tenant's regulatory binding (#512, ADR 0060 W2 and W4; decision N
 * of the plan).
 *
 * One typed method per act, each naming its own action constant, so the act that emits a row is
 * visible at its call site. A row is written under the **tenant's** organisation, because the
 * binding is tenant configuration, with entity type [RegulatoryBindingAuditActions.ENTITY_TYPE] and
 * the binding's id as the resource. The metadata keys are closed: `bindingId`, `packId`,
 * `packCode`, `origin`, `effectiveFrom` (approval only), `predecessorBindingId` (approval only)
 * and
 * `reasonLength` (rejection only). No reason text is written (#366's rule, as #509 applied it): a
 * rejection carries the reason's length, and a refusal carries its stable code and no sentence.
 *
 * A successful row joins the caller's transaction through [AuditService.record], so it commits or
 * rolls back with the act it records. A refusal goes through [AuditService.recordIndependently], so
 * it survives the rollback the refused act causes.
 */
@Component
class RegulatoryBindingAudit(
    private val auditService: AuditService,
) {
    /**
     * Records that [actorId] requested [binding] for the pack named [packCode], from [origin]
     * (`regulatory_binding.request`).
     */
    fun requested(
        actorId: UUID,
        binding: OrganisationRegulatoryBinding,
        packCode: String,
        origin: BindingOrigin,
    ) {
        record(
            action = RegulatoryBindingAuditActions.REQUEST,
            actorId = actorId,
            binding = binding,
            metadata = metadata(binding, packCode, origin),
        )
    }

    /**
     * Records that [actorId] withdrew the requested [binding] on the draft path, without a checker
     * (`regulatory_binding.withdraw`). A withdrawal is only ever a draft's, so its origin is
     * [BindingOrigin.TENANT_DRAFT].
     */
    fun withdrawn(
        actorId: UUID,
        binding: OrganisationRegulatoryBinding,
        packCode: String,
    ) {
        record(
            action = RegulatoryBindingAuditActions.WITHDRAW,
            actorId = actorId,
            binding = binding,
            metadata = metadata(binding, packCode, BindingOrigin.TENANT_DRAFT),
        )
    }

    /**
     * Records the approval of [binding] by its checker [actorId] (`regulatory_binding.approve`).
     * The row names the date the binding took effect (`dd-MM-yyyy`) and, when the approval
     * replaced one, the predecessor it ended ([predecessorId]); nothing else of the act.
     */
    fun approved(
        actorId: UUID,
        binding: OrganisationRegulatoryBinding,
        packCode: String,
        origin: BindingOrigin,
        predecessorId: UUID?,
    ) {
        val extra =
            buildMap {
                binding.effectiveFrom?.let {
                    put(METADATA_EFFECTIVE_FROM, it.format(DATE_FORMAT))
                }
                predecessorId?.let { put(METADATA_PREDECESSOR_BINDING_ID, it.toString()) }
            }
        record(
            action = RegulatoryBindingAuditActions.APPROVE,
            actorId = actorId,
            binding = binding,
            metadata = metadata(binding, packCode, origin) + extra,
        )
    }

    /**
     * Records the rejection of [binding] by its checker [actorId] (`regulatory_binding.reject`).
     * Only the length of the reason is written, never its text.
     */
    fun rejected(
        actorId: UUID,
        binding: OrganisationRegulatoryBinding,
        packCode: String,
        origin: BindingOrigin,
        reasonLength: Int,
    ) {
        val extra = mapOf(METADATA_REASON_LENGTH to reasonLength)
        record(
            action = RegulatoryBindingAuditActions.REJECT,
            actorId = actorId,
            binding = binding,
            metadata = metadata(binding, packCode, origin) + extra,
        )
    }

    /**
     * Records a refused [act] as a HIGH `DENIED` row, with [code] as its reason. [code] must be a
     * stable `regulatory.` code (a `RegulatoryBindingErrors` constant): a sentence is refused, so
     * no text can reach the row through here. [bindingId] is null when the refusal came before a
     * binding existed.
     *
     * [organisationId] must name an existing organisation, because the row's organisation is a
     * foreign key. The caller refuses an unknown tenant first with the named 404 and writes no row
     * for it. The write is independent of the caller's transaction, so the refusal survives the
     * rollback it causes. A failure of that write is logged by class name only and swallowed: the
     * caller then throws its named refusal, and a lost audit row must not replace that refusal with
     * a server error.
     */
    fun refused(
        act: RegulatoryBindingAct,
        actorId: UUID,
        organisationId: UUID,
        code: String,
        bindingId: UUID? = null,
    ) {
        require(CODE_PATTERN.matches(code)) { CODE_REFUSED }
        try {
            auditService.recordIndependently(
                AuditCommand(
                    actorType = actorType(actorId),
                    actorId = actorId.toString(),
                    tenantId = organisationId.toString(),
                    action = act.action,
                    resourceType = RegulatoryBindingAuditActions.ENTITY_TYPE,
                    resourceId = bindingId?.toString(),
                    outcome = AuditOutcome.DENIED,
                    severity = AuditSeverity.HIGH,
                    reason = code,
                ),
            )
        } catch (ex: DataAccessException) {
            logLostRecord(code, ex)
        } catch (ex: TransactionException) {
            logLostRecord(code, ex)
        }
    }

    private fun logLostRecord(
        code: String,
        cause: RuntimeException,
    ) {
        log.error(
            "DENIED regulatory binding audit row not recorded for refusal {}: {}",
            code,
            cause.javaClass.name,
        )
    }

    private fun record(
        action: String,
        actorId: UUID,
        binding: OrganisationRegulatoryBinding,
        metadata: Map<String, Any?>,
    ) {
        require(metadata.keys.all { it in ALLOWED_KEYS }) { METADATA_REFUSED }
        auditService.record(
            AuditCommand(
                actorType = actorType(actorId),
                actorId = actorId.toString(),
                tenantId = binding.organisationId.toString(),
                action = action,
                resourceType = RegulatoryBindingAuditActions.ENTITY_TYPE,
                resourceId = binding.id.toString(),
                outcome = AuditOutcome.SUCCESS,
                severity = AuditSeverity.HIGH,
                metadata = metadata,
            ),
        )
    }

    private fun metadata(
        binding: OrganisationRegulatoryBinding,
        packCode: String,
        origin: BindingOrigin,
    ): Map<String, Any?> =
        mapOf(
            METADATA_BINDING_ID to binding.id.toString(),
            METADATA_PACK_ID to binding.packId.toString(),
            METADATA_PACK_CODE to packCode,
            METADATA_ORIGIN to origin.name,
        )

    private fun actorType(actorId: UUID): String =
        if (SystemActor.isSystemActor(actorId)) SYSTEM else USER

    private companion object {
        val log: Logger = LoggerFactory.getLogger(RegulatoryBindingAudit::class.java)
        const val SYSTEM = "SYSTEM"
        const val USER = "USER"
        const val METADATA_BINDING_ID = "bindingId"
        const val METADATA_PACK_ID = "packId"
        const val METADATA_PACK_CODE = "packCode"
        const val METADATA_ORIGIN = "origin"
        const val METADATA_EFFECTIVE_FROM = "effectiveFrom"
        const val METADATA_PREDECESSOR_BINDING_ID = "predecessorBindingId"
        const val METADATA_REASON_LENGTH = "reasonLength"
        const val CODE_REFUSED = "A binding refusal must carry a stable regulatory code."
        const val METADATA_REFUSED = "The binding audit metadata holds a key it may not."
        val CODE_PATTERN = Regex("regulatory\\.[a-z_]+")
        val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")

        /** The closed metadata keys (decision N); a caller cannot add a key by passing one. */
        val ALLOWED_KEYS =
            setOf(
                METADATA_BINDING_ID,
                METADATA_PACK_ID,
                METADATA_PACK_CODE,
                METADATA_ORIGIN,
                METADATA_EFFECTIVE_FROM,
                METADATA_PREDECESSOR_BINDING_ID,
                METADATA_REASON_LENGTH,
            )
    }
}
