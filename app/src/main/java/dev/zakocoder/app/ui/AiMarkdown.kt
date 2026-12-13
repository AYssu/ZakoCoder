package dev.zakocoder.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.material3.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.TextUnit
import dev.zakocoder.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.withContext
import org.commonmark.ext.gfm.tables.*
import org.commonmark.node.*
import org.commonmark.parser.Parser

/** Parses text only. No HTML engine, image loader, network, or execution path. */
internal object AiMarkdownDocument {
    fun parse(text: String): Node {
        require(text.length <= AiTextPages.MARKDOWN_LIMIT)
        val parsed = Parser.builder().extensions(listOf(TablesExtension.create())).build().parse(text)
        var count = 0
        val pending = java.util.ArrayDeque<Node>().apply { add(parsed) }
        while (pending.isNotEmpty()) {
            val node = pending.removeLast()
            if (++count > 600) return Document().apply { appendChild(org.commonmark.node.Paragraph().apply { appendChild(org.commonmark.node.Text(text)) }) }
            children(node).forEach(pending::add)
        }
        return parsed
    }
    fun externalLink(value: String): Boolean = try {
        val uri = java.net.URI(value)
        uri.scheme?.lowercase() in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.rawUserInfo == null
    } catch (_: Exception) { false }
    fun children(node: Node): List<Node> = buildList {
        var child = node.firstChild
        while (child != null) { add(child); child = child.next }
    }
}

@OptIn(FlowPreview::class)
@Composable
internal fun AiMarkdown(
    text: String,
    projectId: String? = null,
    onOpenProjectPath: ((String) -> Unit)? = null,
    streaming: Boolean = false,
    onReadingInteraction: () -> Unit = {},
    bodyFontSize: TextUnit = 12.sp,
    revealRequest: String? = null,
    onLink: (String) -> Unit,
) {
    val preview = remember(text) { AiTextPages.preview(text) }
    val sourceLimited = preview.length < text.length
    var document by remember { mutableStateOf(AiMarkdownCache.get(preview)) }
    val selection = rememberSelectionState()
    var heldDocument by remember { mutableStateOf<Node?>(null) }
    var heldLength by remember { mutableIntStateOf(0) }
    var pressed by remember { mutableStateOf(false) }
    val selected = selection.selectedTexts.isNotEmpty()
    val readingInteraction by rememberUpdatedState(onReadingInteraction)
    val latestDocument by rememberUpdatedState(document)
    val latestLength by rememberUpdatedState(text.length)
    val latestSelected by rememberUpdatedState(selected)
    // Keep native selectable nodes and their text stable from down through Copy/dismiss.
    // Receiving and parsing continue; only the displayed document is temporarily held.
    LaunchedEffect(pressed, selected) {
        if (selected) readingInteraction()
        if (!pressed && !selected) heldDocument = null
    }
    LaunchedEffect(revealRequest) {
        if (revealRequest != null) { selection.clear(); heldDocument = null; pressed = false }
    }
    var fullTextLength by rememberSaveable { mutableStateOf<Int?>(null) }
    val current by rememberUpdatedState(preview)
    LaunchedEffect(Unit) {
        // Parsing is decoupled from the display frame clock and never runs on the UI thread.
        snapshotFlow { current.take(AiTextPages.MARKDOWN_LIMIT) }.sample(64).onStart { emit(current.take(AiTextPages.MARKDOWN_LIMIT)) }.distinctUntilChanged().conflate().collect { source ->
            document = withContext(Dispatchers.Default) { AiMarkdownCache.parse(source) }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (sourceLimited) {
            Text(stringResource(R.string.ai_markdown_partial, preview.length, text.length),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            WorkbenchSecondaryButton(onClick = { onReadingInteraction(); fullTextLength = text.length }) { Text(stringResource(R.string.ai_full_text_open)) }
        }
        SelectionContainer(state = selection, modifier = Modifier
            .pointerInput(selection) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    if (!latestSelected) { heldDocument = latestDocument; heldLength = latestLength }
                    pressed = true
                    try {
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val pointer = event.changes.firstOrNull { it.id == down.id }
                        } while (pointer?.pressed == true)
                    } finally { pressed = false }
                }
            }) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    (heldDocument ?: document)?.let { root ->
                        val blocks = AiMarkdownDocument.children(root)
                        val live = LocalTextArrival.current && heldDocument == null
                        blocks.forEachIndexed { index, block -> key(index, block.javaClass) {
                            ProcessArrival(live) {
                                CompositionLocalProvider(LocalTextArrival provides (live && index == blocks.lastIndex)) {
                                    MarkdownBlock(block, onLink, 0, projectId, onOpenProjectPath, streaming, sourceLimited, onReadingInteraction, bodyFontSize)
                                }
                            }
                        } }
                    }
            }
        }
        if (selected && heldDocument != null && text.length != heldLength) {
            WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { selection.clear(); heldDocument = null; readingInteraction() }) {
                Text(stringResource(R.string.ai_latest))
            }
        }
        if (sourceLimited) {
            WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { onReadingInteraction(); fullTextLength = text.length }) { Text(stringResource(R.string.ai_full_text_open)) }
        }
    }
    fullTextLength?.let { length ->
        val snapshot = remember(length) { text.take(length) }
        AiFullText(snapshot) { fullTextLength = null }
    }
}

