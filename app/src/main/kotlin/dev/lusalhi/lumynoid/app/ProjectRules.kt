package dev.lusalhi.lumynoid.app

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.core.CONNECTOR_CALL
import dev.lusalhi.lumynoid.core.ProjectRuleEffect
import dev.lusalhi.lumynoid.core.ProjectRulePort
import dev.lusalhi.lumynoid.core.ProjectToolRule
import dev.lusalhi.lumynoid.core.SHELL_RULE_KEY
import dev.lusalhi.lumynoid.scheduler.ScheduleToolProvider
import kotlinx.coroutines.CancellationException
import dev.lusalhi.lumynoid.userland.PACKAGE_CARD_INSTALL_WORKSPACE
import dev.lusalhi.lumynoid.userland.PACKAGE_CARD_PLAN_REGISTRY
import dev.lusalhi.lumynoid.userland.SHELL_EXEC_CARD

/**
 * One tool a project's rule can name (AD-32). [key] is the rule key, which is the tool name except for the shell tools'
 * `shell`; [cardKey] is the key its card uses, which names its icon, because cards and rules do not share names.
 */
internal class RuleTool(val key: String, @StringRes val name: Int, val cardKey: String, val canAllow: Boolean = true)

/** Every tool that can ask for a card, in the order the project page lists them. A new asking tool needs an entry. */
internal val RULE_TOOLS = listOf(
    RuleTool(SHELL_RULE_KEY, R.string.rule_tool_shell, SHELL_EXEC_CARD),
    RuleTool("shell_replace_file", R.string.tool_replace_file, "shell_replace_file"),
    RuleTool("shell_runtime_setup", R.string.rule_tool_runtime_setup, "runtime_setup"),
    RuleTool("shell_package_plan", R.string.rule_tool_package_plan, PACKAGE_CARD_PLAN_REGISTRY),
    RuleTool("shell_package_install", R.string.rule_tool_package_install, PACKAGE_CARD_INSTALL_WORKSPACE),
    RuleTool("shell_package_remove", R.string.rule_tool_package_remove, "package_remove"),
    RuleTool("web_search", R.string.tool_web_search, "web_search"),
    RuleTool("web_read", R.string.rule_tool_web_read, "web_read"),
    RuleTool("skill_search", R.string.tool_skill_search, "skill_search"),
    RuleTool("skill_marketplace", R.string.rule_tool_skill_marketplace, "skill_marketplace"),
    RuleTool("skill_install_plan", R.string.rule_tool_skill_install_plan, "skill_install_plan"),
    RuleTool("skill_install", R.string.tool_skill_install, "skill_install"),
    RuleTool(ScheduleToolProvider.TOOL_CREATE, R.string.tool_schedule_create, ScheduleToolProvider.CARD_CREATE),
    RuleTool(ScheduleToolProvider.TOOL_UPDATE, R.string.tool_schedule_update, ScheduleToolProvider.CARD_UPDATE),
    RuleTool(ScheduleToolProvider.TOOL_DELETE, R.string.tool_schedule_delete, ScheduleToolProvider.CARD_DELETE),
    // A goal always shows its card, so Always allow is not offered (AD-35); Block keeps the agent from proposing one.
    RuleTool("goal_propose", R.string.rule_tool_goal_propose, GOAL_PROPOSE_CARD, canAllow = false),
    // One rule would cover every service, so what runs without a card is set per connector (AD-38); Block keeps them all out of a project.
    RuleTool(CONNECTOR_CALL, R.string.rule_tool_connector_call, CONNECTOR_CALL, canAllow = false),
)

/** One row of the list: a known tool, or a stored key this build has no name for, which still shows so it can be removed. */
internal data class RuleRow(val key: String, val tool: RuleTool?, val effect: ProjectRuleEffect?)

/**
 * The rows of the list: every known tool with its choice (null is Ask), then the stored keys no known tool has. [rules] null
 * means the stored rules are not known yet, so no row has a choice to show.
 */
internal fun ruleRows(rules: List<ProjectToolRule>?): List<RuleRow> {
    if (rules == null) return RULE_TOOLS.map { RuleRow(it.key, it, null) }
    val byKey = rules.associateBy { it.ruleKey }
    val known = RULE_TOOLS.map { RuleRow(it.key, it, byKey[it.key]?.effect) }
    val unknown = rules.filter { stored -> RULE_TOOLS.none { it.key == stored.ruleKey } }
        .sortedBy { it.ruleKey }
        .map { RuleRow(it.ruleKey, null, it.effect) }
    return known + unknown
}

@StringRes
internal fun ruleChoiceRes(effect: ProjectRuleEffect?): Int = when (effect) {
    null -> R.string.rule_ask
    ProjectRuleEffect.ALLOW -> R.string.rule_allow
    ProjectRuleEffect.BLOCK -> R.string.rule_block
}

