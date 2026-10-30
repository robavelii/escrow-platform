package et.escrow.api

import et.escrow.api.contract.admin.model.Operator
import et.escrow.api.contract.core.model.Me
import et.escrow.api.contract.core.model.ProfileUpdate
import et.escrow.identity.CurrentUser
import et.escrow.identity.CurrentUsers
import et.escrow.identity.Profiles
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import et.escrow.api.contract.admin.IdentityApi as AdminIdentityApi
import et.escrow.api.contract.core.IdentityApi as CoreIdentityApi

/** Who the caller is, as core-api sees them: their id, roles, the number they signed in with and the name they chose. */
@RestController
class CustomerIdentityController(
    private val users: CurrentUsers,
    private val profiles: Profiles,
) : CoreIdentityApi {
    override fun getMe(): ResponseEntity<Me> {
        val user = users.current()
        return ResponseEntity.ok(me(user, profiles.of(user.id)))
    }

    override fun updateProfile(
        idempotencyKey: String,
        profileUpdate: ProfileUpdate,
    ): ResponseEntity<Me> {
        val user = users.current()
        val profile =
            try {
                profiles.setDisplayName(user.id, profileUpdate.displayName)
            } catch (e: IllegalArgumentException) {
                throw ApiProblem(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-name", e.message ?: "That name cannot be used.")
            }
        return ResponseEntity.ok(me(user, profile))
    }

    private fun me(
        user: CurrentUser,
        profile: Profiles.Profile,
    ) = Me(
        userId = user.id,
        roles = user.roles.map { Me.Roles.forValue(it.realmRole) }.sortedBy { it.value },
        phoneNumber = profile.phoneNumber,
        displayName = profile.displayName,
    )
}

/** Who the operator is, as admin-api sees them. */
@RestController
class OperatorIdentityController(
    private val users: CurrentUsers,
    private val profiles: Profiles,
) : AdminIdentityApi {
    override fun getOperator(): ResponseEntity<Operator> {
        val user = users.current()
        return ResponseEntity.ok(
            Operator(
                userId = user.id,
                roles = user.roles.map { Operator.Roles.forValue(it.realmRole) }.sortedBy { it.value },
                mfa = user.mfa,
                username = profiles.of(user.id).username,
            ),
        )
    }
}
