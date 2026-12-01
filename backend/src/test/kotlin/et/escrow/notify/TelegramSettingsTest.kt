package et.escrow.notify

import org.junit.jupiter.api.Test
import org.springframework.core.env.SystemEnvironmentPropertySource
import kotlin.test.assertEquals

/**
 * The environment variables docs/TELEGRAM.md and infra/staging/set-telegram-bot.sh set must reach the properties
 * TelegramBot reads. Spring turns `a.b-c` into `A_B_C`: `telegram.bot.webhook-secret` would have wanted
 * TELEGRAM_BOT_WEBHOOK_SECRET, and the bot stayed off on staging with TELEGRAM_WEBHOOK_SECRET set.
 */
class TelegramSettingsTest {
    @Test
    fun `the documented environment variables reach the bot's properties`() {
        val env =
            SystemEnvironmentPropertySource(
                "env",
                mapOf("TELEGRAM_BOT_TOKEN" to "t", "TELEGRAM_WEBHOOK_SECRET" to "s", "TELEGRAM_APP_URL" to "u"),
            )
        assertEquals("t", env.getProperty("telegram.bot.token"))
        assertEquals("s", env.getProperty("telegram.webhook-secret"))
        assertEquals("u", env.getProperty("telegram.app-url"))
    }
}
