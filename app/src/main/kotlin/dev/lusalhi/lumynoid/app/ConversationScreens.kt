package dev.lusalhi.lumynoid.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.core.GoalStart
import dev.lusalhi.lumynoid.core.ProjectGoal
import dev.lusalhi.lumynoid.core.Conversation
import dev.lusalhi.lumynoid.core.MemoryFile
import dev.lusalhi.lumynoid.core.MemoryFileState
import dev.lusalhi.lumynoid.core.Project
import dev.lusalhi.lumynoid.core.ProjectPort
import dev.lusalhi.lumynoid.core.ProjectRuleEffect
import dev.lusalhi.lumynoid.core.ProjectToolRule
import java.text.NumberFormat
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale

/** What the screens share about the chats: which ones wait for the user, run a schedule, or are busy. */
internal class ConversationMarks(
    val waitingIds: Set<String>,
    val scheduledIds: Set<String>,
    val pendingIds: Set<String>?,
)

@Composable
internal fun ConversationsScreen(
    conversations: List<Conversation>,
    projects: List<Project>,
    marks: ConversationMarks,
    deletingProjectIds: Set<String>,
    providerConfigured: Boolean,
    onOpenProvider: () -> Unit,
    onOpen: (String) -> Unit,
    onOpenProject: (String) -> Unit,
    onNew: () -> Unit,
    onRename: (String, String) -> Unit,
    onDelete: (String) -> Unit,
    onCreateProject: (String) -> Unit,
    onRenameProject: (String, String) -> Unit,
    onDeleteProject: (String) -> Unit,
    onSchedules: () -> Unit,
    onSettings: () -> Unit,
    onBack: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val now = System.currentTimeMillis()
    val zone = ZoneId.systemDefault()
    val groups = remember(conversations, marks.waitingIds, now / 60_000) {
        groupConversations(conversations, marks.waitingIds, now, zone)
    }
    val summaries = remember(projects, conversations) { summarizeProjects(projects, conversations) }
    val projectNames = remember(projects) { projects.associate { it.id to it.name } }
    val pendingProjects = remember(conversations, marks.pendingIds) { pendingProjectIds(conversations, marks.pendingIds) }
    var actions by remember { mutableStateOf<Conversation?>(null) }
    var projectActions by remember { mutableStateOf<Project?>(null) }
    var renaming by remember { mutableStateOf<Conversation?>(null) }
    var deletingId by remember { mutableStateOf<String?>(null) }
    var renamingProjectId by remember { mutableStateOf<String?>(null) }
    var deletingProjectId by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }

    BackHandler(onBack = onBack)

    Box(Modifier.fillMaxSize().background(colors.bg)) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            LumynoidScreenHeader(
                title = stringResource(R.string.conversations_title),
                backDescription = stringResource(R.string.conversations_back),
                onBack = onBack,
                actions = {
                    LumynoidIconButton(R.drawable.ic_lucide_calendar_clock, stringResource(R.string.schedules_title), onSchedules)
                    LumynoidIconButton(R.drawable.ic_lucide_settings, stringResource(R.string.settings_title), onSettings)
                },
            )
            if (conversations.isEmpty() && projects.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (providerConfigured) {
                        Text(
                            stringResource(R.string.conversations_empty), Modifier.padding(24.dp),
                            style = MaterialTheme.typography.bodyLarge, color = colors.text2,
                        )
                    } else {
                        SetupPrompt(R.string.setup_first, onOpenProvider, Modifier.padding(24.dp))
                    }
                }
                NewProjectLink({ creating = true }, Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
            } else {
                if (!providerConfigured) SetupBanner(onOpenProvider, Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
                LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 96.dp)) {
                    if (groups.needsYou.isNotEmpty()) {
                        item(key = "needs-you-label") {
                            AnimatedRow {
                                GroupLabel(
                                    stringResource(R.string.conversations_needs_you),
                                    Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                                    color = colors.signalText,
                                )
                            }
                        }
                        items(groups.needsYou, key = { "need-" + it.id }) { c ->
                            AnimatedRow {
                                ConversationRow(
                                    conversation = c,
                                    projectName = c.projectId?.let(projectNames::get),
                                    waiting = true,
                                    scheduled = c.id in marks.scheduledIds,
                                    reserveLeading = true,
                                    now = now, zone = zone,
                                    onOpen = { onOpen(c.id) },
                                    onActions = { actions = c },
                                )
                            }
                        }
                    }
                    item(key = "projects-label") {
                        AnimatedRow {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 16.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                GroupLabel(stringResource(R.string.projects_title), Modifier.weight(1f))
                                NewProjectLink({ creating = true })
                            }
                        }
                    }
                    if (summaries.isEmpty()) {
                        item(key = "projects-empty") {
                            AnimatedRow {
                                Text(
                                    stringResource(R.string.projects_empty),
                                    Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                                    style = MaterialTheme.typography.bodyMedium, color = colors.text3,
                                )
                            }
                        }
                    }
                    items(summaries, key = { "project-" + it.project.id }) { summary ->
                        AnimatedRow {
                            ProjectRow(
                                summary = summary,
                                canResume = summary.project.id !in deletingProjectIds,
                                canOpen = summary.project.id !in deletingProjectIds,
                                now = now, zone = zone,
                                onOpen = { onOpenProject(summary.project.id) },
                                onActions = { projectActions = summary.project },
                                onResume = { onDeleteProject(summary.project.id) },
                            )
                        }
                    }
                    if (groups.today.isNotEmpty()) {
                        item(key = "today-label") {
                            AnimatedRow {
                                GroupLabel(
                                    stringResource(R.string.conversations_group_today),
                                    Modifier.padding(horizontal = 20.dp).padding(top = 20.dp, bottom = 4.dp),
                                )
                            }
                        }
                        items(groups.today, key = { "today-" + it.id }) { c ->
                            AnimatedRow {
                                ConversationRow(
                                    conversation = c, projectName = null, waiting = false,
                                    scheduled = c.id in marks.scheduledIds, reserveLeading = true,
                                    now = now, zone = zone,
                                    onOpen = { onOpen(c.id) }, onActions = { actions = c },
                                )
                            }
                        }
                    }
                    if (groups.earlier.isNotEmpty()) {
                        item(key = "earlier-label") {
                            AnimatedRow {
                                GroupLabel(
                                    stringResource(
                                        if (groups.today.isEmpty()) R.string.conversations_group_chats
                                        else R.string.conversations_group_earlier,
                                    ),
                                    Modifier.padding(horizontal = 20.dp).padding(top = 20.dp, bottom = 4.dp),
                                )
                            }
                        }
                        items(groups.earlier, key = { "earlier-" + it.id }) { c ->
                            AnimatedRow {
                                ConversationRow(
                                    conversation = c, projectName = null, waiting = false,
                                    scheduled = c.id in marks.scheduledIds, reserveLeading = true,
                                    now = now, zone = zone,
                                    onOpen = { onOpen(c.id) }, onActions = { actions = c },
                                )
                            }
                        }
                    }
                }
            }
        }
        LumynoidFab(
            stringResource(R.string.conversation_new_chat), onNew,
            Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(20.dp),
        )
    }

    ConversationDialogs(
        conversations = conversations, marks = marks,
        actions = actions, onActions = { actions = it },
        renaming = renaming, onRenaming = { renaming = it },
        deletingId = deletingId, onDeletingId = { deletingId = it },
        onRename = onRename, onDelete = onDelete,
    )
    projectActions?.let { project ->
        val canDelete = canDeleteProject(project.id, pendingProjects, deletingProjectIds)
        ActionsSheet(
            onDismiss = { projectActions = null },
            deleteLabel = stringResource(R.string.project_delete),
            deleteEnabled = canDelete,
            deleteHint = if (canDelete) null else stringResource(R.string.project_delete_busy),
            onRename = { projectActions = null; renamingProjectId = project.id },
            onDelete = { projectActions = null; deletingProjectId = project.id },
        )
    }
    renamingProjectId?.let { id -> projects.firstOrNull { it.id == id && !it.deleting } }?.let { project ->
        NameSheet(
            icon = R.drawable.ic_lucide_pencil,
            title = stringResource(R.string.project_rename_title),
            helper = null,
            label = stringResource(R.string.project_name),
            confirm = stringResource(R.string.conversation_save),
            initial = project.name,
            onConfirm = { onRenameProject(project.id, it); renamingProjectId = null },
            onDismiss = { renamingProjectId = null },
        )
    }
    deletingProjectId?.let { id -> projects.firstOrNull { it.id == id && !it.deleting } }?.let { project ->
        ConfirmSheet(
            title = stringResource(R.string.project_delete_title, project.name),
            body = stringResource(R.string.project_delete_body),
            confirm = stringResource(R.string.project_delete),
            canConfirm = canDeleteProject(project.id, pendingProjects, deletingProjectIds),
            onConfirm = { onDeleteProject(project.id); deletingProjectId = null },
            onDismiss = { deletingProjectId = null },
        )
    }
    if (creating) {
        NameSheet(
            icon = R.drawable.ic_lucide_folder_plus,
            title = stringResource(R.string.project_new),
            helper = stringResource(R.string.project_new_help),
            label = stringResource(R.string.project_name),
            confirm = stringResource(R.string.project_create),
            initial = "",
            onConfirm = { onCreateProject(it); creating = false },
            onDismiss = { creating = false },
        )
    }
}

