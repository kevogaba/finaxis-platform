package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.toResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.NamesPeople
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.domain.MemberPermissions

/** [records] with the names of the people each names by id, in one read under their view. */
internal fun <T : NamesPeople<T>> MemberPeopleQueryService.name(
    records: List<T>,
    viewPermission: String = MemberPermissions.VIEW,
): List<T> {
    val found = named(MemberCaller.tenant(), viewPermission, records.flatMap { it.personIds() })
    return records.map { record ->
        val ids = record.personIds().filterNotNull().distinct()
        record.withPeople(ids.mapNotNull { found[it].toResponse() })
    }
}

/** [record] with the names of the people it names by id. */
internal fun <T : NamesPeople<T>> MemberPeopleQueryService.name(
    record: T,
    viewPermission: String = MemberPermissions.VIEW,
): T = name(listOf(record), viewPermission).single()
