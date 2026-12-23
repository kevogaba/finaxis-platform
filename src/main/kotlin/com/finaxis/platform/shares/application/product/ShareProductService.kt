package com.finaxis.platform.shares.application.product

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.SharePermissions
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A product to create; its currency is the tenant's functional currency. */
data class CreateShareProductCommand(
    val actor: ShareActor,
    val code: String,
    val name: String,
    val shareClass: ShareClass,
)

/**
 * The tenant's share products (#553, ADR 0064 S11). Creating one needs no second person: a product
 * can be used only while an approved version of its terms is in force
 * ([ShareProductVersionService]). Every method checks its permission first, tenant-wide.
 */
@Service
class ShareProductService(
    private val guard: SharePermissionGuard,
    private val products: ShareProductStore,
    private val tenants: ShareTenantLookup,
    private val changes: ShareChangeRecorder,
) {
    /** Creates a product; its code is unique in the tenant and nothing about it changes later. */
    @Transactional
    fun create(command: CreateShareProductCommand): ShareProduct {
        val actor = command.actor
        require(actor, SharePermissions.PRODUCT_PROPOSE)
        requireValid(command)
        val product =
            try {
                products.insert(
                    NewShareProduct(
                        organisationId = actor.organisationId,
                        code = command.code,
                        name = command.name,
                        shareClass = command.shareClass,
                        currencyCode =
                            checkNotNull(tenants.functionalCurrency(actor.organisationId)) {
                                "Unknown organisation."
                            },
                        createdBy = actor.actorId,
                    ),
                )
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = ShareProductErrors.CODE_TAKEN,
                    safeDetail = "A share product with this code already exists.",
                    cause = ex,
                )
            }
        changes.created(actor.actorId, product)
        return product
    }

    /** One product; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: ShareActor,
        productId: UUID,
    ): ShareProduct {
        require(actor, SharePermissions.PRODUCT_VIEW)
        return products.find(actor.organisationId, productId) ?: throw ResourceNotFoundException()
    }

    /** A page of the tenant's products by code. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: ShareActor,
        page: Int,
        size: Int,
    ): SharePage<ShareProduct> {
        require(actor, SharePermissions.PRODUCT_VIEW)
        requireValidPage(page, size)
        return products.list(actor.organisationId, page, size)
    }

    private fun requireValid(command: CreateShareProductCommand) {
        val name = command.name
        val nameFits = name.isNotBlank() && name.codePointCount(0, name.length) <= MAX_NAME_LENGTH
        if (!CODE.matches(command.code) || !nameFits) {
            throw InvalidOperationException(
                code = ShareProductErrors.PRODUCT_INVALID,
                safeDetail =
                    "A code is 1 to 40 of A-Z, 0-9, _ and -, starting with a letter, and a name " +
                        "is 1 to 200 characters.",
            )
        }
    }

    private fun require(
        actor: ShareActor,
        permission: String,
    ) {
        guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)
    }

    private companion object {
        val CODE = Regex("[A-Z][A-Z0-9_-]{0,39}")
        const val MAX_NAME_LENGTH = 200
    }
}
