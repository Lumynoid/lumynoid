package dev.lusalhi.lumynoid.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.core.InstalledSkill
import dev.lusalhi.lumynoid.core.SkillArtifact

/** The mono line under an installed skill: `id · source · version`, or the start of the revision digest without a version. */
internal fun skillMeta(id: String, source: String, version: String?, digest: String): String =
    "$id · $source · ${version ?: digest.take(12)}"

@Composable
private fun sourceLabel(skill: InstalledSkill): String = when (skill.installSource) {
    SkillArtifact.LOCAL_SOURCE -> stringResource(R.string.skills_source_local)
    SkillArtifact.BUNDLED_SOURCE -> stringResource(R.string.skills_source_bundled)
    else -> stringResource(R.string.skills_source_link)
}

@Composable
internal fun SkillsScreen(
    skills: List<InstalledSkill>?,
    onInstall: () -> Unit,
    onRemove: (String) -> Unit,
    onBack: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val resources = LocalContext.current.resources
    var removing by remember { mutableStateOf<String?>(null) }
    BackHandler(onBack = onBack)

    Column(Modifier.fillMaxSize().background(colors.bg).statusBarsPadding().navigationBarsPadding()) {
        LumynoidScreenHeader(
            title = stringResource(R.string.skills_title),
            backDescription = stringResource(R.string.conversations_back),
            onBack = onBack,
            actions = {
                PrimaryButton(
                    stringResource(R.string.skills_install), onInstall,
                    icon = R.drawable.ic_lucide_plus,
                )
            },
        )
        LazyColumn(Modifier.weight(1f)) {
            item(key = "intro") {
                AnimatedRow {
                    Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(
                            stringResource(R.string.skills_intro),
                            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                            color = colors.text2,
                        )
                        Row(
                            Modifier.fillMaxWidth().background(colors.fill, LumynoidShapes.card).padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                Modifier.size(36.dp).background(colors.bg, RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                LucideIcon(R.drawable.ic_lucide_file_text, contentDescription = null, size = 18.dp, tint = colors.text)
                            }
                            Column(Modifier.weight(1f)) {
                                Text(
                                    stringResource(R.string.skills_guidance_title),
                                    style = MaterialTheme.typography.titleMedium, color = colors.text,
                                )
                                Text(
                                    stringResource(R.string.skills_guidance_body),
                                    style = MaterialTheme.typography.bodyMedium, color = colors.text2,
                                )
                            }
                        }
                    }
                }
            }
            item(key = "installed-label") {
                AnimatedRow {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 24.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GroupLabel(stringResource(R.string.skills_installed), Modifier.weight(1f))
                        skills?.let {
                            Text(
                                resources.getQuantityString(R.plurals.skills_count, it.size, it.size),
                                style = MaterialTheme.typography.labelSmall, color = colors.text3,
                            )
                        }
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = colors.border)
                }
            }
            if (skills != null && skills.isEmpty()) {
                item(key = "empty") {
                    AnimatedRow {
                        Text(
                            stringResource(R.string.skills_empty),
                            Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                            style = MaterialTheme.typography.bodyMedium, color = colors.text3,
                        )
                    }
                }
            }
            items(skills.orEmpty(), key = { "skill:" + it.id }) { skill ->
                AnimatedRow {
                    SkillRow(skill, onRemove = { removing = skill.id })
                }
            }
            item(key = "footer") {
                AnimatedRow {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        LucideIcon(R.drawable.ic_lucide_info, contentDescription = null, size = 16.dp, tint = colors.text3)
                        Text(
                            stringResource(R.string.skills_footer),
                            style = MaterialTheme.typography.bodySmall, color = colors.text2,
                        )
                    }
                }
            }
        }
    }
    removing?.let { id ->
        ConfirmSheet(
            title = stringResource(R.string.skills_remove_title, id),
            body = stringResource(R.string.skills_remove_body),
            confirm = stringResource(R.string.skills_remove),
            canConfirm = true,
            onConfirm = { removing = null; onRemove(id) },
            onDismiss = { removing = null },
        )
    }
}

@Composable
private fun SkillRow(skill: InstalledSkill, onRemove: () -> Unit) {
    val colors = LumynoidTheme.colors
    var menu by remember { mutableStateOf(false) }
    Column {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(36.dp).background(colors.signal, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                LucideIcon(R.drawable.ic_lucide_puzzle, contentDescription = null, size = 18.dp, tint = colors.onSignal)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    skill.id, style = MaterialTheme.typography.titleMedium, color = colors.text,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    skillMeta(skill.id, sourceLabel(skill), skill.version, skill.digest),
                    style = LumynoidTheme.mono.copy(fontSize = 12.sp),
                    color = colors.text3,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            Box {
                LumynoidIconButton(
                    R.drawable.ic_lucide_ellipsis_vertical,
                    stringResource(R.string.skills_more_actions, skill.id),
                    { menu = true },
                )
                LumynoidMenu(expanded = menu, onDismiss = { menu = false }) {
                    LumynoidMenuItem(
                        stringResource(R.string.skills_remove),
                        onClick = { menu = false; onRemove() },
                        icon = R.drawable.ic_lucide_trash_2,
                    )
                }
            }
        }
        HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = colors.border)
    }
}
