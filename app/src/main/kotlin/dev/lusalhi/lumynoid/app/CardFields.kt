package dev.lusalhi.lumynoid.app

import android.text.format.Formatter
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.app.connector.CONNECTOR_ARGUMENT_PREFIX
import dev.lusalhi.lumynoid.app.connector.titleFromName
import dev.lusalhi.lumynoid.core.CONNECTOR_CALL
import dev.lusalhi.lumynoid.core.ScheduleOutcome
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillPluginPart
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.userland.CARD_CHAT_WORKSPACE
import dev.lusalhi.lumynoid.userland.PACKAGE_CARD_INSTALL_WORKSPACE
import dev.lusalhi.lumynoid.userland.PACKAGE_CARD_PLAN_REGISTRY
import dev.lusalhi.lumynoid.userland.PACKAGE_LOCATION_CHAT
import dev.lusalhi.lumynoid.userland.PACKAGE_LOCATION_GLOBAL
import dev.lusalhi.lumynoid.userland.PACKAGE_LOCATION_PROJECT
import dev.lusalhi.lumynoid.userland.SHELL_EXEC_CARD
import dev.lusalhi.lumynoid.userland.SHELL_PROCESS_START_CARD
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI

/** One labelled value in a card's field group. [maxHeight] makes a long value scroll instead of being cut. */
internal data class FieldItem(
    val label: String,
    val value: String,
    val maxHeight: Dp? = null,
    /** A host shown above the full address, so the part that decides where the request goes is easy to read. */
    val domain: String? = null,
)