@Composable
internal fun ProjectScreen(
    project: Project,
    conversations: List<Conversation>,
    marks: ConversationMarks,
    deletingProjectIds: Set<String>,
    providerConfigured: Boolean,
    onOpenProvider: () -> Unit,
    onOpen: (String) -> Unit,
    onNew: () -> Unit,
    onRename: (String, String) -> Unit,
    onDelete: (String) -> Unit,
    onSaveInstructions: (String, (Boolean) -> Unit) -> Unit,
    /** The project's stored rules; null until they are read, and again while a read fails. */
    rules: List<ProjectToolRule>?,
    onSetRule: (String, ProjectRuleEffect?) -> Unit,
    /** The project's notes (AD-35); null until they are read, and when they cannot be. */
    memory: MemoryTabState?,
    /** Saves an edited note against the file as the editor opened it. */
    onSaveMemory: (MemoryFile, String, MemoryFileState, (MemoryOutcome) -> Unit) -> Unit,
    onRefreshMemory: () -> Unit,
    /** The newest goal of the project (AD-35); null when it has none or it cannot be read. */
    goal: ProjectGoal?,
    onStartGoal: (String, (GoalStart?) -> Unit) -> Unit,
    onResumeGoal: (String) -> Unit,
    onStopGoal: (String) -> Unit,
    onDeleteProject: () -> Unit,
    onBack: () -> Unit,
) {
    var view by remember { mutableStateOf<ProjectView>(ProjectView.Overview) }
    val showOverview = { view = ProjectView.Overview }
    // Here, not in the page: the editor replaces the page, and closing it must show the tab it was opened from.
    var memoryTab by rememberSaveable { mutableStateOf(false) }
    val chatList = rememberLazyListState()
    AnimatedPages(view, depth = { if (it == ProjectView.Overview) 0 else 1 }) { shown ->
        when (shown) {
            is ProjectView.Memory -> MemoryEditor(
                shown.file, shown.opened,
                onSave = { draft, openedState, onResult -> onSaveMemory(shown.file, draft, openedState, onResult) },
                onClose = showOverview,
            )
            ProjectView.Goal -> GoalEditor(
                onStart = { text, onResult -> onStartGoal(text, onResult) },
                onStarted = { showOverview(); onOpen(it.goal.conversationId) },
                onClose = showOverview,
            )
            ProjectView.Instructions -> InstructionsEditor(project.instructions, onSaveInstructions, onClose = showOverview)
            ProjectView.Rules -> ProjectRulesScreen(project.name, rules, onSetRule, onBack = showOverview)
            ProjectView.Overview -> ProjectPage(
                project, conversations, marks, deletingProjectIds, providerConfigured, onOpenProvider, onOpen, onNew,
                onRename, onDelete, onEditInstructions = { view = ProjectView.Instructions }, ruleCount = rules?.size,
                onOpenRules = { view = ProjectView.Rules }, chatList, memoryTab, onMemoryTab = { memoryTab = it }, memory, onRefreshMemory,
                onEditMemory = { file, state -> view = ProjectView.Memory(file, state) },
                goal, onSetGoal = { view = ProjectView.Goal }, onResumeGoal, onStopGoal, onDeleteProject, onBack,
            )
        }
    }
}

