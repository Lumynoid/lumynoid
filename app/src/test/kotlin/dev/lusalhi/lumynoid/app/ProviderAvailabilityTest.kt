package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.llm.ProviderBlock
import dev.lusalhi.lumynoid.llm.ProviderQuota
import dev.lusalhi.lumynoid.llm.RouterState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ProviderAvailabilityTest {
    @Test
    fun cardsShowTheCurrentBlockAndCooldownExpiresAtTheDisplayedTime() {
        val cooldown = ProviderBlock(ProviderSwitchReason.RATE_LIMITED, 30_000)
        val snapshot = RouterState(
            blocks = mapOf(ModelRef("limited", "m") to cooldown, ModelRef("empty", "m") to ProviderBlock(ProviderSwitchReason.QUOTA_EXHAUSTED)),
            quota = mapOf("rejected" to ProviderQuota(checkBlock = ProviderBlock(ProviderSwitchReason.AUTH_FAILED))),
        )
        fun status(provider: String, now: Long = 10_000L) = providerStatusRes(snapshot.activeBlock(provider, "m", now))

        assertEquals(R.string.provider_status_ready, status("unknown"))
        assertEquals(R.string.provider_status_key_rejected, status("rejected"))
        assertEquals(R.string.provider_status_quota_exhausted, status("empty"))
        assertEquals(R.string.provider_status_cooldown, status("limited", 29_999))
        assertEquals(R.string.provider_status_ready, status("limited", 30_000))
        assertEquals(1_020_000L, cooldownWallTime(30_000, 10_000, 1_000_000))
        assertEquals(1_020_000L, cooldownWallTime(30_000, 20_000, 1_010_000))
    }

    @Test
    fun aBlockOfAnotherModelIsListedApartUntilItEnds() {
        val limited = ModelRef("p", "limited")
        val snapshot = RouterState(blocks = mapOf(
            limited to ProviderBlock(ProviderSwitchReason.RATE_LIMITED, 30_000),
            ModelRef("other", "limited") to ProviderBlock(ProviderSwitchReason.QUOTA_EXHAUSTED),
        ))
        assertNull(snapshot.activeBlock("p", "shown", 10_000))
        assertNull(snapshot.activeBlock("p", null, 10_000))
        assertEquals(setOf(limited), snapshot.otherActiveBlocks("p", "shown", 10_000).keys)
        assertTrue(snapshot.otherActiveBlocks("p", "limited", 10_000).isEmpty())
        assertTrue(snapshot.otherActiveBlocks("p", "shown", 30_000).isEmpty())
    }

    @Test
    fun creditFormattingKeepsFractionalBalancesAndUsesTheCurrentLocale() {
        val us = creditFormat(Locale.US)
        assertEquals("0.0125", us.format(0.0125))
        assertEquals("0", us.format(0.0))
        assertEquals("12,5", creditFormat(Locale.GERMANY).format(12.5))
    }
}
