package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.RecordReferenceQueryService
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.common.web.api.toResponse
import java.util.UUID

internal const val PEOPLE_NOTE =
    "The people this record names by id, with their names. Someone who is not a member of the " +
        "tenant (the system, or platform staff) is left out. Null on the answer of a write."

/** The people among [ids], each once and in the order the record names them. */
internal fun Map<UUID, ActorRef>.namesOf(ids: List<UUID?>): List<ActorRefResponse> =
    ids.filterNotNull().distinct().mapNotNull { get(it).toResponse() }

/** The accounts a record's lines are on, read under the view of that record. */
internal fun RecordReferenceQueryService.accounts(
    context: AccountingContext,
    viewPermission: String,
    accountIds: List<UUID>,
): Map<UUID, GlAccountName> =
    accounts(context.organisationId, context.actorId, viewPermission, accountIds)

/** The journals a record posted, primary first, read under the view of that record. */
internal fun RecordReferenceQueryService.journals(
    context: AccountingContext,
    viewPermission: String,
    postingRequestId: UUID?,
): List<PostedJournalResponse> =
    journals(context.organisationId, context.actorId, viewPermission, postingRequestId)
        .map { it.toPostedResponse() }

/** The people a page of records names by [userIds], read under the view of those records. */
internal fun RecordActorQueryService.people(
    context: AccountingContext,
    viewPermission: String,
    userIds: List<UUID?>,
): Map<UUID, ActorRef> = named(context.organisationId, context.actorId, viewPermission, userIds)