/** What the project screen shows: the project itself, or a page it opened. */
private sealed interface ProjectView {
    data object Overview : ProjectView
    data object Instructions : ProjectView
    data object Goal : ProjectView
    data object Rules : ProjectView
    data class Memory(val file: MemoryFile, val opened: MemoryFileState) : ProjectView
}

@Composable
private fun ProjectPage(
    project: Project,
    conversations: List<Conversation>,
    marks: ConversationMarks,
    deletingProjectIds: Set<String>,
    providerConfigured: Boolean,
    onOpenProvider: () -> Unit,
    onOpen: (String) -> Unit,
    onNew: () -> Unit,
    onRename: (String, String) -> Unit,
    onDelete: (String) -> Unit,
    onEditInstructions: () -> Unit,
    ruleCount: Int?,
    onOpenRules: () -> Unit,
    chatList: LazyListState,
    memoryTab: Boolean,
    onMemoryTab: (Boolean) -> Unit,
    memory: MemoryTabState?,
    onRefreshMemory: () -> Unit,
    onEditMemory: (MemoryFile, MemoryFileState) -> Unit,
    goal: ProjectGoal?,
    onSetGoal: () -> Unit,
    onResumeGoal: (String) -> Unit,
    onStopGoal: (String) -> Unit,
    onDeleteProject: () -> Unit,
    onBack: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    LaunchedEffect(memoryTab) { if (memoryTab) onRefreshMemory() }
    val now = System.currentTimeMillis()
    val zone = ZoneId.systemDefault()
    val chats = remember(conversations) { conversations.sortedByDescending { it.lastActivityAt } }
    val pendingProjects = remember(conversations, marks.pendingIds) { pendingProjectIds(conversations, marks.pendingIds) }
    var menu by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var actions by remember { mutableStateOf<Conversation?>(null) }
    var renaming by remember { mutableStateOf<Conversation?>(null) }
    var deletingId by remember { mutableStateOf<String?>(null) }

    BackHandler(onBack = onBack)

    Box(Modifier.fillMaxSize().background(colors.bg)) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(44.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LumynoidIconButton(
                    R.drawable.ic_lucide_arrow_left, stringResource(R.string.conversations_back), onBack,
                    modifier = Modifier.offset(x = (-11).dp), iconSize = 22.dp,
                )
                Spacer(Modifier.weight(1f))
                Box {
                    LumynoidIconButton(
                        R.drawable.ic_lucide_ellipsis_vertical,
                        stringResource(R.string.project_more_actions, project.name),
                        { menu = true },
                    )
                    LumynoidMenu(expanded = menu, onDismiss = { menu = false }) {
                        LumynoidMenuItem(
                            stringResource(R.string.project_edit_instructions),
                            onClick = { menu = false; onEditInstructions() },
                            icon = R.drawable.ic_lucide_scroll_text,
                        )
                        val canDelete = canDeleteProject(project.id, pendingProjects, deletingProjectIds)
                        LumynoidMenuItem(
                            stringResource(R.string.project_delete),
                            onClick = { menu = false; deleting = true },
                            icon = R.drawable.ic_lucide_trash_2,
                            enabled = canDelete,
                            disabledReason = stringResource(R.string.project_delete_busy),
                            divider = true,
                        )
                    }
                }
            }
            Text(
                project.name,
                Modifier.padding(horizontal = 20.dp).padding(top = 8.dp, bottom = 16.dp),
                style = MaterialTheme.typography.headlineMedium,
                color = colors.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!providerConfigured) SetupBanner(onOpenProvider, Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
            LumynoidSegmented(
                options = listOf(false, true),
                selected = memoryTab,
                label = { stringResource(if (it) R.string.memory_tab_memory else R.string.memory_tab_chats) },
                onSelect = onMemoryTab,
                modifier = Modifier.padding(horizontal = 20.dp).padding(bottom = 12.dp),
            )
            AnimatedContent(
                targetState = memoryTab,
                modifier = Modifier.weight(1f),
                transitionSpec = { tabTransition(forward = targetState) },
                label = "project-tab",
            ) { showMemory ->
                if (showMemory) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                        MemoryTab(memory, onRefreshMemory, onEditMemory)
                    }
                } else LazyColumn(Modifier.fillMaxSize(), chatList, contentPadding = PaddingValues(bottom = 96.dp)) {
                    item(key = "instructions") {
                        AnimatedRow {
                            InstructionsCard(project.instructions, Modifier.padding(horizontal = 20.dp), onClick = onEditInstructions)
                        }
                    }
                    item(key = "goal") {
                        AnimatedRow {
                            GoalCard(
                                goal, canStart = providerConfigured, onSet = onSetGoal, onResume = onResumeGoal, onStop = onStopGoal,
                                onOpenChat = onOpen, modifier = Modifier.padding(horizontal = 20.dp).padding(top = 12.dp),
                            )
                        }
                    }
                    item(key = "rules") {
                        AnimatedRow {
                            SettingsRow(
                                R.drawable.ic_lucide_shield_check, stringResource(R.string.project_rules_title),
                                stringResource(R.string.project_rules_detail),
                                onClick = onOpenRules,
                                value = ruleCount?.takeIf { it > 0 }?.toString(), valueMono = true,
                            )
                        }
                    }
                    item(key = "label") {
                        AnimatedRow {
                            GroupLabel(
                                stringResource(R.string.conversations_title),
                                Modifier.padding(horizontal = 20.dp).padding(top = 24.dp, bottom = 4.dp),
                            )
                        }
                    }
                    if (chats.isEmpty()) {
                        item(key = "empty") {
                            AnimatedRow {
                                Text(
                                    stringResource(R.string.conversations_empty),
                                    Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                                    style = MaterialTheme.typography.bodyMedium, color = colors.text3,
                                )
                            }
                        }
                    }
                    items(chats, key = { it.id }) { c ->
                        AnimatedRow {
                            ConversationRow(
                                conversation = c, projectName = null,
                                waiting = c.id in marks.waitingIds, scheduled = c.id in marks.scheduledIds,
                                reserveLeading = false, now = now, zone = zone,
                                onOpen = { onOpen(c.id) }, onActions = { actions = c },
                            )
                        }
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = !memoryTab,
            modifier = Modifier.align(Alignment.BottomEnd),
            enter = fadeIn(tween(LumynoidMotion.SHORT)) + scaleIn(LumynoidMotion.snappy(), initialScale = 0.8f),
            exit = fadeOut(tween(LumynoidMotion.SHORT)) + scaleOut(tween(LumynoidMotion.SHORT), targetScale = 0.8f),
        ) {
            LumynoidFab(stringResource(R.string.project_new_conversation), onNew, Modifier.navigationBarsPadding().padding(20.dp))
        }
    }

    ConversationDialogs(
        conversations = conversations, marks = marks,
        actions = actions, onActions = { actions = it },
        renaming = renaming, onRenaming = { renaming = it },
        deletingId = deletingId, onDeletingId = { deletingId = it },
        onRename = onRename, onDelete = onDelete,
    )
    if (deleting) {
        ConfirmSheet(
            title = stringResource(R.string.project_delete_title, project.name),
            body = stringResource(R.string.project_delete_body),
            confirm = stringResource(R.string.project_delete),
            canConfirm = canDeleteProject(project.id, pendingProjects, deletingProjectIds),
            blockedHint = if (canDeleteProject(project.id, pendingProjects, deletingProjectIds)) null
                else stringResource(R.string.project_delete_busy),
            onConfirm = { deleting = false; onDeleteProject() },
            onDismiss = { deleting = false },
        )
    }
}

