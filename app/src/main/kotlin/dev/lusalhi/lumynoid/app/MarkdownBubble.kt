package dev.lusalhi.lumynoid.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import org.intellij.markdown.ast.findChildOfType
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import com.mikepenz.markdown.compose.components.MarkdownComponent
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.MarkdownAnnotator
import com.mikepenz.markdown.model.ReferenceLinkHandler
import com.mikepenz.markdown.model.ReferenceLinkHandlerImpl
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.model.rememberMarkdownState
import com.mikepenz.markdown.utils.resolveImageAlt
import com.mikepenz.markdown.utils.resolveImageLink
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getTextInNode

/**
 * The bubble's annotator (AD-9): inline HTML is kept as literal text and an image becomes a link, so nothing
 * is rendered as HTML and no image slot is ever created. Every other node keeps the library's handling.
 */
fun safeMarkdownAnnotator(
    referenceLinks: ReferenceLinkHandler,
    linkStyle: SpanStyle,
    imageTemplate: String,
): MarkdownAnnotator = markdownAnnotator(annotate = { content, child ->
    when (child.type) {
        MarkdownTokenTypes.HTML_TAG -> {
            append(child.getTextInNode(content).toString())
            true
        }
        MarkdownElementTypes.IMAGE -> {
            val link = imageLinkText(content, child, referenceLinks, linkStyle, imageTemplate)
            if (link != null) append(link) else append(child.getTextInNode(content).toString())
            true
        }
        else -> false
    }
})

internal fun imageLinkText(
    content: String,
    node: ASTNode,
    referenceLinks: ReferenceLinkHandler,
    linkStyle: SpanStyle,
    imageTemplate: String,
): AnnotatedString? {
    val url = node.resolveImageLink(content, referenceLinks) ?: return null
    val label = imageLinkLabel(node.resolveImageAlt(content), url, imageTemplate)
    return buildAnnotatedString {
        // No listener: a tap goes to LocalUriHandler, which AssistantMarkdown routes to the dialog.
        withLink(LinkAnnotation.Url(url, TextLinkStyles(style = linkStyle))) { append(label) }
    }
}

@Composable
fun AssistantMarkdown(text: String, modifier: Modifier = Modifier) {
    val platformHandler = LocalUriHandler.current
    var pendingUrl by remember { mutableStateOf<String?>(null) }
    val dialogHandler = remember {
        object : UriHandler {
            override fun openUri(uri: String) {
                pendingUrl = uri
            }
        }
    }

    val referenceLinks = remember { ReferenceLinkHandlerImpl() }
    val tokens = LumynoidTheme.colors
    val linkStyle = SpanStyle(color = tokens.text, textDecoration = TextDecoration.Underline)
    val imageTemplate = stringResource(R.string.link_image_label)
    val annotator = remember(linkStyle, imageTemplate) { safeMarkdownAnnotator(referenceLinks, linkStyle, imageTemplate) }
    val components = remember(referenceLinks, linkStyle, imageTemplate) {
        val imageComponent: MarkdownComponent = { model ->
            imageLinkText(model.content, model.node, referenceLinks, linkStyle, imageTemplate)?.let {
                Text(it, style = model.typography.text)
            }
        }
        markdownComponents(
            image = imageComponent,
            inlineImage = imageComponent,
            codeFence = { model -> CodeFence(model) },
            custom = { type, model ->
                // Raw HTML blocks show as literal source. Any other unhandled node type has nothing to show.
                if (type == MarkdownElementTypes.HTML_BLOCK) {
                    Text(model.node.getTextInNode(model.content).toString(), style = model.typography.text)
                }
            },
        )
    }

    val state = rememberMarkdownState(
        content = text,
        retainState = true,
        immediate = true,
        referenceLinkHandler = referenceLinks,
    )
    val textColor = LocalContentColor.current
    CompositionLocalProvider(LocalUriHandler provides dialogHandler) {
        Markdown(
            markdownState = state,
            colors = markdownColor(text = textColor, codeBackground = tokens.fill, inlineCodeBackground = tokens.fill),
            typography = markdownTypography(
                h1 = headingStyle(22, 28),
                h2 = headingStyle(20, 26),
                h3 = headingStyle(18, 24),
                h4 = headingStyle(16, 24),
                h5 = headingStyle(16, 24),
                h6 = headingStyle(16, 24),
                textLink = TextLinkStyles(style = linkStyle),
                code = LumynoidTheme.mono.copy(fontSize = 12.5.sp, lineHeight = 19.sp),
                inlineCode = MaterialTheme.typography.bodyLarge.copy(
                    fontFamily = LumynoidTheme.monoFamily,
                    fontSize = 14.sp,
                ),
            ),
            modifier = modifier,
            annotator = annotator,
            components = components,
        )
    }

    pendingUrl?.let { url ->
        LinkDialog(url = url, platformHandler = platformHandler, onDismiss = { pendingUrl = null })
    }
}

