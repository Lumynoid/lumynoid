package dev.lusalhi.lumynoid.app

import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.core.ApprovalDecision

private val SETUP_KEYS = setOf("runtime_setup", "glibc_setup")

/**
 * The first pending Linux-setup approval whose sheet has not been shown yet. [shownIds] holds approval ids (not event
 * ids), so dismissing the sheet never brings it back for the same approval. An expired or resolved card is not offered.
 */
internal fun setupSheetApproval(
    rows: List<ChatRow>,
    deadlines: Map<String, Long>,
    now: Long,
    shownIds: Collection<String>,
): ChatRow.Approval? = rows.firstNotNullOfOrNull { row ->
    (row as? ChatRow.Approval)?.takeIf {
        it.event.approval.call.description.key in SETUP_KEYS &&
            it.event.approval.id !in shownIds &&
            it.canDecide(deadlines[it.event.id], now)
    }
}

/** The download size an approval card names, or null when it names none; a missing figure is never guessed. */
internal fun setupDownloadBytes(row: ChatRow.Approval): Long? =
    row.event.approval.call.description.args["sizeBytes"]?.content?.toLongOrNull()?.takeIf { it > 0 }

/**
 * A one-time offer to set up the Linux workspace. It reuses the card's own decision path: Download approves and
 * Not now declines. Swiping it away or pressing Back only hides it; the card stays pending in the chat.
 */
@Composable
internal fun WorkspaceSetupSheet(
    row: ChatRow.Approval,
    onDecision: (ApprovalDecision) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val context = LocalContext.current
    val approval = row.event.approval
    val description = approval.call.description
    val size = setupDownloadBytes(row)?.let { Formatter.formatShortFileSize(context, it) }
    var showDetails by rememberSaveable { mutableStateOf(false) }
    LumynoidBottomSheet(onDismiss) {
        Column(Modifier.padding(top = 10.dp, bottom = 30.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.setup_sheet_title),
                    style = MaterialTheme.typography.headlineMedium.copy(fontSize = 22.sp, lineHeight = 28.sp, letterSpacing = (-0.22).sp),
                    color = colors.text,
                )
                Text(
                    stringResource(R.string.setup_sheet_body),
                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp),
                    color = colors.text2,
                )
            }
            Column {
                HorizontalDivider(thickness = 1.dp, color = colors.border)
                if (size != null) {
                    Fact(R.drawable.ic_lucide_hard_drive_download, stringResource(R.string.setup_sheet_fact_download, size))
                }
                Fact(R.drawable.ic_lucide_moon, stringResource(R.string.setup_sheet_fact_idle))
                Fact(R.drawable.ic_lucide_lock, stringResource(R.string.setup_sheet_fact_fingerprint))
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DetailsToggle(showDetails) { showDetails = !showDetails }
                if (showDetails) {
                    val riskRes = riskLabelRes(approval.risk, description.key)
                    val items = buildList {
                        addAll(callFieldItems(description, description.args.keys))
                        if (riskRes != null) add(FieldItem(stringResource(R.string.tool_field_risk), stringResource(riskRes)))
                    }
                    FieldGroup(items)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PrimaryButton(
                    text = if (size != null) stringResource(R.string.setup_sheet_download, size) else stringResource(R.string.setup_sheet_download_plain),
                    onClick = { onDecision(ApprovalDecision.APPROVE) },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                )
                TextButton(
                    onClick = { onDecision(ApprovalDecision.DENY) },
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.text),
                ) {
                    Text(
                        stringResource(R.string.setup_sheet_not_now),
                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                    )
                }
            }
        }
    }
}

@Composable
private fun Fact(@DrawableRes icon: Int, text: String) {
    val colors = LumynoidTheme.colors
    Column {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LucideIcon(icon, contentDescription = null, size = 17.dp, tint = colors.text)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = colors.text)
        }
        HorizontalDivider(thickness = 1.dp, color = colors.border)
    }
}