@Composable
private fun NewProjectLink(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = LumynoidTheme.colors
    Row(
        modifier.clickable(role = Role.Button, onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_folder_plus, contentDescription = null, size = 15.dp, tint = colors.text)
        Text(
            stringResource(R.string.project_new),
            style = MaterialTheme.typography.labelMedium, color = colors.text,
        )
    }
}

@Composable
private fun InstructionsCard(instructions: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = LumynoidTheme.colors
    val count = instructions.codePointCount(0, instructions.length)
    val number = remember { NumberFormat.getIntegerInstance() }
    Column(
        modifier.fillMaxWidth().cardButton(LumynoidShapes.card, colors.border, onClick).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LucideIcon(R.drawable.ic_lucide_scroll_text, contentDescription = null, size = 18.dp, tint = colors.text)
            Text(
                stringResource(R.string.project_instructions_title),
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = colors.text,
            )
            Text(
                "${number.format(count)} / ${number.format(ProjectPort.MAX_INSTRUCTION_CODE_POINTS)}",
                style = LumynoidTheme.mono.copy(fontSize = 12.sp),
                color = colors.text3,
            )
            LucideIcon(R.drawable.ic_lucide_chevron_right, contentDescription = null, size = 16.dp, tint = colors.text3)
        }
        Text(
            instructions.ifBlank { stringResource(R.string.project_instructions_help) },
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
            color = if (instructions.isBlank()) colors.text3 else colors.text2,
            maxLines = 5,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationRow(
    conversation: Conversation,
    projectName: String?,
    waiting: Boolean,
    scheduled: Boolean,
    reserveLeading: Boolean,
    now: Long,
    zone: ZoneId,
    onOpen: () -> Unit,
    onActions: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val actionsLabel = stringResource(R.string.conversations_more)
    val subtitle = when {
        waiting -> listOfNotNull(projectName, stringResource(R.string.chat_status_waiting)).joinToString(" · ")
        scheduled -> stringResource(R.string.conversation_scheduled_label)
        else -> null
    }
    Column {
        Row(
            Modifier.fillMaxWidth()
                .combinedClickable(
                    onClickLabel = null,
                    onLongClickLabel = actionsLabel,
                    onClick = onOpen,
                    onLongClick = onActions,
                )
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when {
                waiting -> Box(Modifier.size(8.dp).background(colors.signal, CircleShape))
                scheduled -> LucideIcon(R.drawable.ic_lucide_calendar_clock, null, size = 14.dp, tint = colors.text2)
                reserveLeading -> Spacer(Modifier.size(14.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    conversation.title.ifBlank { stringResource(R.string.conversation_untitled) },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.text,
                )
                if (subtitle != null) {
                    Text(
                        subtitle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (waiting) colors.signalText else colors.text3,
                    )
                }
            }
            Text(
                timeText(timeLabel(conversation.lastActivityAt, now, zone)),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal),
                color = colors.text3,
            )
        }
        HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = colors.border)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ProjectRow(
    summary: ProjectSummary,
    canOpen: Boolean,
    canResume: Boolean,
    now: Long,
    zone: ZoneId,
    onOpen: () -> Unit,
    onActions: () -> Unit,
    onResume: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val project = summary.project
    val actionsLabel = stringResource(R.string.project_more_actions, project.name)
    val resumeDescription = stringResource(R.string.project_resume_deletion, project.name)
    val resources = LocalContext.current.resources
    Column {
        Row(
            Modifier.fillMaxWidth()
                .then(
                    if (project.deleting) Modifier
                    else Modifier.combinedClickable(
                        enabled = canOpen,
                        onLongClickLabel = actionsLabel,
                        onClick = onOpen,
                        onLongClick = onActions,
                    ),
                )
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(36.dp).background(colors.fill, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                LucideIcon(R.drawable.ic_lucide_folder, contentDescription = null, size = 17.dp, tint = colors.text)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    project.name,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.text,
                )
                Text(
                    if (project.deleting) stringResource(R.string.project_deleting_status)
                    else resources.getQuantityString(R.plurals.project_chat_count, summary.chatCount, summary.chatCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.text3,
                )
            }
            if (project.deleting) {
                SecondaryButton(
                    stringResource(R.string.project_delete_resume), onResume,
                    Modifier.semantics { contentDescription = resumeDescription }, enabled = canResume,
                )
            } else {
                summary.lastActivityAt?.let {
                    Text(
                        timeText(timeLabel(it, now, zone)),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal),
                        color = colors.text3,
                    )
                }
            }
        }
        HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = colors.border)
    }
}

/** The label of a row's time: a clock time, "Yesterday", a weekday, or a short date, in the phone's language. */
@Composable
internal fun timeText(label: TimeLabel): String = when (label) {
    is TimeLabel.Clock -> DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).format(label.time)
    TimeLabel.Yesterday -> stringResource(R.string.conversation_time_yesterday)
    is TimeLabel.Weekday -> label.day.getDisplayName(TextStyle.SHORT, Locale.getDefault())
    is TimeLabel.Date -> DateTimeFormatter.ofPattern("d MMM", Locale.getDefault()).format(label.date)
}

