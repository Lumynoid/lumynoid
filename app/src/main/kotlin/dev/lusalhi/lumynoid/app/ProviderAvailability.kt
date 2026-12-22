package dev.lusalhi.lumynoid.app

import android.os.SystemClock
import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.llm.ProviderBlock
import dev.lusalhi.lumynoid.llm.ProviderQuota
import dev.lusalhi.lumynoid.llm.RateLimitUnit
import dev.lusalhi.lumynoid.llm.RouterState
import kotlinx.coroutines.delay
import java.text.NumberFormat
import java.util.Locale

/**
 * The routing status of a provider's card: a line for [modelId], the model the card names ("Ready", "Rate limited until …"), and one
 * for each other model of the provider that is not asked now. A rejected key shows in the error colour.
 */
@Composable
internal fun ProviderStatus(providerId: String, modelId: String?, router: RouterState, style: TextStyle) {
    var now by remember(router) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val own = router.activeBlock(providerId, modelId, now)
    val others = router.otherActiveBlocks(providerId, modelId, now)
    val nextDeadline = (others.values + listOfNotNull(own)).mapNotNull { it.retryAtElapsedMillis }.minOrNull()
    if (nextDeadline != null) {
        LifecycleResumeEffect(nextDeadline) {
            now = SystemClock.elapsedRealtime()
            onPauseOrDispose {}
        }
        LaunchedEffect(nextDeadline) {
            delay((nextDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            now = SystemClock.elapsedRealtime()
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        StatusLine(own, blockText(own, now), style)
        for ((ref, block) in others) {
            StatusLine(block, stringResource(R.string.provider_status_other_model, ref.modelId, blockText(block, now)), style)
        }
    }
}

@Composable
private fun StatusLine(block: ProviderBlock?, text: String, style: TextStyle) {
    val colors = LumynoidTheme.colors
    Text(
        text,
        style = style,
        color = if (block?.reason == ProviderSwitchReason.AUTH_FAILED) colors.error else style.color.takeOrElse { colors.text2 },
    )
}

/**
 * What [block] means for the user, with the clock time a cooldown ends; "Ready" without a block. A new [now] reads the clock again,
 * as it may have been set while the app was in the background.
 */
@Composable
private fun blockText(block: ProviderBlock?, now: Long): String {
    val status = providerStatusRes(block)
    val deadline = block?.retryAtElapsedMillis ?: return stringResource(status)
    val context = LocalContext.current
    val endsAt = remember(deadline, now) { cooldownWallTime(deadline, SystemClock.elapsedRealtime(), System.currentTimeMillis()) }
    val flags = DateUtils.FORMAT_SHOW_TIME or if (DateUtils.isToday(endsAt)) 0
    else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH
    return stringResource(status, DateUtils.formatDateTime(context, endsAt, flags))
}

/** The one quota amount the active provider card shows. Null amounts were not reported. */
internal data class QuotaPick(@StringRes val label: Int, val remaining: Number?, val limit: Number?, val credits: Boolean)

/**
 * The active card's quota, in the order the app always listed them: credits first, then the first rate limit that
 * reports an amount. Null when nothing was reported.
 */
internal fun activeQuota(quota: ProviderQuota?): QuotaPick? {
    if (quota == null) return null
    quota.credits?.takeIf { it.remaining != null || it.limit != null }?.let {
        return QuotaPick(R.string.provider_quota_credits, it.remaining, it.limit, credits = true)
    }
    val limit = quota.rateLimits.firstOrNull { it.remaining != null || it.limit != null } ?: return null
    val label = when (limit.unit) {
        RateLimitUnit.REQUESTS -> R.string.provider_quota_requests
        RateLimitUnit.TOKENS -> R.string.provider_quota_tokens
        RateLimitUnit.INPUT_TOKENS -> R.string.provider_quota_input_tokens
        RateLimitUnit.OUTPUT_TOKENS -> R.string.provider_quota_output_tokens
    }
    return QuotaPick(label, limit.remaining, limit.limit, credits = false)
}

/** How full the bar is: the remaining share of the limit, when both are known and the limit is positive. */
internal fun QuotaPick.fraction(): Float? {
    val left = remaining?.toDouble() ?: return null
    val total = limit?.toDouble()?.takeIf { it > 0 } ?: return null
    return (left / total).coerceIn(0.0, 1.0).toFloat()
}

/** "Requests" on the left and "34 / 50" in mono on the right, then a 4 dp bar when both amounts are known. */
@Composable
internal fun QuotaRow(pick: QuotaPick) {
    val colors = LumynoidTheme.colors
    val locale = LocalConfiguration.current.locales[0]
    val format = remember(locale, pick.credits) {
        if (pick.credits) creditFormat(locale) else NumberFormat.getIntegerInstance(locale)
    }
    val value = when {
        pick.remaining != null && pick.limit != null ->
            stringResource(R.string.provider_quota_value, format.format(pick.remaining), format.format(pick.limit))
        pick.remaining != null -> stringResource(R.string.provider_quota_remaining_only, format.format(pick.remaining))
        else -> stringResource(R.string.provider_quota_limit_only, format.format(pick.limit))
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(pick.label), Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium, color = colors.text2,
            )
            Text(value, style = LumynoidTheme.mono.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium), color = colors.text)
        }
        pick.fraction()?.let { fraction ->
            Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(colors.fillStrong)) {
                Box(Modifier.fillMaxWidth(fraction).height(4.dp).clip(CircleShape).background(colors.signal))
            }
        }
    }
}

internal fun providerStatusRes(block: ProviderBlock?): Int = when (block?.reason) {
    ProviderSwitchReason.RATE_LIMITED -> R.string.provider_status_cooldown
    ProviderSwitchReason.QUOTA_EXHAUSTED -> R.string.provider_status_quota_exhausted
    ProviderSwitchReason.AUTH_FAILED -> R.string.provider_status_key_rejected
    ProviderSwitchReason.TOOLS_UNSUPPORTED, ProviderSwitchReason.CONTEXT_LIMIT, null -> R.string.provider_status_ready
}

internal fun cooldownWallTime(deadline: Long, elapsed: Long, wall: Long): Long {
    val remaining = (deadline - elapsed).coerceAtLeast(0L)
    return wall.coerceAtMost(Long.MAX_VALUE - remaining) + remaining
}

internal fun creditFormat(locale: Locale): NumberFormat = NumberFormat.getNumberInstance(locale).apply {
    maximumFractionDigits = 8
}
