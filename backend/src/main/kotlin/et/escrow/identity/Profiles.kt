package et.escrow.identity

import et.escrow.audit.AuditTrail
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * What people see of each other (V26): the phone number a customer signed in with, an operator's username, and the
 * name a person chose. The number and username come from their latest token; only the name is set by the person.
 */
@Service
class Profiles(
    private val jdbc: JdbcClient,
    private val audit: AuditTrail,
) {
    data class Profile(
        /** E.164, verified by SMS at sign-in. */
        val phoneNumber: String?,
        val username: String?,
        val displayName: String?,
    ) {
        companion object {
            val NONE = Profile(null, null, null)
        }
    }

    @Transactional(readOnly = true)
    fun of(userId: UUID): Profile = ofUsers(listOf(userId))[userId] ?: Profile.NONE

    /** The profiles of these users; one without a profile is left out. */
    @Transactional(readOnly = true)
    fun ofUsers(userIds: Collection<UUID>): Map<UUID, Profile> {
        if (userIds.isEmpty()) return emptyMap()
        return jdbc
            .sql("SELECT user_id, phone_number, username, display_name FROM user_profiles WHERE user_id IN (:ids)")
            .param("ids", userIds.toSet())
            .query { rs, _ ->
                rs.getObject("user_id", UUID::class.java) to
                    Profile(rs.getString("phone_number"), rs.getString("username"), rs.getString("display_name"))
            }.list()
            .toMap()
    }

    /** Keeps the copies of the token's number and username current; writes only when one changed. */
    @Transactional
    fun recordFromToken(
        userId: UUID,
        phoneNumber: String?,
        username: String?,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO user_profiles (user_id, phone_number, username) VALUES (:id, :phone, :username)
                ON CONFLICT (user_id) DO UPDATE SET phone_number = EXCLUDED.phone_number, username = EXCLUDED.username,
                                                    updated_at = now()
                WHERE (user_profiles.phone_number, user_profiles.username)
                          IS DISTINCT FROM (EXCLUDED.phone_number, EXCLUDED.username)
                """.trimIndent(),
            ).param("id", userId)
            .param("phone", phoneNumber?.takeIf(PHONE::matches))
            .param("username", username?.takeIf { it.length in 1..255 })
            .update()
    }

    /** Sets the name others see, or removes it when [name] is null. Refuses a name that is not plausibly a person's. */
    @Transactional
    fun setDisplayName(
        userId: UUID,
        name: String?,
    ): Profile {
        val clean = name?.trim()?.replace(SPACES, " ")?.takeIf { it.isNotEmpty() }
        require(clean == null || NAME.matches(clean)) { "A name is 1 to 40 letters, with spaces, dots, apostrophes or hyphens." }
        jdbc
            .sql(
                """
                INSERT INTO user_profiles (user_id, display_name) VALUES (:id, :name)
                ON CONFLICT (user_id) DO UPDATE SET display_name = EXCLUDED.display_name, updated_at = now()
                """.trimIndent(),
            ).param("id", userId)
            .param("name", clean)
            .update()
        audit.record(Users.ENTITY, userId.toString(), "user:$userId", if (clean == null) "NAME_REMOVED" else "NAME_SET")
        return of(userId)
    }

    companion object {
        private val PHONE = Regex("^\\+[1-9][0-9]{7,14}$")
        private val NAME = Regex("^[\\p{L}\\p{M}][\\p{L}\\p{M} .'-]{0,39}$")
        private val SPACES = Regex("\\s+")

        /** A number as the other side of a deal sees it: `09•• ••0999` from `+251911000999`. */
        fun masked(e164: String?): String? {
            val local = e164?.let { if (it.startsWith("+251")) "0" + it.drop(4) else it } ?: return null
            if (local.length < 6) return null
            return local.take(2) + "•• ••" + local.takeLast(4)
        }
    }
}
