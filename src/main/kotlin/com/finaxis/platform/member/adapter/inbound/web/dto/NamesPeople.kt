package com.finaxis.platform.member.adapter.inbound.web.dto

import com.finaxis.platform.common.web.api.ActorRefResponse
import java.util.UUID

/** What the `people` of a member record means, wherever it appears. */
internal const val PEOPLE_NOTE =
    "The people this record names by id, with their names. Someone who is not a member of the " +
        "tenant (the system, or platform staff) is left out. Null on the answer of a write."

/** A response that names staff by id, and carries their names beside the ids on a read. */
interface NamesPeople<T> {
    /** Everyone the response names, absent ones included. */
    fun personIds(): List<UUID?>

    /** The same response with [people]. */
    fun withPeople(people: List<ActorRefResponse>): T
}
