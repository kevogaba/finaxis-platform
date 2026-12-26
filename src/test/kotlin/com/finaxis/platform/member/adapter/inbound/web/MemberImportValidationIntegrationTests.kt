package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.application.imports.MemberImportValidation
import com.finaxis.platform.member.domain.ImportCode
import com.finaxis.platform.member.domain.ImportSeverity
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import kotlin.test.assertEquals

/** What the dry run of a legacy import finds, against a tenant's pack (#549). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberImportValidationIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberApplicationApiTestSupport(
            mockMvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @Autowired private lateinit var validation: MemberImportValidation

        @Test
        fun `a required cell that shows nothing is missing`() {
            val found = findings("MEMBER,M-1,INDIVIDUAL,ACTIVE,{branch},01-02-2020,,\u2800,,Juma")

            assertEquals(1, found.count { it == 1 to ImportCode.REQUIRED }, "$found")
        }

        @Test
        fun `a dormant signatory counts towards the mandate`() {
            val found =
                findings(
                    """
                    MEMBER,M-1,INDIVIDUAL,DORMANT,{branch},01-02-2020,,Asha,,Juma
                    MEMBER,G-1,GROUP,ACTIVE,{branch},01-02-2021,,,,,Umoja,,,,,,,,ANY_ONE
                    SIGNATORY,G-1,M-1,CHAIRPERSON
                    """.trimIndent(),
                )

            assertEquals(0, found.count { it.second == ImportCode.SIGNATORIES_INSUFFICIENT })
        }

        @Test
        fun `an exited member is not flagged for a signatory who is no longer active`() {
            val found =
                findings(
                    """
                    MEMBER,M-1,INDIVIDUAL,DORMANT,{branch},01-02-2020,,Asha,,Juma
                    MEMBER,G-1,GROUP,EXITED,{branch},01-02-2021,31-03-2024,,,,Umoja,,,,,,,,ANY_ONE
                    SIGNATORY,G-1,M-1,CHAIRPERSON
                    SIGNATORY,G-1,M-9,SECRETARY
                    """.trimIndent(),
                )

            assertEquals(0, found.count { it.second == ImportCode.SIGNATORY_NOT_ACTIVE }, "$found")
            // The reference is still checked.
            assertEquals(1, found.count { it == 4 to ImportCode.SIGNATORY_NOT_ELIGIBLE }, "$found")
        }

        @Test
        fun `a group lacks the tax number its pack asks for`() {
            val found =
                findings("MEMBER,G-1,GROUP,ACTIVE,{branch},01-02-2021,,,,,Umoja Group")

            assertEquals(1, found.count { it == 1 to ImportCode.TAX_NUMBER_MISSING }, "$found")
        }

        @Test
        fun `an exit reason is for a member who left, and only a person dies`() {
            val commas = ",".repeat(12)
            val exited = "EXITED,{branch},01-02-2020,31-03-2024"
            val found =
                findings(
                    """
                    MEMBER,M-1,INDIVIDUAL,ACTIVE,{branch},01-02-2020,,Asha,,Juma${commas}DECEASED
                    MEMBER,G-1,GROUP,$exited,,,,Umoja${",".repeat(11)}deceased
                    MEMBER,M-2,INDIVIDUAL,$exited,Asha,,Juma${commas}RESIGNED
                    MEMBER,G-2,GROUP,$exited,,,,Tumaini${",".repeat(11)}EXPELLED
                    """.trimIndent(),
                )

            assertEquals(
                listOf(
                    1 to ImportCode.EXIT_REASON_NOT_ALLOWED,
                    2 to ImportCode.NOT_FOR_MEMBER_TYPE,
                    3 to ImportCode.INVALID_VALUE,
                ),
                found.filter { it.second.severity == ImportSeverity.ERROR },
            )
        }

        @Test
        fun `one identity number cannot be two members' in a file`() {
            val person = "INDIVIDUAL,ACTIVE,{branch},01-02-2020,"
            val found =
                findings(
                    """
                    MEMBER,M-1,$person,Asha,,Juma
                    MEMBER,M-2,$person,Neema,,Kiba
                    IDENTIFIER,M-1,NATIONAL_ID,19900131998877
                    IDENTIFIER,M-2,NATIONAL_ID,19900131998877
                    """.trimIndent(),
                )

            assertEquals(
                listOf(3, 4),
                found.filter { it.second == ImportCode.IDENTIFIER_DUPLICATE_IN_FILE }.map {
                    it.first
                },
            )
        }

        /** The findings on [file], `{branch}` standing for the home branch, as line and code. */
        private fun findings(file: String): List<Pair<Int, ImportCode>> {
            val society = society()
            val branch =
                checkNotNull(dsl.fetchValue(BRANCH.BRANCH_CODE, BRANCH.ID.eq(society.branch)))
            val content = file.replace("{branch}", branch).toByteArray()
            val result =
                TenantDataScope.within(society.tenant.id) {
                    validation.run(society.tenant.id, content)
                }
            return result.issues.report(100).map { it.line to it.code }
        }
    }