@Composable
private fun MarkdownBlock(node: Node, onLink: (String) -> Unit, depth: Int, projectId: String?, onOpenProjectPath: ((String) -> Unit)?, streaming: Boolean,
    sourceLimited: Boolean, onReadingInteraction: () -> Unit, bodyFontSize: TextUnit) {
    if (depth > 16) return
    val children = AiMarkdownDocument.children(node)
    when (node) {
        is Heading -> SelectableMarkdownText(inline(node, onLink, projectId, onOpenProjectPath), fontWeight = FontWeight.SemiBold,
            fontSize = (bodyFontSize.value + when (node.level) { 1 -> 6; 2 -> 3; else -> 1 }).sp, lineHeight = (bodyFontSize.value + 10).sp,
            inlineCodeBackground = MaterialTheme.colorScheme.surfaceContainerHigh)
        is org.commonmark.node.Paragraph -> SelectableMarkdownText(inline(node, onLink, projectId, onOpenProjectPath), fontSize = bodyFontSize, lineHeight = bodyFontSize * 1.5f,
            inlineCodeBackground = MaterialTheme.colorScheme.surfaceContainerHigh)
        is FencedCodeBlock -> CodeBlock(node.literal, node.info.orEmpty().substringBefore(' ').take(40), streaming, sourceLimited, onReadingInteraction)
        is IndentedCodeBlock -> CodeBlock(node.literal, "", streaming, sourceLimited, onReadingInteraction)
        is BlockQuote -> Row(Modifier.fillMaxWidth()) {
            Surface(Modifier.width(3.dp).heightIn(min = 30.dp), color = MaterialTheme.colorScheme.primary) { }
            Column(Modifier.padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                children.forEach { MarkdownBlock(it, onLink, depth + 1, projectId, onOpenProjectPath, streaming, sourceLimited, onReadingInteraction, bodyFontSize) }
            }
        }
        is BulletList, is OrderedList -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            children.forEachIndexed { index, item -> Row {
                Text(if (node is OrderedList) "${node.markerStartNumber + index}." else "•", Modifier.widthIn(min = 26.dp).padding(end = 8.dp), fontSize = bodyFontSize)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    AiMarkdownDocument.children(item).forEach { MarkdownBlock(it, onLink, depth + 1, projectId, onOpenProjectPath, streaming, sourceLimited, onReadingInteraction, bodyFontSize) }
                }
            } }
        }
        is ThematicBreak -> HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        is TableBlock -> {
            val rows = children.flatMap { AiMarkdownDocument.children(it) }.map { row ->
                AiMarkdownDocument.children(row).map { cell ->
                    inline(cell, onLink, projectId, onOpenProjectPath) to (cell is TableCell && cell.isHeader)
                }
            }
            val scroll = rememberScrollState()
            val widths = (0 until (rows.maxOfOrNull { it.size } ?: 0)).map { column ->
                val units = rows.mapNotNull { it.getOrNull(column)?.first?.text }.maxOfOrNull { value ->
                    value.lineSequence().maxOfOrNull { line -> line.take(256).sumOf { if (it.code > 255) 2 else 1 } } ?: 0
                } ?: 0
                (units * 7 + 20).coerceIn(64, 200).dp
            }
            Column(Modifier.fillMaxWidth()) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val extra = if (widths.isNotEmpty()) ((maxWidth - widths.fold(0.dp) { a, b -> a + b }) / widths.size).coerceAtLeast(0.dp) else 0.dp
                    Column(Modifier.horizontalScroll(scroll)) {
                        rows.forEach { row -> Row(Modifier.height(IntrinsicSize.Min)) {
                            row.forEachIndexed { index, (text, header) ->
                                Surface(modifier = Modifier.width(widths[index] + extra).fillMaxHeight(),
                                    border = BorderStroke(.5.dp, MaterialTheme.colorScheme.outlineVariant),
                                    color = if (header) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surface) {
                                    SelectableMarkdownText(text, Modifier.fillMaxWidth().padding(8.dp), fontSize = bodyFontSize, lineHeight = (bodyFontSize.value + 7).sp,
                                        fontWeight = if (header) FontWeight.SemiBold else null,
                                        inlineCodeBackground = MaterialTheme.colorScheme.surfaceContainerHigh)
                                }
                            }
                        } }
                    }
                }
                if (scroll.maxValue > 0) Text(stringResource(R.string.ai_table_scroll_hint),
                    Modifier.padding(top = 4.dp), fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        is HtmlBlock -> Text(node.literal, fontFamily = FontFamily.Monospace, fontSize = bodyFontSize)
        else -> children.forEach { MarkdownBlock(it, onLink, depth + 1, projectId, onOpenProjectPath, streaming, sourceLimited, onReadingInteraction, bodyFontSize) }
    }
}

