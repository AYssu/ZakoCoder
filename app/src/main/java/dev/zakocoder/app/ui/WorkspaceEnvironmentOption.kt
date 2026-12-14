package dev.zakocoder.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.zakocoder.app.R
import dev.zakocoder.app.runtime.WorkspaceEnvironment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable
internal fun WorkspaceEnvironmentOption(owner: WorkspaceEnvironment, project: String, enabled: Boolean) = key(project) {
    var selected by remember { mutableStateOf<Boolean?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(owner) {
        try { selected = owner.enabled(project) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
    }
    Column {
        SwitchPreference(title = stringResource(R.string.workspace_env_title), summary = stringResource(R.string.workspace_env_hint),
            checked = selected == true, enabled = selected != null && !saving && enabled,
            onCheckedChange = { next ->
                saving = true
                scope.launch {
                    try { owner.set(project, next); selected = next; failed = false }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { failed = true }
                    finally { saving = false }
                }
            })
        if (failed || selected == true) Text(stringResource(if (failed) R.string.workspace_env_error else R.string.workspace_env_reset),
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall,
            color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
