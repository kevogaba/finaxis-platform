package com.finaxis.platform.member.application

import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.common.audit.ConfigurationValues
import com.finaxis.platform.member.application.privacy.SigningFor
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.VerificationStatus
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

private const val MEMBER_TABLE = "member"
private const val MEMBER_TYPE_COLUMN = "member_type"

/**
 * Records a member's changes in the change log (ADR 0062 P11, D9), in the transaction of the write.
 * The log is append-only and read under `config_change.view`, so every personal column is recorded
 * masked; a date of birth is compared in plaintext, never as its envelope.
 */
@Component
class MemberChangeRecorder(
    private val recorder: ConfigurationChangeRecorder,
) {
    /** Records a new draft: each recorded column is an addition. */
    fun captured(
        actorId: UUID,
        member: MemberRecord,
    ) {
        record(
            actorId,
            member,
            MEMBER_TABLE,
            listOf(
                ColumnChange.added(MEMBER_TYPE_COLUMN, member.memberType),
                ColumnChange.added(STATUS_COLUMN, member.status),
            ) + memberColumns(member).map { it.added() },
        )
        record(
            actorId,
            member,
            PERSON_TABLE,
            personColumns(member.person).filter { it.value != null }.map { it.added() },
        )
        member.addresses.forEach { recordAddress(actorId, member, it) { column -> column.added() } }
    }

    /**
     * Records a change of state, and at admission the member number (masked, as every column that
     * names a person) and date; no reason or submitter is copied.
     */
    fun statusChanged(
        actorId: UUID,
        before: MemberRecord,
        after: MemberRecord,
    ) {
        val (was, now) =
            listOf(before, after).map { member ->
                listOf(
                    Column(STATUS_COLUMN, member.status, sensitive = false),
                    personal("member_number", member.memberNumber),
                    Column("admitted_on", member.admittedOn, sensitive = false),
                    Column("exited_on", member.exitedOn, sensitive = false),
                )
            }
        val changes = diff(was, now)
        if (changes.isEmpty()) return
        record(actorId, after, MEMBER_TABLE, changes)
    }

    /** Records what differs between [before] and [after]. */
    fun amended(
        actorId: UUID,
        before: MemberRecord,
        after: MemberRecord,
    ) {
        record(actorId, after, MEMBER_TABLE, diff(memberColumns(before), memberColumns(after)))
        record(
            actorId,
            after,
            PERSON_TABLE,
            diff(personColumns(before.person), personColumns(after.person)),
        )
        val kept =
            before.addresses.map { it.id }.toSet() intersect
                after.addresses.map { it.id }.toSet()
        before.addresses.filterNot { it.id in kept }.forEach {
            recordAddress(actorId, after, it) { column -> column.deleted() }
        }
        after.addresses.filterNot { it.id in kept }.forEach {
            recordAddress(actorId, after, it) { column -> column.added() }
        }
    }

    /**
     * Records that a member's personal data was erased. The old values are not copied: the log
     * holds them masked already, and copying them would keep what erasure removes.
     */
    fun erased(
        approverId: UUID,
        organisationId: UUID,
        memberId: UUID,
        branchId: UUID,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = organisationId,
                actorId = approverId,
                module = CONFIGURATION_MODULE,
                entityType = MEMBER_ENTITY,
                entityId = memberId,
                tableAffected = MEMBER_TABLE,
                columns = listOf(ColumnChange.added("erased", true)),
                approvedBy = approverId,
                branchId = branchId,
            ),
        )
    }

    /**
     * Records, under each group or joint member, that the erased person no longer signs for it:
     * ids only.
     */
    fun signatoryErased(
        approverId: UUID,
        organisationId: UUID,
        erasedId: UUID,
        signingFor: List<SigningFor>,
    ) {
        signingFor.forEach {
            recorder.record(
                ConfigurationChange(
                    organisationId = organisationId,
                    actorId = approverId,
                    module = CONFIGURATION_MODULE,
                    entityType = SIGNATORY_ENTITY,
                    entityId = it.rowId,
                    tableAffected = SIGNATORY_TABLE,
                    columns =
                        listOf(
                            ColumnChange.deleted("member_id", it.memberId, false),
                            ColumnChange.deleted("signatory_member_id", erasedId, false),
                        ),
                    approvedBy = approverId,
                    branchId = it.homeBranchId,
                ),
            )
        }
    }

    /**
     * Records the identifier rows that [ended] and [added] under [member]. Every value and expiry
     * date is masked, so no value is opened to write it.
     */
    fun identifiersReplaced(
        actorId: UUID,
        member: MemberRecord,
        ended: List<StoredIdentifierIndex>,
        added: List<Pair<UUID, NewMemberIdentifier>>,
    ) {
        ended.forEach {
            recordIdentifier(
                actorId,
                member,
                IdentifierRow(it.id, it.type, it.expiresOn),
            ) { column ->
                column.deleted()
            }
        }
        added.forEach { (id, new) ->
            recordIdentifier(
                actorId,
                member,
                IdentifierRow(id, new.type, new.expiresOn),
            ) { column ->
                column.added()
            }
        }
    }

    /** Records a check's effect on the identifier's state. */
    fun identifierVerified(
        actorId: UUID,
        member: MemberRecord,
        before: StoredIdentifierIndex,
        status: VerificationStatus,
    ) {
        val change =
            ColumnChange.diff("verification_status", before.verificationStatus, status)
                ?: return
        record(actorId, member, IDENTIFIER_TABLE, listOf(change), before.id)
    }

    /**
     * Records the related-party rows that [ended] and [added] under [member]. Every column but the
     * relation kind is masked.
     */
    fun relatedPartiesReplaced(
        actorId: UUID,
        member: MemberRecord,
        ended: List<StoredRelatedParty>,
        added: List<StoredRelatedParty>,
    ) {
        ended.forEach { recordRelatedParty(actorId, member, it) { column -> column.deleted() } }
        added.forEach { recordRelatedParty(actorId, member, it) { column -> column.added() } }
    }

    private fun recordRelatedParty(
        actorId: UUID,
        member: MemberRecord,
        stored: StoredRelatedParty,
        change: (Column) -> ColumnChange,
    ) {
        val party = stored.party
        val columns =
            listOf(
                Column("relation_kind", party.kind, sensitive = false),
                personal("full_name", party.fullName),
                personal("relationship", party.relationship),
                personal("contact_enc", party.contact),
                personal("allocation_percent", party.allocationPercent),
                personal("date_of_birth_enc", party.dateOfBirth),
                personal("guardian_name", party.guardianName),
                personal("guardian_contact_enc", party.guardianContact),
                personal("identification_type", party.identificationType),
                personal("identification_number_enc", party.identificationNumber),
            ).filter { it.value != null }.map(change)
        record(actorId, member, RELATED_PARTY_TABLE, columns, stored.id)
    }

    /**
     * Records the employment rows that [ended] and [added] under [member]. Which employer, the
     * payroll number and the period are personal, so all are masked.
     */
    fun employmentsReplaced(
        actorId: UUID,
        member: MemberRecord,
        ended: List<StoredEmployment>,
        added: List<Pair<UUID, NewMemberEmployment>>,
    ) {
        ended.forEach {
            val row = EmploymentRow(it.id, it.employerId, it.payrollIndex, it.fromDate, it.toDate)
            recordEmployment(actorId, member, row) { column -> column.deleted() }
        }
        added.forEach { (id, new) ->
            val row =
                EmploymentRow(id, new.employerId, new.payrollIndex, new.fromDate, new.toDate)
            recordEmployment(actorId, member, row) { column -> column.added() }
        }
    }

    private class EmploymentRow(
        val id: UUID,
        val employerId: UUID,
        val payrollIndex: ByteArray?,
        val fromDate: LocalDate,
        val toDate: LocalDate?,
    )

    private fun recordEmployment(
        actorId: UUID,
        member: MemberRecord,
        row: EmploymentRow,
        change: (Column) -> ColumnChange,
    ) {
        val columns =
            listOf(
                personal("employer_id", row.employerId),
                // The mask stands for the number: a sensitive side is never read.
                personal("payroll_number_enc", row.payrollIndex?.let { ConfigurationValues.MASK }),
                personal("from_date", row.fromDate),
                personal("to_date", row.toDate),
            ).filter { it.value != null }.map(change)
        record(actorId, member, EMPLOYMENT_TABLE, columns, row.id)
    }

    /**
     * Records the signatory rows that [ended] and [added], and a changed mandate rule. A role is
     * free text about a person, so it is masked; the signatory is recorded as an id.
     */
    fun signatoriesReplaced(
        actorId: UUID,
        before: MemberRecord,
        after: MemberRecord,
        ended: List<MemberSignatory>,
        added: List<Pair<UUID, MemberSignatoryInput>>,
    ) {
        ColumnChange
            .diff("mandate_rule", before.mandateRule, after.mandateRule, false)
            ?.let { record(actorId, after, MEMBER_TABLE, listOf(it)) }
        ended.forEach {
            val signatory = MemberSignatoryInput(it.signatoryMemberId, it.role)
            recordSignatory(actorId, after, it.id, signatory) { column -> column.deleted() }
        }
        added.forEach { (id, new) ->
            recordSignatory(actorId, after, id, new) { column -> column.added() }
        }
    }

    private fun recordSignatory(
        actorId: UUID,
        member: MemberRecord,
        rowId: UUID,
        signatory: MemberSignatoryInput,
        change: (Column) -> ColumnChange,
    ) {
        val columns =
            listOf(
                Column("signatory_member_id", signatory.signatoryMemberId, sensitive = false),
                personal("role", signatory.role),
            ).map(change)
        record(actorId, member, SIGNATORY_TABLE, columns, rowId)
    }

    /** What the change log records of an identifier row; its value is not needed. */
    private data class IdentifierRow(
        val id: UUID,
        val type: IdentifierType,
        val expiresOn: LocalDate?,
    )

    private fun recordIdentifier(
        actorId: UUID,
        member: MemberRecord,
        row: IdentifierRow,
        change: (Column) -> ColumnChange,
    ) {
        val columns =
            listOf(
                Column("identifier_type", row.type, sensitive = false),
                // The mask stands for the value: a sensitive side is never read.
                personal("value_enc", ConfigurationValues.MASK),
                personal("expires_on", row.expiresOn),
            ).filter { it.value != null }.map(change)
        record(actorId, member, IDENTIFIER_TABLE, columns, row.id)
    }

    private data class Column(
        val name: String,
        val value: Any?,
        val sensitive: Boolean,
    ) {
        fun added() = ColumnChange.added(name, value, sensitive)

        fun deleted() = ColumnChange.deleted(name, value, sensitive)

        override fun toString(): String = "Column($name)"
    }

    private fun diff(
        before: List<Column>,
        after: List<Column>,
    ): List<ColumnChange> =
        before.zip(after).mapNotNull { (old, new) ->
            ColumnChange.diff(old.name, old.value, new.value, old.sensitive)
        }

    private fun memberColumns(member: MemberRecord): List<Column> =
        listOf(
            Column("home_branch_id", member.homeBranchId, sensitive = false),
            personal("display_name", member.displayName),
            personal("preferred_language", member.preferredLanguage),
        )

    private fun personColumns(person: MemberPerson?): List<Column> =
        listOf(
            personal("first_name", person?.firstName),
            personal("middle_name", person?.middleName),
            personal("last_name", person?.lastName),
            personal("date_of_birth_enc", person?.dateOfBirth),
            personal("place_of_birth", person?.placeOfBirth),
            personal("occupation", person?.occupation),
            personal("gender", person?.gender),
            personal("marital_status", person?.maritalStatus),
            personal("nationality", person?.nationality),
        )

    private fun recordAddress(
        actorId: UUID,
        member: MemberRecord,
        stored: StoredMemberAddress,
        change: (Column) -> ColumnChange,
    ) {
        val address = stored.address
        val columns =
            listOf(
                Column("address_type", address.type, sensitive = false),
                personal("line_1", address.line1),
                personal("line_2", address.line2),
                personal("locality", address.locality),
                personal("region", address.region),
                personal("postal_code", address.postalCode),
                personal("country_code", address.countryCode),
            ).filter { it.value != null }.map(change)
        record(actorId, member, ADDRESS_TABLE, columns, stored.id)
    }

    private fun personal(
        name: String,
        value: Any?,
    ) = Column(name, value, sensitive = true)

    internal fun record(
        actorId: UUID,
        member: MemberRecord,
        table: String,
        columns: List<ColumnChange>,
        entityId: UUID = member.id,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = member.organisationId,
                actorId = actorId,
                module = CONFIGURATION_MODULE,
                entityType =
                    when (table) {
                        ADDRESS_TABLE -> ADDRESS_ENTITY
                        IDENTIFIER_TABLE -> IDENTIFIER_ENTITY
                        RELATED_PARTY_TABLE -> RELATED_PARTY_ENTITY
                        EMPLOYMENT_TABLE -> EMPLOYMENT_ENTITY
                        SIGNATORY_TABLE -> SIGNATORY_ENTITY
                        else -> MEMBER_ENTITY
                    },
                entityId = entityId,
                tableAffected = table,
                columns = columns,
                branchId = member.homeBranchId,
            ),
        )
    }

    private companion object {
        const val CONFIGURATION_MODULE = "member"
        const val MEMBER_ENTITY = "MEMBER"
        const val ADDRESS_ENTITY = "MEMBER_ADDRESS"
        const val IDENTIFIER_ENTITY = "MEMBER_IDENTIFIER"
        const val IDENTIFIER_TABLE = "member_identifier"
        const val RELATED_PARTY_ENTITY = "MEMBER_RELATED_PARTY"
        const val RELATED_PARTY_TABLE = "member_related_party"
        const val EMPLOYMENT_ENTITY = "MEMBER_EMPLOYMENT"
        const val EMPLOYMENT_TABLE = "member_employment"
        const val SIGNATORY_ENTITY = "MEMBER_SIGNATORY"
        const val SIGNATORY_TABLE = "member_signatory"
        const val PERSON_TABLE = "member_person"
        const val ADDRESS_TABLE = "member_address"
        const val STATUS_COLUMN = "status"
    }
}

/**
 * Records that a legacy import brought [member] in: the type and the batch. The status, number and
 * dates are `statusChanged`'s; no other column is copied, because a mask per column of every
 * imported member says nothing.
 */
fun MemberChangeRecorder.imported(
    actorId: UUID,
    member: MemberRecord,
    batchId: UUID,
) = record(
    actorId,
    member,
    MEMBER_TABLE,
    listOf(
        ColumnChange.added(MEMBER_TYPE_COLUMN, member.memberType),
        ColumnChange.added("import_batch_id", batchId),
    ),
)

/** The change log of an approval: each row it writes names the approver (ADR 0062 P12). */
@Component
class MemberApprovalChangeLog(
    private val recorder: ConfigurationChangeRecorder,
) {
    /** A [MemberChangeRecorder] whose rows name [approverId] as approver. */
    fun approvedBy(approverId: UUID): MemberChangeRecorder =
        MemberChangeRecorder(
            object : ConfigurationChangeRecorder {
                override fun record(change: ConfigurationChange) =
                    recorder.record(change.copy(approvedBy = approverId))
            },
        )
}
