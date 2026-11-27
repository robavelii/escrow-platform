package et.escrow.identity

import et.escrow.audit.AuditTrail
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * What people see of each other (V26, V28): the phone number a customer signed in with, or their Telegram account if
 * they signed in from the Mini App; an operator's username; and the name a person chose. All but the chosen name come
 * from their latest token.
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
        /** Set for customers who signed in from the Telegram Mini App. */
        val telegramId: Long? = null,
        /** Their name on Telegram. */
        val telegramName: String? = null,
    ) {
        /**
         * The name the other side of a deal sees: the one they chose here, else their Telegram name if it passes the same
         * check as a chosen name. Telegram allows any text ("Escrow Support", emoji, direction marks); such a name is not
         * shown, so the person is identified only by what the app vouches for.
         */
        val shownName: String? get() = displayName ?: telegramName?.takeIf(NAME::matches)

        companion object {
            val NONE = Profile(null, null, null)
        }
    }

    /** What a token says about the person, kept in their profile. */
    data class FromToken(
        val phoneNumber: String?,
        val username: String?,
        val telegramId: Long?,
        val telegramName: String?,
    )

    @Transactional(readOnly = true)
    fun of(userId: UUID): Profile = ofUsers(listOf(userId))[userId] ?: Profile.NONE

    /** The profiles of these users; one without a profile is left out. */
    @Transactional(readOnly = true)
    fun ofUsers(userIds: Collection<UUID>): Map<UUID, Profile> {
        if (userIds.isEmpty()) return emptyMap()
        return jdbc
            .sql(
                "SELECT user_id, phone_number, username, display_name, telegram_id, telegram_name FROM user_profiles WHERE user_id IN (:ids)",
            ).param("ids", userIds.toSet())
            .query { rs, _ ->
                rs.getObject("user_id", UUID::class.java) to
                    Profile(
                        rs.getString("phone_number"),
                        rs.getString("username"),
                        rs.getString("display_name"),
                        rs.getObject("telegram_id") as Long?,
                        rs.getString("telegram_name"),
                    )
            }.list()
            .toMap()
    }

    /** Keeps the copies of what the token says current; writes only when something changed. */
    @Transactional
    fun recordFromToken(
        userId: UUID,
        token: FromToken,
    ) {
        val clean = clean(token)
        jdbc
            .sql(
                """
                INSERT INTO user_profiles (user_id, phone_number, username, telegram_id, telegram_name)
                VALUES (:id, :phone, :username, :telegramId, :telegramName)
                ON CONFLICT (user_id) DO UPDATE SET phone_number = EXCLUDED.phone_number, username = EXCLUDED.username,
                                                    telegram_id = EXCLUDED.telegram_id, telegram_name = EXCLUDED.telegram_name,
                                                    updated_at = now()
                WHERE (user_profiles.phone_number, user_profiles.username, user_profiles.telegram_id, user_profiles.telegram_name)
                          IS DISTINCT FROM (EXCLUDED.phone_number, EXCLUDED.username, EXCLUDED.telegram_id, EXCLUDED.telegram_name)
                """.trimIndent(),
            ).param("id", userId)
            .param("phone", clean.phoneNumber)
            .param("username", clean.username)
            .param("telegramId", clean.telegramId)
            .param("telegramName", clean.telegramName)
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

        /** What the database accepts of a token's claims: anything malformed is dropped, not stored. */
        fun clean(token: FromToken) =
            FromToken(
                phoneNumber = token.phoneNumber?.takeIf(PHONE::matches),
                username = token.username?.takeIf { it.length in 1..255 },
                telegramId = token.telegramId?.takeIf { it > 0 },
                telegramName =
                    token.telegramName
                        ?.replace(INVISIBLE, "")
                        ?.trim()
                        ?.replace(SPACES, " ")
                        ?.take(129)
                        ?.takeIf { it.isNotEmpty() },
            )

        private val NAME = Regex("^[\\p{L}\\p{M}][\\p{L}\\p{M} .'-]{0,39}$")
        private val SPACES = Regex("\\s+")

        /** Control and format characters (direction overrides, zero-width joiners): never part of a name worth keeping. */
        private val INVISIBLE = Regex("[\\p{Cc}\\p{Cf}]")

        /** A number as the other side of a deal sees it: `09•• ••0999` from `+251911000999`. */
        fun masked(e164: String?): String? {
            val local = e164?.let { if (it.startsWith("+251")) "0" + it.drop(4) else it } ?: return null
            if (local.length < 6) return null
            return local.take(2) + "•• ••" + local.takeLast(4)
        }
    }
}
