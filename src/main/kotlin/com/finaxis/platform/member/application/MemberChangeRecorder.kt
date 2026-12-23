package com.finaxis.platform.member.application

import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import org.springframework.stereotype.Component
import java.util.UUID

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

    private fun record(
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
                entityType = if (table == ADDRESS_TABLE) ADDRESS_ENTITY else MEMBER_ENTITY,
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
        const val MEMBER_TABLE = "member"
        const val PERSON_TABLE = "member_person"
        const val ADDRESS_TABLE = "member_address"
        const val MEMBER_TYPE_COLUMN = "member_type"
        const val STATUS_COLUMN = "status"
    }
}
