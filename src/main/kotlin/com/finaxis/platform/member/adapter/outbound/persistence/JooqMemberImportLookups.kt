package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_EMPLOYMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.imports.HeldPayrollNumber
import com.finaxis.platform.member.application.imports.MemberImportLookups
import com.finaxis.platform.member.application.imports.RegisteredMember
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberStatus
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.HexFormat
import java.util.UUID

private const val CHUNK = 500

/** The register's answers to a dry run. Every statement is restricted to one tenant. */
@Component
class JooqMemberImportLookups(
    private val dsl: DSLContext,
) : MemberImportLookups {
    override fun membersByNumber(
        organisationId: UUID,
        numbers: Collection<String>,
    ): Map<String, RegisteredMember> =
        numbers.chunked(CHUNK).fold(emptyMap()) { found, chunk ->
            found +
                dsl
                    .select(
                        MEMBER.MEMBER_NUMBER,
                        MEMBER.MEMBER_TYPE,
                        MEMBER.STATUS,
                        MEMBER.ERASED_AT,
                        MEMBER.ID,
                    ).from(MEMBER)
                    .where(MEMBER.ORGANISATION_ID.eq(organisationId))
                    .and(MEMBER.MEMBER_NUMBER.`in`(chunk))
                    .fetch()
                    .associate {
                        checkNotNull(it.value1()) to
                            RegisteredMember(
                                MemberType.valueOf(checkNotNull(it.value2())),
                                MemberStatus.valueOf(checkNotNull(it.value3())),
                                it.value4() != null,
                                checkNotNull(it.value5()),
                            )
                    }
        }

    override fun liveIdentifiers(
        organisationId: UUID,
        type: IdentifierType,
        blindIndexes: Collection<ByteArray>,
    ): Set<String> =
        blindIndexes
            .chunked(CHUNK)
            .flatMap { chunk ->
                dsl
                    .select(MEMBER_IDENTIFIER.BLIND_INDEX)
                    .from(MEMBER_IDENTIFIER)
                    .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(organisationId))
                    .and(MEMBER_IDENTIFIER.IDENTIFIER_TYPE.eq(type.name))
                    .and(MEMBER_IDENTIFIER.IS_LIVE.isTrue)
                    .and(MEMBER_IDENTIFIER.BLIND_INDEX.`in`(chunk))
                    .fetch { HexFormat.of().formatHex(checkNotNull(it.value1())) }
            }.toSet()

    override fun heldPayrollNumbers(
        organisationId: UUID,
        blindIndexes: Collection<ByteArray>,
    ): List<HeldPayrollNumber> =
        blindIndexes.chunked(CHUNK).flatMap { chunk ->
            dsl
                .select(
                    MEMBER_EMPLOYMENT.EMPLOYER_ID,
                    MEMBER_EMPLOYMENT.PAYROLL_BLIND_INDEX,
                    MEMBER_EMPLOYMENT.FROM_DATE,
                    MEMBER_EMPLOYMENT.TO_DATE,
                ).from(MEMBER_EMPLOYMENT)
                .where(MEMBER_EMPLOYMENT.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER_EMPLOYMENT.ENDED_AT.isNull)
                .and(MEMBER_EMPLOYMENT.PAYROLL_BLIND_INDEX.`in`(chunk))
                .fetch {
                    HeldPayrollNumber(
                        checkNotNull(it.value1()),
                        checkNotNull(it.value2()),
                        checkNotNull(it.value3()),
                        it.value4(),
                    )
                }
        }
}
