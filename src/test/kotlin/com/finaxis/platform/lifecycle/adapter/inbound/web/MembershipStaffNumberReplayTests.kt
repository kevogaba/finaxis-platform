package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.MembershipDetailResponse
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.readValue
import kotlin.test.assertEquals

/** An idempotent response stored before #533 has no `staff_number`, and replays with one. */
class MembershipStaffNumberReplayTests {
    @Test
    fun `a stored response holding only member_number replays with both numbers`() {
        val stored =
            """
            {"id":"00000000-0000-0000-0000-000000000001",
             "organisation_id":"00000000-0000-0000-0000-000000000002",
             "user_id":"00000000-0000-0000-0000-000000000003",
             "username":"u","email":"u@example.com","display_name":"U",
             "user_status":"ACTIVE","membership_status":"ACTIVE","membership_type":"STAFF",
             "primary_branch_id":null,"created_at":"2026-01-01T00:00:00Z",
             "updated_at":"2026-01-01T00:00:00Z","created_by":null,"member_number":42}
            """.trimIndent()

        val replayed = ApiJsonCodec().mapper.readValue<MembershipDetailResponse>(stored)

        assertEquals(42L, replayed.staffNumber)
        assertEquals(42L, replayed.memberNumber)
    }
}
