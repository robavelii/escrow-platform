package et.escrow.api

import et.escrow.api.contract.admin.model.Operator
import et.escrow.api.contract.core.model.Me
import et.escrow.identity.CurrentUsers
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import et.escrow.api.contract.admin.IdentityApi as AdminIdentityApi
import et.escrow.api.contract.core.IdentityApi as CoreIdentityApi

/** Who the caller is, as core-api sees them: lets an app check its token and learn the user's id. */
@RestController
class CustomerIdentityController(
    private val users: CurrentUsers,
) : CoreIdentityApi {
    override fun getMe(): ResponseEntity<Me> {
        val user = users.current()
        return ResponseEntity.ok(Me(user.id, user.roles.map { Me.Roles.forValue(it.realmRole) }.sortedBy { it.value }))
    }
}

/** Who the operator is, as admin-api sees them. */
@RestController
class OperatorIdentityController(
    private val users: CurrentUsers,
) : AdminIdentityApi {
    override fun getOperator(): ResponseEntity<Operator> {
        val user = users.current()
        return ResponseEntity.ok(
            Operator(user.id, user.roles.map { Operator.Roles.forValue(it.realmRole) }.sortedBy { it.value }, user.mfa),
        )
    }
}