/** Rename, delete and the long-press sheet for chat rows, shared by the Conversations and Project screens. */
@Composable
private fun ConversationDialogs(
    conversations: List<Conversation>,
    marks: ConversationMarks,
    actions: Conversation?,
    onActions: (Conversation?) -> Unit,
    renaming: Conversation?,
    onRenaming: (Conversation?) -> Unit,
    deletingId: String?,
    onDeletingId: (String?) -> Unit,
    onRename: (String, String) -> Unit,
    onDelete: (String) -> Unit,
) {
    fun canDelete(id: String) = canDeleteConversation(id, marks.pendingIds, marks.scheduledIds)
    actions?.let { c ->
        val scheduled = c.id in marks.scheduledIds
        val canDelete = canDelete(c.id)
        ActionsSheet(
            onDismiss = { onActions(null) },
            deleteLabel = stringResource(R.string.conversation_delete),
            deleteEnabled = canDelete,
            deleteHint = when {
                scheduled -> stringResource(R.string.conversation_delete_scheduled_hint)
                !canDelete -> stringResource(R.string.conversation_delete_busy)
                else -> null
            },
            onRename = { onActions(null); onRenaming(c) },
            onDelete = { onActions(null); onDeletingId(c.id) },
        )
    }
    renaming?.let { c ->
        NameSheet(
            icon = R.drawable.ic_lucide_pencil,
            title = stringResource(R.string.conversation_rename_title),
            helper = null,
            label = stringResource(R.string.conversation_name),
            confirm = stringResource(R.string.conversation_save),
            initial = c.title,
            onConfirm = { onRename(c.id, it); onRenaming(null) },
            onDismiss = { onRenaming(null) },
        )
    }
    deletingId?.let { id -> conversations.firstOrNull { it.id == id } }?.let { c ->
        val blockedBySchedule = c.id in marks.scheduledIds
        ConfirmSheet(
            title = stringResource(R.string.conversation_delete_title),
            body = stringResource(
                when {
                    blockedBySchedule -> R.string.conversation_delete_scheduled
                    c.projectId == null -> R.string.conversation_delete_body
                    else -> R.string.project_conversation_delete_body
                },
            ),
            confirm = stringResource(R.string.conversation_delete),
            canConfirm = canDelete(c.id),
            onConfirm = { onDelete(c.id); onDeletingId(null) },
            onDismiss = { onDeletingId(null) },
        )
    }
}