@DrawableRes
private fun ruleChoiceIcon(effect: ProjectRuleEffect?): Int = when (effect) {
    null -> R.drawable.ic_lucide_circle_dashed
    ProjectRuleEffect.ALLOW -> R.drawable.ic_lucide_check
    ProjectRuleEffect.BLOCK -> R.drawable.ic_lucide_ban
}

/**
 * Stores or removes one rule of a project for the page (AD-32): [effect] null removes it. Returns false when the write failed
 * or was refused, and then the stored rule is as it was; the caller tells the user.
 */
internal suspend fun storeProjectRule(port: ProjectRulePort, projectId: String, key: String, effect: ProjectRuleEffect?): Boolean =
    try {
        if (effect == null) {
            port.removeRule(projectId, key)
            true
        } else {
            port.setRule(projectId, key, effect)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

/**
 * The tool permissions of one project (AD-32): a row per tool that can ask, with its choice, and a sheet to change it. A choice
 * is stored by [onSet] (null is Ask, which removes the rule); the list shows what is stored, so a failed write leaves the old
 * choice on screen. [rules] null means they are not known yet: no choice shows as current, and every tap is still sent.
 */
@Composable
internal fun ProjectRulesScreen(
    projectName: String,
    rules: List<ProjectToolRule>?,
    onSet: (key: String, effect: ProjectRuleEffect?) -> Unit,
    onBack: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val rows = remember(rules) { ruleRows(rules) }
    var picking by remember { mutableStateOf<String?>(null) }
    BackHandler(onBack = onBack)

    Column(Modifier.fillMaxSize().background(colors.bg).statusBarsPadding().navigationBarsPadding()) {
        LumynoidScreenHeader(
            title = stringResource(R.string.project_rules_title),
            backDescription = stringResource(R.string.conversations_back),
            onBack = onBack,
            subtitle = projectName,
        )
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Text(
                stringResource(R.string.project_rules_help),
                Modifier.padding(horizontal = 20.dp).padding(bottom = 8.dp),
                style = MaterialTheme.typography.bodyMedium, color = colors.text2,
            )
            for (row in rows) {
                val tool = row.tool
                SettingsRow(
                    icon = tool?.let { toolIcon(it.cardKey) } ?: TOOL_ICON_DEFAULT,
                    title = tool?.let { stringResource(it.name) } ?: row.key,
                    detail = "",
                    onClick = { picking = row.key },
                    value = if (rules == null) null else stringResource(ruleChoiceRes(row.effect)),
                    valueColor = when (row.effect) {
                        ProjectRuleEffect.ALLOW -> colors.signalText
                        ProjectRuleEffect.BLOCK -> colors.error
                        null -> colors.text3
                    },
                )
            }
        }
    }

    val open = rows.firstOrNull { it.key == picking }
    if (open != null) {
        RuleChoiceSheet(
            title = open.tool?.let { stringResource(it.name) } ?: open.key,
            current = open.effect,
            known = rules != null,
            canAllow = open.tool?.canAllow ?: true,
            // Always sent: an earlier write may still be pending, and the page may not know what is stored.
            onChoose = { effect ->
                picking = null
                onSet(open.key, effect)
            },
            onDismiss = { picking = null },
        )
    }
}

/** The choices the sheet of one tool offers: Ask, Always allow unless the tool's card always shows, and Block. */
internal fun ruleChoices(canAllow: Boolean): List<ProjectRuleEffect?> =
    if (canAllow) listOf(null, ProjectRuleEffect.ALLOW, ProjectRuleEffect.BLOCK) else listOf(null, ProjectRuleEffect.BLOCK)

/** Ask, Always allow and Block for one tool, the stored one checked. Tapping one applies it and closes. */
@Composable
private fun RuleChoiceSheet(
    title: String,
    current: ProjectRuleEffect?,
    /** False while the stored rules are not known: then no choice is marked as current. */
    known: Boolean,
    canAllow: Boolean,
    onChoose: (ProjectRuleEffect?) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    LumynoidBottomSheet(onDismiss) {
        val close = LocalCloseSheet.current
        Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 26.sp),
                color = colors.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Column(Modifier.selectableGroup()) {
                for (choice in ruleChoices(canAllow)) {
                    val active = known && choice == current
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(selected = active, role = Role.RadioButton) { close { onChoose(choice) } }
                            .padding(vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        LucideIcon(
                            ruleChoiceIcon(choice), contentDescription = null, size = 20.dp,
                            tint = if (choice == ProjectRuleEffect.BLOCK) colors.error else colors.text,
                        )
                        Text(
                            stringResource(ruleChoiceRes(choice)), Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium, color = colors.text,
                        )
                        if (active) LucideIcon(R.drawable.ic_lucide_check, contentDescription = null, size = 18.dp, tint = colors.signal)
                    }
                }
            }
        }
    }
}