@Composable
private fun inline(node: Node, onLink: (String) -> Unit, projectId: String?, onOpenProjectPath: ((String) -> Unit)?): AnnotatedString {
    val colors = MaterialTheme.colorScheme
    val linkAction = rememberUpdatedState(onLink)
    val pathAction = rememberUpdatedState(onOpenProjectPath)
    // New AST nodes must not change the identity of otherwise unchanged link annotations:
    // Compose releases the native selection when its AnnotatedString changes.
    val projectListener = remember { LinkInteractionListener { link ->
        (link as? LinkAnnotation.Clickable)?.tag?.let { pathAction.value?.invoke(it.removePrefix("project:")) }
    } }
    val externalListener = remember { LinkInteractionListener { link ->
        (link as? LinkAnnotation.Clickable)?.tag?.let { linkAction.value(it) }
    } }
    return remember(node, colors, projectId, onOpenProjectPath != null) { buildAnnotatedString {
        fun projectLink(label: String, relative: String) {
            withLink(LinkAnnotation.Clickable("project:$relative",
                TextLinkStyles(SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline)),
                projectListener)) { append(label) }
        }
        fun appendReferences(value: String, whole: Boolean = false) {
            val resolved = if (whole && onOpenProjectPath != null) AiProjectPaths.resolve(value, projectId) else null
            if (resolved != null) { projectLink(value, resolved); return }
            val references = if (onOpenProjectPath != null) AiProjectPaths.references(value, projectId) else emptyList()
            var offset = 0
            references.forEach { reference ->
                append(value.substring(offset, reference.start))
                projectLink(value.substring(reference.start, reference.end), reference.relative)
                offset = reference.end
            }
            append(value.substring(offset))
        }
        fun appendNode(current: Node, depth: Int, allowPaths: Boolean = true) {
            if (depth > 32) return
            when (current) {
                is org.commonmark.node.Text -> if (allowPaths) appendReferences(current.literal) else append(current.literal)
                is Code -> {
                    pushStringAnnotation(INLINE_CODE_ANNOTATION, "")
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace, color = colors.primary)) {
                        if (allowPaths) appendReferences(current.literal, whole = true) else append(current.literal)
                    }
                    pop()
                }
                is SoftLineBreak -> append(" ")
                is HardLineBreak -> append("\n")
                is HtmlInline -> append(current.literal)
                is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { AiMarkdownDocument.children(current).forEach { appendNode(it, depth + 1, allowPaths) } }
                is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { AiMarkdownDocument.children(current).forEach { appendNode(it, depth + 1, allowPaths) } }
                is Link -> {
                    val relative = if (onOpenProjectPath != null) AiProjectPaths.resolve(current.destination, projectId) else null
                    val target = if (AiMarkdownDocument.externalLink(current.destination)) current.destination else null
                    if (relative != null || target != null) withLink(LinkAnnotation.Clickable(relative ?: target!!,
                        TextLinkStyles(SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline)),
                        if (relative != null) projectListener else externalListener)) {
                        AiMarkdownDocument.children(current).forEach { appendNode(it, depth + 1, false) }
                    } else AiMarkdownDocument.children(current).forEach { appendNode(it, depth + 1, false) }
                }
                is Image -> { append("["); AiMarkdownDocument.children(current).forEach { appendNode(it, depth + 1, allowPaths) }; append("]") }
                else -> AiMarkdownDocument.children(current).forEach { appendNode(it, depth + 1, allowPaths) }
            }
        }
        AiMarkdownDocument.children(node).forEach { appendNode(it, 0) }
    } }
}

