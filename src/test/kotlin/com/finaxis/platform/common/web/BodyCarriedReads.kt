package com.finaxis.platform.common.web

import java.lang.reflect.Method

/**
 * The only production handlers that may carry `@BodyCarriedRead`, as [handlerKey] spells them, so
 * that an overload is a handler of its own. A new entry is a reviewed decision: the route must
 * change no state. The member search's audit row of an identifier search is the one exception.
 */
internal val PINNED_BODY_CARRIED_READS: Set<String> =
    setOf(
        "com.finaxis.platform.member.adapter.inbound.web.MemberController" +
            "#search(com.finaxis.platform.member.adapter.inbound.web.dto.SearchMembersRequest)",
    )

/** `"<fully qualified class>#<method>(<parameter types>)"` of [method] on [type]. */
internal fun handlerKey(
    type: Class<*>,
    method: Method,
): String = "${type.name}#${method.name}(${method.parameterTypes.joinToString(",") { it.name }})"
