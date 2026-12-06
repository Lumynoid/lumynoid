package dev.lusalhi.lumynoid.app

import android.os.SystemClock
import android.text.format.DateUtils
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.llm.ProviderBlock
import dev.lusalhi.lumynoid.llm.RateLimitUnit
import dev.lusalhi.lumynoid.llm.RouterState
import kotlinx.coroutines.delay
import java.text.NumberFormat
import java.util.Locale

@Composable
internal fun ProviderAvailability(providerId: String, router: RouterState) {
    val quota = router.quota[providerId]
    val chatBlock = router.blocks[providerId]
    val checkBlock = quota?.checkBlock
    var now by remember(chatBlock, checkBlock) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val block = router.activeBlock(providerId, now)
    val deadline = block?.retryAtElapsedMillis
    if (deadline != null) {
        LifecycleResumeEffect(deadline) {
            now = SystemClock.elapsedRealtime()
            onPauseOrDispose {}
        }
        LaunchedEffect(deadline) {
            delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            now = SystemClock.elapsedRealtime()
        }
    }
    val status = providerStatusRes(block)
    val text = if (deadline == null) stringResource(status) else {
        val context = LocalContext.current
        val endsAt = remember(deadline, now) {
            cooldownWallTime(deadline, SystemClock.elapsedRealtime(), System.currentTimeMillis())
        }
        val flags = DateUtils.FORMAT_SHOW_TIME or if (DateUtils.isToday(endsAt)) 0
        else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH
        stringResource(status, DateUtils.formatDateTime(context, endsAt, flags))
    }
    Text(
        text,
        color = if (block == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
    )
    if (quota == null) return

    val locale = LocalConfiguration.current.locales[0]
    quota.credits?.let { credits ->
        val format = remember(locale) { creditFormat(locale) }
        ProviderQuotaLine(R.string.provider_quota_credits, credits.remaining, credits.limit, format)
    }
    if (quota.rateLimits.isNotEmpty()) {
        val format = remember(locale) { NumberFormat.getIntegerInstance(locale) }
        for (limit in quota.rateLimits) {
            val label = when (limit.unit) {
                RateLimitUnit.REQUESTS -> R.string.provider_quota_requests
                RateLimitUnit.TOKENS -> R.string.provider_quota_tokens
                RateLimitUnit.INPUT_TOKENS -> R.string.provider_quota_input_tokens
                RateLimitUnit.OUTPUT_TOKENS -> R.string.provider_quota_output_tokens
            }
            ProviderQuotaLine(label, limit.remaining, limit.limit, format)
        }
    }
}

@Composable
private fun ProviderQuotaLine(labelRes: Int, remaining: Number?, limit: Number?, format: NumberFormat) {
    val label = stringResource(labelRes)
    val text = when {
        remaining != null && limit != null -> stringResource(
            R.string.provider_quota_remaining_and_limit, label, format.format(remaining), format.format(limit),
        )
        remaining != null -> stringResource(R.string.provider_quota_remaining, label, format.format(remaining))
        limit != null -> stringResource(R.string.provider_quota_limit, label, format.format(limit))
        else -> return
    }
    Text(text, style = MaterialTheme.typography.bodySmall)
}

internal fun providerStatusRes(block: ProviderBlock?): Int = when (block?.reason) {
    ProviderSwitchReason.RATE_LIMITED -> R.string.provider_status_cooldown
    ProviderSwitchReason.QUOTA_EXHAUSTED -> R.string.provider_status_quota_exhausted
    ProviderSwitchReason.AUTH_FAILED -> R.string.provider_status_key_rejected
    ProviderSwitchReason.TOOLS_UNSUPPORTED, null -> R.string.provider_status_ready
}

internal fun cooldownWallTime(deadline: Long, elapsed: Long, wall: Long): Long {
    val remaining = (deadline - elapsed).coerceAtLeast(0L)
    return wall.coerceAtMost(Long.MAX_VALUE - remaining) + remaining
}

internal fun creditFormat(locale: Locale): NumberFormat = NumberFormat.getNumberInstance(locale).apply {
    maximumFractionDigits = 8
}
