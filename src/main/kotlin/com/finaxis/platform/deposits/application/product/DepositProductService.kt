package com.finaxis.platform.deposits.application.product

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A product to create; its currency is the tenant's functional currency. */
data class CreateDepositProductCommand(
    val code: String,
    val name: String,
    val type: DepositProductType,
)

/**
 * The tenant's deposit products (#587, ADR 0068 D3). Creating one needs no second person: a product
 * can be used only while an approved version of its terms is in force
 * ([DepositProductVersionService]). Its family is the caller's route's and never changes. Every
 * method checks its permission first, tenant-wide.
 */
@Service
class DepositProductService(
    private val guard: DepositPermissionGuard,
    private val products: DepositProductStore,
    private val tenants: DepositTenantLookup,
    private val changes: DepositChangeRecorder,
) {
    /** Creates a product; its code is unique in the tenant and nothing about it changes later. */
    @Transactional
    fun create(
        actor: DepositActor,
        policy: FamilyPolicy,
        command: CreateDepositProductCommand,
    ): DepositProduct {
        guard.requireTenantPermission(actor.actorId, actor.organisationId, policy.productPropose)
        requireValid(policy, command)
        val product =
            try {
                products.insert(
                    NewDepositProduct(
                        organisationId = actor.organisationId,
                        code = command.code,
                        name = command.name,
                        family = policy.family,
                        type = command.type,
                        currencyCode =
                            checkNotNull(tenants.functionalCurrency(actor.organisationId)) {
                                "Unknown organisation."
                            },
                        createdBy = actor.actorId,
                    ),
                )
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = DepositProductErrors.CODE_TAKEN,
                    safeDetail = "A deposit or savings product with this code already exists.",
                    cause = ex,
                )
            }
        changes.created(actor.actorId, product)
        return product
    }

    /** One product; another tenant's or the other family's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: DepositActor,
        policy: FamilyPolicy,
        productId: UUID,
    ): DepositProduct {
        guard.requireTenantPermission(actor.actorId, actor.organisationId, policy.productView)
        return products.find(FamilyScope(actor.organisationId, policy.family), productId)
            ?: throw ResourceNotFoundException()
    }

    /** A page of the family's products by code. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: DepositActor,
        policy: FamilyPolicy,
        page: Int,
        size: Int,
    ): DepositPage<DepositProduct> {
        guard.requireTenantPermission(actor.actorId, actor.organisationId, policy.productView)
        requireValidPage(page, size)
        return products.list(FamilyScope(actor.organisationId, policy.family), page, size)
    }

    private fun requireValid(
        policy: FamilyPolicy,
        command: CreateDepositProductCommand,
    ) {
        val name = command.name
        val nameFits = name.isNotBlank() && name.codePointCount(0, name.length) <= MAX_NAME_LENGTH
        if (!CODE.matches(command.code) || !nameFits) {
            invalid(
                DepositProductErrors.PRODUCT_INVALID,
                "A code is 1 to 20 of A-Z, 0-9 and _, starting with a letter, and a name " +
                    "is 1 to 200 characters.",
            )
        }
        if (command.type !in policy.productTypes) {
            invalid(
                DepositProductErrors.PRODUCT_INVALID,
                "A product of this type is not created here.",
            )
        }
    }

    private companion object {
        val CODE = Regex("[A-Z][A-Z0-9_]{0,19}")
        const val MAX_NAME_LENGTH = 200
    }
}