@Suppress("DEPRECATION")
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CodeBlock(code: String, language: String, streaming: Boolean, sourceLimited: Boolean, onReadingInteraction: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    var fullText by remember { mutableStateOf<String?>(null) }
    val preview = remember(code, expanded) { AiCodePreview.of(code, expanded) }
    val collapsed = remember(code) { AiCodePreview.of(code, false) }
    Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        if (!collapsed.limited && preview.totalLines <= 2 && !sourceLimited) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    if (language.isNotBlank()) Text(language, fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp, lineHeight = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(preview.text.trimEnd('\n'), Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 20.sp, softWrap = false)
                }
                WorkbenchIconButton(onClick = rememberWorkbenchClickFeedback { clipboard.setText(AnnotatedString(code)) }, modifier = Modifier.size(48.dp)) {
                    WorkbenchIcon(Glyph.Copy, Modifier.size(18.dp), description = stringResource(R.string.ai_copy_code))
                }
            }
        } else {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    Text(language.ifBlank { stringResource(R.string.ai_code) }, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (collapsed.limited) Text(stringResource(R.string.ai_reading_code_lines, preview.totalLines),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { clipboard.setText(AnnotatedString(code)) }, modifier = Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 10.dp)) { Text(stringResource(if (sourceLimited) R.string.ai_reading_code_copy_preview else R.string.ai_copy_code), fontSize = 11.sp) }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ArrivalText(preview.text, Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(12.dp), fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 20.sp, softWrap = false)
            if (sourceLimited) Text(stringResource(R.string.ai_reading_code_source_limited, stringResource(R.string.ai_full_text_open)), Modifier.padding(12.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (collapsed.limited) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                    if (preview.limited) Text(stringResource(if (sourceLimited) R.string.ai_reading_code_partial_lines else R.string.ai_reading_code_preview, preview.lines, preview.totalLines),
                        Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { onReadingInteraction(); expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(if (expanded) R.string.ai_reading_code_collapse else R.string.ai_reading_code_expand))
                        }
                        if (expanded && preview.limited) WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { onReadingInteraction(); fullText = code }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(if (sourceLimited) R.string.ai_reading_code_open_preview else R.string.ai_reading_code_full))
                        }
                    }
                    if (streaming) Text(stringResource(R.string.ai_reading_code_receiving), Modifier.padding(horizontal = 4.dp),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    }
    fullText?.let { snapshot -> AiFullText(snapshot) { fullText = null } }
}
