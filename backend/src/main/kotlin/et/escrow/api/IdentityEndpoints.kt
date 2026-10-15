package et.escrow.api

import et.escrow.identity.CurrentUser
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/** Who the caller is, as the API sees them: lets an app check its token and learn the user's id. */
@RestController
class IdentityEndpoints {
    @GetMapping("/v1/me")
    fun customer(user: CurrentUser) = mapOf("userId" to user.id.toString(), "roles" to user.roles.map { it.realmRole }.sorted())

    @GetMapping("/admin/v1/me")
    fun operator(user: CurrentUser) =
        mapOf("userId" to user.id.toString(), "roles" to user.roles.map { it.realmRole }.sorted(), "mfa" to user.mfa)
}