/** The host of an address, or null when it has none (a `mailto:` link, or text that is not an address). */
internal fun urlDomain(url: String): String? =
    try {
        URI(url.trim()).host?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

/** Which call fields stay on an approval card's face and which move to its details. Together they hold every field. */
internal data class ApprovalFieldSplit(val face: List<String>, val details: List<String>)

/** The keys an approval card shows on its face; a schedule card summarises its own keys instead. */
internal fun approvalSummaryKeys(description: UiText, scheduleSummary: ScheduleCardSummary?): Set<String> = when {
    scheduleSummary != null -> scheduleSummary.excludedCallFieldKeys()
    description.key == "skill_install" || description.key == "skill_account_pair" -> SKILL_GRANT_SUMMARY_FIELDS
    description.key == "package_plan" || description.key == "package_install" ||
        description.key == PACKAGE_CARD_PLAN_REGISTRY || description.key == PACKAGE_CARD_INSTALL_WORKSPACE -> PACKAGE_SUMMARY_FIELDS
    description.key == "package_run" -> PACKAGE_RUN_SUMMARY_FIELDS
    description.key == SHELL_EXEC_CARD -> SHELL_EXEC_SUMMARY_FIELDS
    description.key == SHELL_PROCESS_START_CARD -> SHELL_PROCESS_START_SUMMARY_FIELDS
    description.key == "package_remove" -> PACKAGE_REMOVE_SUMMARY_FIELDS
    // The first arguments of a service's tool; its card's title and risk line already name the tool and the service.
    description.key == CONNECTOR_CALL ->
        description.args.keys.filter { it.startsWith(CONNECTOR_ARGUMENT_PREFIX) }.take(CONNECTOR_FACE_FIELDS).toSet()
    else -> APPROVAL_SUMMARY_FIELDS
}

private const val CONNECTOR_FACE_FIELDS = 4
private const val CONNECTOR_SHORT_VALUE_CHARS = 300

/** Face keys in summary order, then every other argument in call order. No argument is dropped (C9). */
internal fun approvalFieldSplit(description: UiText, summaryKeys: Set<String>): ApprovalFieldSplit =
    ApprovalFieldSplit(
        face = summaryKeys.filter { it in description.args },
        details = description.args.keys.filter { it !in summaryKeys },
    )

/** The label of a call's field. An argument of a service's tool has no label of the app: its own name is made readable. */
@Composable
internal fun callFieldLabel(key: String): String {
    val label = fieldLabel(key)
    return when {
        label != 0 -> stringResource(label)
        key.startsWith(CONNECTOR_ARGUMENT_PREFIX) -> titleFromName(key.removePrefix(CONNECTOR_ARGUMENT_PREFIX))
        else -> key
    }
}

/**
 * [text] with every invisible format character (Unicode category Cf: zero-width, bidi overrides and isolates) and every
 * control character except newline and tab written as a visible `\u{HEX}`, so the approval card cannot show something
 * other than what bash receives. Only what is shown changes, never the command that runs.
 */
internal fun escapeInvisibleCharacters(text: String): String {
    val result = StringBuilder(text.length)
    var index = 0
    while (index < text.length) {
        val point = text.codePointAt(index)
        index += Character.charCount(point)
        val type = Character.getType(point)
        val hidden = type == Character.FORMAT.toInt() || (type == Character.CONTROL.toInt() && point != '\n'.code && point != '\t'.code)
        if (hidden) result.append("\\u{").append(point.toString(16).uppercase()).append('}') else result.appendCodePoint(point)
    }
    return result.toString()
}

/** The text a call field shows, with the fixed phrases for skill grants. Shared by the chat and the action log. */
@Composable
internal fun callFieldText(key: String, value: JsonPrimitive): String = when (key) {
    "skillInternet" -> stringResource(if (value.content == "true") R.string.tool_skill_public_internet else R.string.tool_skill_offline)
    "skillOfflineCommands" -> if (value.content == "[]") stringResource(R.string.tool_skill_no_offline_commands) else value.content
    "skillTotalBytes" -> value.content.toLongOrNull()?.let { bytes ->
        stringResource(R.string.tool_skill_total_bytes, Formatter.formatFileSize(LocalContext.current, bytes), bytes)
    } ?: value.content
    "skillSkippedParts" -> skippedPartsText(value.content)
    "command", "goal" -> escapeInvisibleCharacters(value.content)
    "outcome" -> ScheduleOutcome.entries.firstOrNull { it.wireName == value.content }?.let { stringResource(it.labelRes()) } ?: value.content
    "workspace" -> if (value.content == CARD_CHAT_WORKSPACE) stringResource(R.string.tool_workspace_this_chat) else value.content
    "location" -> when (value.content) {
        PACKAGE_LOCATION_GLOBAL -> stringResource(R.string.tool_location_global)
        PACKAGE_LOCATION_PROJECT -> stringResource(R.string.tool_location_project)
        PACKAGE_LOCATION_CHAT -> stringResource(R.string.tool_workspace_this_chat)
        else -> value.content
    }
    "source" -> when (value.content) {
        SkillArtifact.BUNDLED_SOURCE -> stringResource(R.string.tool_skill_source_bundled)
        SkillArtifact.LOCAL_SOURCE -> stringResource(R.string.tool_skill_source_local)
        else -> value.content
    }
    else -> if (key.startsWith(CONNECTOR_ARGUMENT_PREFIX)) escapeInvisibleCharacters(value.content) else value.content
}

/** A marketplace plan's skipped plugin parts (6.15): each known token by its label; an unknown token stays as recorded. */
@Composable
private fun skippedPartsText(tokens: String): String {
    val labels = tokens.split(',').filter { it.isNotEmpty() }.map { token ->
        when (SkillPluginPart.ofToken(token)) {
            SkillPluginPart.COMMANDS -> stringResource(R.string.tool_skill_part_commands)
            SkillPluginPart.AGENTS -> stringResource(R.string.tool_skill_part_agents)
            SkillPluginPart.HOOKS -> stringResource(R.string.tool_skill_part_hooks)
            SkillPluginPart.MCP_SERVERS -> stringResource(R.string.tool_skill_part_mcp_servers)
            SkillPluginPart.LSP_SERVERS -> stringResource(R.string.tool_skill_part_lsp_servers)
            SkillPluginPart.OUTPUT_STYLES -> stringResource(R.string.tool_skill_part_output_styles)
            null -> token
        }
    }
    return labels.joinToString(", ")
}

/** The height after which a field scrolls, or null when the value is shown whole at its natural height. */
internal fun callFieldScrollHeight(key: String, value: JsonPrimitive): Dp? = when {
    key == "skillAccountReads" || (key == "skillOfflineCommands" && value.content != "[]") -> 240.dp
    key == "source" && value.content.startsWith("https://") -> 112.dp
    key == "packages" || key == "dependencies" || key == "alsoRemoved" || key == "interpreterOrphans" -> 112.dp
    key == "arguments" || key == "stdin" || key == "command" || key == "skillFiles" -> 160.dp
    // As it is shown: an invisible character written out is longer.
    key.startsWith(CONNECTOR_ARGUMENT_PREFIX) && escapeInvisibleCharacters(value.content).length > CONNECTOR_SHORT_VALUE_CHARS -> 160.dp
    else -> null
}

/** The fields for [keys], in that order; a key the call does not carry is skipped. */
@Composable
internal fun callFieldItems(description: UiText, keys: Iterable<String>): List<FieldItem> = buildList {
    for (key in keys) {
        val value = description.args[key] ?: continue
        val text = callFieldText(key, value)
        add(
            FieldItem(
                label = callFieldLabel(key),
                value = text,
                maxHeight = callFieldScrollHeight(key, value),
                domain = if (key == "url") urlDomain(text) else null,
            ),
        )
    }
}

/** The face of a schedule card: id, timing, status, what commands may do, and the full task text, which is never cut. */
@Composable
internal fun scheduleItems(summary: ScheduleCardSummary): List<FieldItem> = buildList {
    summary.scheduleId?.let { add(FieldItem(stringResource(R.string.tool_field_schedule_id), it)) }
    summary.timing?.let { add(FieldItem(stringResource(R.string.tool_field_schedule_timing), it)) }
    summary.enabled?.let {
        add(
            FieldItem(
                stringResource(R.string.tool_field_schedule_enabled),
                stringResource(if (it) R.string.tool_schedule_status_enabled else R.string.tool_schedule_status_disabled),
            ),
        )
    }
    summary.allowShell?.let {
        add(FieldItem(stringResource(R.string.tool_field_schedule_shell), stringResource(scheduleShellRes(it))))
    }
    summary.prompt?.let { add(FieldItem(stringResource(R.string.tool_field_schedule_prompt), it)) }
}

/** A bordered group of label/value rows split by hairlines. Values are shown whole; only [FieldItem.maxHeight] ones scroll. */
@Composable
internal fun FieldGroup(items: List<FieldItem>, modifier: Modifier = Modifier) {
    if (items.isEmpty()) return
    val colors = LumynoidTheme.colors
    val shape = LumynoidShapes.commandField
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.bg)
            .border(1.dp, colors.border, shape),
    ) {
        items.forEachIndexed { index, item ->
            key(index) {
                if (index > 0) HorizontalDivider(thickness = 1.dp, color = colors.border)
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(item.label, style = MaterialTheme.typography.labelSmall, color = colors.text3)
                    item.domain?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.text,
                        )
                    }
                    if (item.maxHeight != null) {
                        SelectionContainer(
                            Modifier.fillMaxWidth().heightIn(max = item.maxHeight).verticalScroll(rememberScrollState()),
                        ) { FieldValue(item.value) }
                    } else {
                        SelectionContainer { FieldValue(item.value) }
                    }
                }
            }
        }
    }
}

@Composable
private fun FieldValue(value: String) {
    Text(value, style = LumynoidTheme.mono, color = LumynoidTheme.colors.text)
}

/** The "Show details" / "Hide details" row under a card's face. */
@Composable
internal fun DetailsToggle(expanded: Boolean, onToggle: () -> Unit) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier
            .clickable(role = Role.Button, onClick = onToggle)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            stringResource(if (expanded) R.string.tool_hide_details else R.string.tool_show_details),
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium, fontSize = 14.sp),
            color = colors.text2,
        )
        ExpandChevron(expanded, size = 16.dp, tint = colors.text3)
    }
}

/** A loader icon that turns while a call runs. */
@Composable
internal fun Spinner(size: Dp, tint: Color, modifier: Modifier = Modifier) {
    val turn = rememberInfiniteTransition(label = "spinner").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 900, easing = LinearEasing), RepeatMode.Restart),
        label = "spinner-turn",
    )
    LucideIcon(
        R.drawable.ic_lucide_loader_circle,
        contentDescription = null,
        modifier = modifier.rotate(turn.value),
        size = size,
        tint = tint,
    )
}
