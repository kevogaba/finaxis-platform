package com.finaxis.platform.member.application.imports

import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberSignatoryInput
import com.finaxis.platform.member.application.MemberSignatoryStore
import com.finaxis.platform.member.application.MemberStore
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Writes the mandate rules and signatories of an import, once every member of the file is stored:
 * a signatory is a member of the file or one already registered.
 */
@Component
class MemberImportSignatories(
    private val members: MemberStore,
    private val signatories: MemberSignatoryStore,
    private val lookups: MemberImportLookups,
) {
    /**
     * Adds them to [stored], by member number, and returns the records of those whose mandate rule
     * moved them to a new version.
     */
    fun write(
        organisationId: UUID,
        imported: List<ImportedMember>,
        stored: Map<String, MemberRecord>,
        actorId: UUID,
    ): Map<String, MemberRecord> {
        val outside =
            imported
                .flatMap { member -> member.signatories.map { it.memberNumber } }
                .filterNot(stored::containsKey)
                .toSet()
        val registered = lookups.membersByNumber(organisationId, outside)
        val ids =
            stored.mapValues { it.value.id } + registered.mapValues { it.value.id }
        requireEligible(organisationId, imported, ids)
        imported.forEach { member ->
            val record = stored.getValue(member.memberNumber)
            member.signatories.forEach {
                signatories.insert(
                    organisationId,
                    record.id,
                    MemberSignatoryInput(ids.getValue(it.memberNumber), it.role),
                    actorId,
                )
            }
        }
        return imported
            .filter { it.mandateRule != null }
            .associate {
                val record = stored.getValue(it.memberNumber)
                it.memberNumber to
                    members.setMandateRule(record, checkNotNull(it.mandateRule), actorId)
            }
    }

    /** Holds every signatory's member row, so none is erased before the import commits. */
    private fun requireEligible(
        organisationId: UUID,
        imported: List<ImportedMember>,
        ids: Map<String, UUID>,
    ) {
        val named =
            imported
                .flatMap { member -> member.signatories.map { ids.getValue(it.memberNumber) } }
                .toSet()
        if (named.isEmpty()) return
        check(signatories.lockEligible(organisationId, named).containsAll(named)) {
            "A signatory stopped being eligible while the import was applied."
        }
    }
}
