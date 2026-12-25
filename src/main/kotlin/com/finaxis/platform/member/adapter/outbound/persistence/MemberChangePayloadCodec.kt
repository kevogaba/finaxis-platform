package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.member.application.change.MemberChangePayload
import tools.jackson.databind.json.JsonMapper

/**
 * The text of a change's values before it is sealed. Its own mapper, so that a change to the
 * API's or the application's JSON settings cannot change what a stored row means.
 */
internal object MemberChangePayloadCodec {
    private val mapper: JsonMapper = JsonMapper.builder().findAndAddModules().build()

    fun encode(payload: MemberChangePayload): String = mapper.writeValueAsString(payload)

    fun decode(text: String): MemberChangePayload =
        mapper.readValue(text, MemberChangePayload::class.java)
}
