package com.finaxis.platform.architecture.fixtures.memberboundary

import com.finaxis.platform.jooq.tables.records.MemberRecord
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.checkoff.CheckOffMembers
import com.finaxis.platform.member.application.checkoff.CheckOffPayroll
import com.finaxis.platform.member.application.policy.SocietyPolicy
import org.jooq.DSLContext
import java.util.UUID

/** Deliberately non-compliant: reaches past the module's published ports to a store. */
class MemberStoreConsumer(
    private val members: MemberStore,
) {
    fun find(
        organisationId: UUID,
        memberId: UUID,
    ) = members.findSummary(organisationId, memberId, null)
}

/** Deliberately non-compliant: reads the member table. */
class MemberTableReader(
    private val dsl: DSLContext,
) {
    fun count(): Int = dsl.fetchCount(MEMBER)
}

/** Deliberately non-compliant: writes a member row and names no table. */
class MemberRecordWriter {
    fun write(row: MemberRecord) = row.store()
}

/** Deliberately non-compliant: joins to the member table by path and names no member table. */
class MemberPathJoiner(
    private val dsl: DSLContext,
) {
    fun count(): Int = dsl.fetchCount(BRANCH.member())
}

/** Compliant: a product that only asks the published ports. */
class MemberPortConsumer(
    private val standings: MemberStandings,
    private val policy: SocietyPolicy,
    private val checkOff: CheckOffMembers,
) {
    fun ports() = listOf(standings, policy, checkOff)
}

/** Deliberately non-compliant: opens payroll numbers outside payments. */
class PayrollReader(
    private val payroll: CheckOffPayroll,
) {
    fun port() = payroll
}
