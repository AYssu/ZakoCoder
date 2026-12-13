package dev.zakocoder.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.zakocoder.app.R
import dev.zakocoder.app.editor.EditorController
import dev.zakocoder.app.editor.EditorSymbol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@Composable
internal fun EditorSymbolsSheet(projectId: String, controller: EditorController,
    onSelect: (String, Int) -> Unit, onClose: () -> Unit) {
    key(projectId) {
        var query by rememberSaveable { mutableStateOf("") }
        var directory by rememberSaveable { mutableStateOf("") }
        var retry by remember { mutableIntStateOf(0) }
        WorkbenchSheet(stringResource(R.string.editor_symbols), onClose) {
            val finish = LocalWorkbenchSheetAction.current
            val focus = LocalFocusManager.current
            val muted = MaterialTheme.colorScheme.onSurfaceVariant
            val term = query.trim()
            val scope = if (directory == "/") directory else directory.removeSuffix("/")
            val invalid = scope.isNotEmpty() && (scope.isBlank() || '\\' in scope || scope.any(Char::isISOControl) ||
                scope.split('/').any { it.isEmpty() || it == "." || it == ".." })
            val keyboard = KeyboardOptions(imeAction = ImeAction.Search)
            val done = KeyboardActions(onSearch = { focus.clearFocus() })
            WorkbenchTextField(query, { if (it.length <= 200) query = it }, Modifier.fillMaxWidth(), singleLine = true,
                keyboardOptions = keyboard, keyboardActions = done, accessibilityLabel = stringResource(R.string.editor_symbols_query),
                placeholder = { Text(stringResource(R.string.editor_symbols_query)) },
                leadingIcon = { WorkbenchIcon(Glyph.Search, size = 16.dp) },
                trailingIcon = if (query.isEmpty()) null else ({
                    WorkbenchIconButton(rememberWorkbenchClickFeedback { query = "" }) {
                        WorkbenchIcon(Glyph.Close, size = 16.dp, description = stringResource(R.string.editor_symbols_clear_query))
                    }
                }))
            WorkbenchTextField(directory, { if (it.length <= 512) directory = it }, Modifier.fillMaxWidth(), singleLine = true,
                keyboardOptions = keyboard, keyboardActions = done, accessibilityLabel = stringResource(R.string.editor_symbols_scope),
                placeholder = { Text(stringResource(R.string.editor_symbols_scope)) }, isError = invalid,
                leadingIcon = { WorkbenchIcon(Glyph.Projects, size = 16.dp) },
                trailingIcon = if (directory.isEmpty()) null else ({
                    WorkbenchIconButton(rememberWorkbenchClickFeedback { directory = "" }) {
                        WorkbenchIcon(Glyph.Close, size = 16.dp, description = stringResource(R.string.editor_symbols_clear_scope))
                    }
                }))
            when {
                invalid -> Text(stringResource(R.string.editor_symbols_invalid_scope), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
                term.isEmpty() && scope.isEmpty() -> Text(stringResource(R.string.editor_symbols_hint),
                    style = MaterialTheme.typography.bodySmall, color = muted)
                // A new key drops stale rows immediately, including their click targets and scroll position.
                else -> key(controller, term, scope, retry) {
                    var rows by remember { mutableStateOf<List<EditorSymbol>?>(null) }
                    var error by remember { mutableIntStateOf(0) }
                    LaunchedEffect(Unit) {
                        delay(250)
                        try {
                            rows = controller.searchSymbols(projectId, term, scope)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: IllegalArgumentException) {
                            error = if (scope.isEmpty()) R.string.editor_symbols_failed else R.string.editor_symbols_invalid_scope
                        } catch (_: Exception) { error = R.string.editor_symbols_failed }
                    }
                    val found = rows
                    when {
                        error != 0 -> {
                            Text(stringResource(error), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            WorkbenchTextButton(rememberWorkbenchClickFeedback { retry++ }) { Text(stringResource(R.string.editor_retry)) }
                        }
                        found == null -> {
                            WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(stringResource(R.string.editor_symbols_loading), style = MaterialTheme.typography.bodySmall, color = muted)
                        }
                        else -> SymbolResults(found) { symbol ->
                            focus.clearFocus()
                            finish { onSelect(symbol.path, symbol.line) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SymbolResults(found: List<EditorSymbol>, onSelect: (EditorSymbol) -> Unit) {
    val limited = found.any { it.limited }
    val rows = found.filter { it.path.isNotEmpty() && it.name.isNotEmpty() && it.line > 0 }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    if (rows.isEmpty()) {
        Text(stringResource(if (limited) R.string.editor_symbols_partial_empty else R.string.editor_symbols_empty),
            style = MaterialTheme.typography.bodySmall, color = muted)
        return
    }
    Text(if (limited) stringResource(R.string.editor_symbols_limited) else stringResource(R.string.editor_symbols_count, rows.size),
        style = MaterialTheme.typography.bodySmall, color = muted)
    // The common sheet scrolls its body. Bound this nested list even when the IME is visible.
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 352.dp)) {
        itemsIndexed(rows, key = { i, symbol -> "$i:${symbol.path}:${symbol.line}" }) { _, symbol ->
            val kind = when (symbol.kind) {
                "file" -> R.string.editor_symbols_file
                "class" -> R.string.editor_symbols_class
                "function" -> R.string.editor_symbols_function
                "call" -> R.string.editor_symbols_call
                "dependency" -> R.string.editor_symbols_dependency
                else -> R.string.editor_symbols_other
            }
            val name = symbol.caller?.takeIf { it.isNotBlank() }?.let {
                stringResource(R.string.editor_symbols_caller, it, symbol.name)
            } ?: symbol.name
            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.editor_symbols_open, symbol.path, symbol.line),
                    onClick = rememberWorkbenchClickFeedback { onSelect(symbol) })
                .padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(stringResource(kind), style = MaterialTheme.typography.labelMedium, color = muted)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(symbol.path, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = muted,
                        maxLines = 1, overflow = TextOverflow.StartEllipsis)
                    Text(stringResource(R.string.editor_symbols_line, symbol.line), style = MaterialTheme.typography.bodySmall, color = muted)
                }
            }
        }
    }
}
