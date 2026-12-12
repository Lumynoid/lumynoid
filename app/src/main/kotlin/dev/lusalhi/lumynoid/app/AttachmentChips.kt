package dev.lusalhi.lumynoid.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * The files of a message as small chips: in the composer with a remove button ([onRemove] set), and in the sent bubble without
 * one (a file cannot be previewed or taken back after it was sent, AD-33). A chip shows the name the user picked, as text only.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AttachmentChips(names: List<String>, modifier: Modifier = Modifier, onRemove: ((Int) -> Unit)? = null) {
    val colors = LumynoidTheme.colors
    val shape = RoundedCornerShape(12.dp)
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        names.forEachIndexed { index, name ->
            Row(
                Modifier.clip(shape).background(colors.fillStrong).padding(start = 10.dp, end = if (onRemove == null) 10.dp else 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LucideIcon(R.drawable.ic_lucide_file_text, contentDescription = null, size = 14.dp, tint = colors.text2)
                Text(
                    name,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 180.dp).padding(vertical = 6.dp),
                )
                if (onRemove != null) {
                    val label = stringResource(R.string.chat_attach_remove, name)
                    Row(
                        Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClickLabel = label) { onRemove(index) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) { LucideIcon(R.drawable.ic_lucide_x, label, size = 14.dp, tint = colors.text2) }
                }
            }
        }
    }
}
