package com.finaxis.platform.lending.application.product

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingChangeRecorder
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.requireNamed
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** What a new product is called. */
data class CreateLoanProductCommand(
    val code: String,
    val name: String,
)

/**
 * The loan products (#605, ADR 0069 N1). Creating one takes no second person, because nothing can
 * be lent under it until a version of its terms is approved. Every act checks its permission
 * first, tenant-wide.
 */
@Service
class LoanProductService(
    private val guard: LendingPermissionGuard,
    private val products: LoanProductStore,
    private val tenants: LendingTenantLookup,
    private val changes: LendingChangeRecorder,
) {
    /** Creates a product in the functional currency; its code is unique in the tenant. */
    @Transactional
    fun create(
        actor: LendingActor,
        command: CreateLoanProductCommand,
    ): LoanProduct {
        require(actor, LendingPermissions.PRODUCT_PROPOSE)
        requireNamed(command.code, command.name)
        val currency = checkNotNull(tenants.functionalCurrency(actor.organisationId))
        val product =
            try {
                products.insert(actor.organisationId, command, currency, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                conflict(
                    LoanProductErrors.CODE_TAKEN,
                    "A loan product with this code already exists.",
                    ex,
                )
            }
        changes.created(
            LendingAuditActions.PRODUCT_CREATE,
            actor.actorId,
            product,
            "loan_product",
            mapOf(
                "code" to product.code,
                "name" to product.name,
                "currency_code" to product.currencyCode,
            ),
        )
        return product
    }

    /** One product; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: LendingActor,
        productId: UUID,
    ): LoanProductOverview {
        require(actor, LendingPermissions.PRODUCT_VIEW)
        val organisation = actor.organisationId
        val today = tenants.currentBusinessDate(organisation)
        return products.overview(organisation, productId, today)
            ?: throw ResourceNotFoundException()
    }

    /** A page of products by code. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: LendingActor,
        page: Int,
        size: Int,
    ): LendingPage<LoanProductOverview> {
        require(actor, LendingPermissions.PRODUCT_VIEW)
        requireValidPage(page, size)
        val organisation = actor.organisationId
        return products.list(organisation, tenants.currentBusinessDate(organisation), page, size)
    }

    private fun require(
        actor: LendingActor,
        permission: String,
    ) = guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)
}
