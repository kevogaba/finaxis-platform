package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.domain.MemberPermissions
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Who may read the names a member record carries, and how they are asked for. */
class MemberPeopleQueryServiceTests {
    private val actor = MemberActor(uuidV7(), uuidV7())
    private val asked = mutableListOf<Collection<UUID>>()
    private val officer = ActorRef(uuidV7(), "Officer", true)

    private fun service(
        visible: MemberBranchVisibility,
        people: MemberPeopleLookup,
    ): MemberPeopleQueryService {
        val guard = mock<MemberPermissionGuard>()
        whenever(guard.branchVisibility(any(), any(), any())).doReturn(visible)
        return MemberPeopleQueryService(guard, people)
    }

    private val lookup =
        MemberPeopleLookup { _, ids ->
            asked += ids
            mapOf(officer.id to officer)
        }

    @Test
    fun `each person is asked for once, and nobody when a record names nobody`() {
        val names = service(MemberBranchVisibility.TenantWide, lookup)

        val found =
            names.named(actor, MemberPermissions.VIEW, listOf(officer.id, null, officer.id))

        assertEquals(mapOf(officer.id to officer), found)
        assertEquals(listOf<Collection<UUID>>(listOf(officer.id)), asked)
        assertEquals(emptyMap(), names.named(actor, MemberPermissions.VIEW, listOf(null)))
        assertEquals(1, asked.size)
    }

    @Test
    fun `without the record's view nothing is read`() {
        val people = mock<MemberPeopleLookup>()
        val names = service(MemberBranchVisibility.Branches(emptySet()), people)

        assertFailsWith<MissingPermissionException> {
            names.named(actor, MemberPermissions.VIEW, listOf(officer.id))
        }
        verifyNoInteractions(people)
    }
}
