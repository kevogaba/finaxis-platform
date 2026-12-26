package com.finaxis.platform.shares.application.account

import com.finaxis.platform.shares.ShareContributionRequest
import com.finaxis.platform.shares.ShareContributionResult
import com.finaxis.platform.shares.ShareContributions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * Takes the payments another module passes on (#555). Each module has its own source prefix, so
 * its reference is never taken for a repeat of an officer's receipt or of another module's payment.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class ShareContributionService(
    private val movements: ShareMovementService,
) : ShareContributions {
    override fun contribute(request: ShareContributionRequest): ShareContributionResult {
        require(
            MODULE.matches(request.sourceModule) &&
                request.sourceModule != ShareMovementService.OFFICER_SOURCE &&
                "${request.sourceModule}:" !in ShareMovementService.RESERVED_REFERENCES,
        ) { "The source module is a lower-case word that is not reserved." }
        val recorded =
            movements.contribute(
                ContributeSharesCommand(
                    organisationId = request.organisationId,
                    actorId = request.actorId,
                    memberId = request.memberId,
                    shareProductId = request.shareProductId,
                    amount = request.amount,
                    sourceReference = "${request.sourceModule}:${request.sourceReference}",
                ),
            )
        return ShareContributionResult(
            shareAccountId = recorded.movement.shareAccountId,
            shareMovementId = recorded.movement.id,
            receipt = recorded.receipt,
        )
    }

    private companion object {
        val MODULE = Regex("[a-z]{1,20}")
    }
}
