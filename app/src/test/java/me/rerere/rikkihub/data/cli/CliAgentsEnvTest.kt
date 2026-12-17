package me.rerere.rikkihub.data.cli

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CliAgentsEnvTest {

    @Test
    fun agyCompactOverrideRespectsTheModelsWindowAndAcpVersion() {
        val old = AcpAgentInfo(
            name = "agy", version = "1.5.31", loadSession = true, resume = true, close = true,
            imagePrompts = true, authMethods = emptyList(), agySystemPromptAppend = true, compactOverride = "80%",
        )
        assertNull(old.compactThreshold(1_048_576))
        val current = old.copy(version = "1.5.32")
        assertEquals(838_860, current.compactThreshold(1_048_576))
        assertEquals(160_000, current.compactThreshold(200_000))
        assertEquals(983_040, current.copy(compactOverride = "100%").compactThreshold(1_048_576))
        assertEquals(100_500, current.copy(compactOverride = "100.5k").compactThreshold())
        assertEquals(100_000, current.copy(compactOverride = "0.10m").compactThreshold())
        assertEquals(700_000, current.copy(compactOverride = "700000").compactThreshold())
        assertEquals(800_000, current.copy(compactOverride = "800K").compactThreshold())
        assertEquals(500_000, current.copy(compactOverride = "0.5M").compactThreshold())
        assertNull(current.copy(compactOverride = "800K").compactThreshold(200_000))
        assertNull(current.copy(version = "unknown").compactThreshold())
        assertNull(current.copy(compactOverride = null).compactThreshold())
    }

    @Test
    fun invalidCompactThresholdDoesNotBecomeANativeOverride() {
        for (value in listOf("", "-1", "0%", "0", "1.2", "101%", "2M", "1e5", "NaN", "Infinity", "80% extra")) {
            assertNull(value, CliAgent.parseAgyCompactThreshold(value))
        }
        assertEquals(1_048_576, CliAgent.parseAgyCompactThreshold("100%"))
    }

    @Test
    fun `isAllowedEnvName rejects all reserved env names including injection hazards`() {
        val reserved = listOf(
            "HOME",
            "PATH",
            "LD_PRELOAD",
            "LD_LIBRARY_PATH",
            "TERM",
            "BASH_ENV",
            "ENV",
            "NODE_OPTIONS",
            "PYTHONPATH",
            "PYTHONSTARTUP",
            "PERL5OPT",
            "RUBYOPT",
            "ZDOTDIR",
            "CDPATH",
            "IFS",
        )
        for (name in reserved) {
            assertFalse("Expected reserved env name $name to be rejected", CliAgent.isAllowedEnvName(name))
        }
    }

    @Test
    fun `isAllowedEnvName rejects PROOT_ prefix and invalid identifiers`() {
        assertFalse(CliAgent.isAllowedEnvName("PROOT_TMP_DIR"))
        assertFalse(CliAgent.isAllowedEnvName("PROOT_NO_SECCOMP"))
        assertFalse(CliAgent.isAllowedEnvName(""))
        assertFalse(CliAgent.isAllowedEnvName("1INVALID"))
        assertFalse(CliAgent.isAllowedEnvName("BAD-NAME"))
    }

    @Test
    fun `isAllowedEnvName allows valid custom env names and is case-sensitive`() {
        assertTrue(CliAgent.isAllowedEnvName("MY_API_KEY"))
        assertTrue(CliAgent.isAllowedEnvName("ANTHROPIC_BASE_URL"))
        assertTrue(CliAgent.isAllowedEnvName("_CUSTOM_FLAG"))
        assertTrue(CliAgent.isAllowedEnvName("bash_env"))
    }
}