/** A heading in a reply: a step above its body text. The library's own sizes, up to 57 sp, are made for whole pages. */
@Composable
private fun headingStyle(size: Int, lineHeight: Int): TextStyle =
    MaterialTheme.typography.bodyLarge.copy(fontSize = size.sp, lineHeight = lineHeight.sp, fontWeight = FontWeight.SemiBold)

/** The library cuts the last content line off a fence that has no closing ```, so the end is found here. */
@Composable
private fun CodeFence(model: MarkdownComponentModel) {
    val children = model.node.children
    val first = children.indexOfFirst { it.type == MarkdownTokenTypes.EOL } + 1
    val last = children.indexOfLast { it.type != MarkdownTokenTypes.CODE_FENCE_END }
    if (first !in 1..last) return
    val code = model.content.substring(children[first].startOffset, children[last].endOffset).replaceIndent()
    val language = model.node.findChildOfType(MarkdownTokenTypes.FENCE_LANG)?.getTextInNode(model.content)?.toString()
    CodeBlock(code, language, model.typography.code)
}

@Composable
private fun CodeBlock(code: String, language: String?, style: TextStyle) {
    val colors = LumynoidTheme.colors
    val shape = LumynoidShapes.field
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
            .clip(shape)
            .background(colors.fill),
    ) {
        // The language header only appears when the fence names one.
        language?.trim()?.takeIf { it.isNotEmpty() }?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelSmall,
                color = colors.text3,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            )
            HorizontalDivider(thickness = 1.dp, color = colors.border)
        }
        Text(
            AnnotatedString(code),
            style = style.copy(color = colors.text),
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

/** The link confirmation sheet: the full address, selectable and scrollable, then Cancel or Open (AD-9). */
@Composable
private fun LinkDialog(url: String, platformHandler: UriHandler, onDismiss: () -> Unit) {
    val colors = LumynoidTheme.colors
    val openable = openableUri(url)
    var failed by remember(url) { mutableStateOf(false) }
    val domain = remember(url) { urlDomain(url) }
    LumynoidBottomSheet(onDismiss) {
        val close = LocalCloseSheet.current
        Column(Modifier.padding(top = 10.dp, bottom = 30.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LucideIcon(R.drawable.ic_lucide_external_link, contentDescription = null, size = 20.dp, tint = colors.text)
                Text(
                    stringResource(R.string.link_dialog_title),
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 26.sp),
                    color = colors.text,
                )
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(LumynoidShapes.field)
                    .background(colors.fill)
                    .heightIn(max = 240.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(14.dp),
            ) {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (domain != null) {
                            Text(
                                domain,
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.text,
                            )
                        }
                        Text(url, style = LumynoidTheme.mono, color = colors.text2)
                    }
                }
            }
            if (openable == null) {
                Text(stringResource(R.string.link_cannot_open), style = MaterialTheme.typography.bodyMedium, color = colors.error)
            } else {
                if (failed) Text(stringResource(R.string.link_no_app), style = MaterialTheme.typography.bodyMedium, color = colors.error)
                Text(stringResource(R.string.link_helper), style = MaterialTheme.typography.bodyMedium, color = colors.text2)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SecondaryButton(stringResource(R.string.link_cancel), onClick = { close(onDismiss) }, modifier = Modifier.weight(1f))
                if (openable != null) {
                    PrimaryButton(
                        stringResource(R.string.link_open),
                        onClick = {
                            try {
                                platformHandler.openUri(openable)
                                close(onDismiss)
                            } catch (_: Exception) {
                                failed = true
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}
