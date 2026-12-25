package com.finaxis.platform.notifications.application.dispatch

import com.finaxis.platform.common.messaging.MemberMessage
import com.finaxis.platform.common.messaging.MemberMessaging
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.notifications.domain.MemberMessageRequested
import com.finaxis.platform.notifications.domain.NotificationEvent
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/** Writes one dispatch for each channel of an event and announces it through the outbox. */
@Service
class MemberMessagingService(
    private val store: NotificationDispatchStore,
    private val events: TransitionEventPublisher,
) : MemberMessaging {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun request(message: MemberMessage): Boolean {
        val event =
            requireNotNull(NotificationEvent.of(message.eventCode)) {
                "Unknown event ${message.eventCode}."
            }
        return event.channels.count { channel ->
            store
                .insertIfAbsent(
                    NewDispatch(
                        message.organisationId,
                        event.code,
                        channel,
                        message.recipientKind,
                        message.recipientId,
                        message.subjectId,
                        "${message.dedupeKey}:${channel.name}",
                    ),
                )?.also {
                    events.publish(MemberMessageRequested(message.organisationId, it))
                } != null
        } > 0
    }
}
