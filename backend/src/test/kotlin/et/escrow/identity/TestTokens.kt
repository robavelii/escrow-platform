package et.escrow.identity

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID

/**
 * Access tokens as Keycloak issues them for the escrow realm (see `infra/keycloak/escrow-realm.json`), signed with a
 * key only tests know. [Configuration] makes the API trust that key, with the production validators.
 */
object TestTokens {
    const val ISSUER = "https://keycloak.test/realms/escrow"
    const val AUDIENCE = "escrow-api"

    val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val stranger: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    fun customer(
        subject: String = UUID.randomUUID().toString(),
        phoneNumber: String? = null,
        telegramId: Long? = null,
        name: String? = null,
    ) = token(
        subject,
        roles = listOf("customer"),
        client = "escrow-web",
        amr = if (telegramId != null) listOf("telegram") else emptyList(),
        extra =
            listOfNotNull(
                phoneNumber?.let { "phone_number" to it },
                telegramId?.let { "telegram_id" to it },
                name?.let { "name" to it },
            ).toMap(),
    )

    fun operator(
        subject: String = UUID.randomUUID().toString(),
        amr: List<String> = listOf("pwd", "otp"),
        username: String? = null,
    ) = token(
        subject,
        roles = listOf("operator"),
        client = "escrow-backoffice",
        amr = amr,
        extra = listOfNotNull(username?.let { "preferred_username" to it }).toMap(),
    )

    fun token(
        subject: String = UUID.randomUUID().toString(),
        roles: List<String> = listOf("customer"),
        client: String = "escrow-web",
        amr: List<String> = emptyList(),
        issuer: String = ISSUER,
        audience: List<String> = listOf(AUDIENCE),
        expiresIn: Duration = Duration.ofMinutes(5),
        signedByUs: Boolean = true,
        extra: Map<String, Any> = emptyMap(),
    ): String {
        val now = Instant.now()
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(issuer)
                .subject(subject)
                .audience(audience)
                .issueTime(Date.from(now.minusSeconds(5)))
                .expirationTime(Date.from(now.plus(expiresIn)))
                .claim("azp", client)
                .claim("realm_access", mapOf("roles" to roles))
                .claim("amr", amr)
                .claim("typ", "Bearer")
                .apply { extra.forEach { (name, value) -> claim(name, value) } }
                .build()
        val jwt =
            SignedJWT(
                JWSHeader
                    .Builder(JWSAlgorithm.RS256)
                    .type(JOSEObjectType.JWT)
                    .keyID("test")
                    .build(),
                claims,
            )
        jwt.sign(RSASSASigner((if (signedByUs) keys else stranger).private))
        return jwt.serialize()
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Configuration {
        @Bean
        @Primary
        fun testJwtDecoder(): JwtDecoder =
            NimbusJwtDecoder.withPublicKey(keys.public as RSAPublicKey).build().apply {
                setJwtValidator(Tokens.validator(ISSUER, AUDIENCE))
            }
    }
}
