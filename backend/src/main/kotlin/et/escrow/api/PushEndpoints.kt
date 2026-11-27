package et.escrow.api

import et.escrow.api.contract.core.NotificationsApi
import et.escrow.api.contract.core.model.PushKey
import et.escrow.api.contract.core.model.PushSubscription
import et.escrow.identity.CurrentUsers
import et.escrow.notify.PushSubscriptions
import et.escrow.notify.WebPush
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController

/** Deal notifications by Web Push: the server's key, and the browsers a customer turned them on in. */
@RestController
class PushEndpoints(
    private val users: CurrentUsers,
    private val push: WebPush,
    private val subscriptions: PushSubscriptions,
) : NotificationsApi {
    override fun getPushKey(): ResponseEntity<PushKey> = ResponseEntity.ok(PushKey(vapid().applicationServerKey))

    override fun subscribeToPush(
        idempotencyKey: String,
        pushSubscription: PushSubscription,
    ): ResponseEntity<Unit> {
        vapid()
        if (!push.allowed(pushSubscription.endpoint)) {
            throw ApiProblem(
                HttpStatus.UNPROCESSABLE_CONTENT,
                "push-endpoint-refused",
                "Notifications can only go through a browser's push service.",
            )
        }
        subscriptions.save(
            users.current().id,
            pushSubscription.endpoint,
            pushSubscription.propertyKeys.p256dh,
            pushSubscription.propertyKeys.auth,
            pushSubscription.language.value,
        )
        return ResponseEntity.noContent().build()
    }

    override fun unsubscribeFromPush(
        idempotencyKey: String,
        endpoint: String,
    ): ResponseEntity<Unit> {
        subscriptions.remove(users.current().id, endpoint)
        return ResponseEntity.noContent().build()
    }

    private fun vapid() = push.vapid ?: throw ApiProblem(HttpStatus.NOT_FOUND, "push-off", "Notifications are not available.")
}