/** The full-screen instructions editor. Save stays disabled over the limit; the editor stays open when saving fails. */
@Composable
private fun InstructionsEditor(
    initial: String,
    onSave: (String, (Boolean) -> Unit) -> Unit,
    onClose: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    var draft by remember { mutableStateOf(initial) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val count = draft.codePointCount(0, draft.length)
    val overLimit = count > ProjectPort.MAX_INSTRUCTION_CODE_POINTS
    val number = remember { NumberFormat.getIntegerInstance() }
    BackHandler(enabled = !saving, onBack = onClose)

    Column(
        Modifier.fillMaxSize().background(colors.bg).statusBarsPadding().navigationBarsPadding().imePadding()
            .padding(horizontal = 20.dp),
    ) {
        Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
            LumynoidIconButton(
                R.drawable.ic_lucide_x, stringResource(R.string.conversation_cancel), onClose,
                modifier = Modifier.offset(x = (-11).dp), iconSize = 22.dp, enabled = !saving,
            )
            Spacer(Modifier.weight(1f))
            PrimaryButton(
                stringResource(R.string.conversation_save),
                onClick = {
                    if (saving || overLimit) return@PrimaryButton
                    saving = true
                    failed = false
                    onSave(draft) { saved ->
                        saving = false
                        if (saved) onClose() else failed = true
                    }
                },
                enabled = !saving && !overLimit,
            )
        }
        Text(
            stringResource(R.string.project_instructions_title),
            Modifier.padding(top = 8.dp),
            style = MaterialTheme.typography.headlineMedium,
            color = colors.text,
        )
        Text(
            stringResource(R.string.project_instructions_help),
            Modifier.padding(top = 8.dp, bottom = 16.dp),
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
            color = colors.text2,
        )
        OnboardingField(
            label = stringResource(R.string.project_instructions_label),
            value = draft,
            onValueChange = { draft = it; failed = false },
            errorText = when {
                overLimit -> stringResource(R.string.project_instructions_over_limit, ProjectPort.MAX_INSTRUCTION_CODE_POINTS)
                failed -> stringResource(R.string.project_instructions_save_failed)
                else -> null
            },
            enabled = !saving,
            minLines = 3,
            fill = true,
            modifier = Modifier.weight(1f),
        )
        Text(
            stringResource(
                R.string.project_instructions_count,
                count, ProjectPort.MAX_INSTRUCTION_CODE_POINTS,
            ),
            Modifier.padding(top = 8.dp),
            style = LumynoidTheme.mono.copy(fontSize = 12.sp),
            color = if (overLimit) colors.error else colors.text3,
        )
        Spacer(Modifier.height(16.dp))
    }
}
