package com.dpm.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogsScrubTest {

    @Test
    fun scrub_redactsAuthSchemesHeadersJsonQueryParamsAndDiscordTokens() {
        // Build a synthetic 3-part token shape at runtime to avoid triggering secret scanners.
        val discordLike = listOf("a".repeat(24), "b".repeat(6), "c".repeat(27)).joinToString(".")
        val raw = buildString {
            appendLine("12:34:56  DPM 1.5.0 pkg=com.spotify.music close=4004")
            appendLine("Authorization: Bearer secret_bearer_value_12345")
            appendLine("Bot bot_secret_token_98765")
            appendLine("Token raw_token_value_abcdef")
            appendLine("""{"access_token":"acc_secret_1","refresh_token":"ref_secret_2","token":"tok_secret_3"}""")
            appendLine("https://discord.com/oauth?code=oauth_code_1&code_verifier=ver_2&state=st_3&access_token=at_4&refresh_token=rt_5")
            appendLine("leaked=$discordLike")
        }

        val scrubbed = Logs.scrub(raw)

        // Secrets must be gone
        assertFalse(scrubbed.contains("secret_bearer_value_12345"))
        assertFalse(scrubbed.contains("bot_secret_token_98765"))
        assertFalse(scrubbed.contains("raw_token_value_abcdef"))
        assertFalse(scrubbed.contains("acc_secret_1"))
        assertFalse(scrubbed.contains("ref_secret_2"))
        assertFalse(scrubbed.contains("tok_secret_3"))
        assertFalse(scrubbed.contains("oauth_code_1"))
        assertFalse(scrubbed.contains("ver_2"))
        assertFalse(scrubbed.contains("st_3"))
        assertFalse(scrubbed.contains("at_4"))
        assertFalse(scrubbed.contains("rt_5"))
        assertFalse(scrubbed.contains(discordLike))

        // Redaction markers must be present
        assertTrue(scrubbed.contains("Authorization: [REDACTED]"))
        assertTrue(scrubbed.contains("Bot [REDACTED]"))
        assertTrue(scrubbed.contains("Token [REDACTED]"))
        assertTrue(scrubbed.contains(""""access_token":"[REDACTED]""""))
        assertTrue(scrubbed.contains(""""refresh_token":"[REDACTED]""""))
        assertTrue(scrubbed.contains(""""token":"[REDACTED]""""))
        assertTrue(scrubbed.contains("code=[REDACTED]"))
        assertTrue(scrubbed.contains("code_verifier=[REDACTED]"))
        assertTrue(scrubbed.contains("state=[REDACTED]"))
        assertTrue(scrubbed.contains("access_token=[REDACTED]"))
        assertTrue(scrubbed.contains("refresh_token=[REDACTED]"))
        assertTrue(scrubbed.contains("leaked=[REDACTED]"))

        // Non-sensitive diagnostic info must be preserved
        assertTrue(scrubbed.contains("12:34:56"))
        assertTrue(scrubbed.contains("1.5.0"))
        assertTrue(scrubbed.contains("com.spotify.music"))
        assertTrue(scrubbed.contains("4004"))
    }
}
