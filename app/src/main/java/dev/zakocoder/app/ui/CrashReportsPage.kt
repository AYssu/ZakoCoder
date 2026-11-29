package dev.zakocoder.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.zakocoder.app.R
import dev.zakocoder.app.diagnostics.CrashReports
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.text.DateFormat
import java.util.Date

@Composable
internal fun CrashReportsPage(close: () -> Unit, source: CrashReports? = null) {
    val context = LocalContext.current
    val store = remember(context, source) { source ?: CrashReports(File(context.noBackupFilesDir, "crash-reports")) }
    val scope = rememberCoroutineScope()
    val browser = LocalUriHandler.current
    var records by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var snapshot by remember { mutableStateOf("[]") }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var detail by remember { mutableStateOf<String?>(null) }
    var clearing by remember { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            val contents = snapshot
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(contents) }
                    }
                    failed = false
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed = true }
            }
        }
    }
    LaunchedEffect(store, revision) {
        loading = true; failed = false
        try {
            val loaded = withContext(Dispatchers.IO) {
                val json = store.snapshot()
                val array = JSONArray(json)
                json to (array.length() - 1 downTo 0).map { index ->
                    val record = array.getJSONObject(index)
                    val title = DateFormat.getDateTimeInstance().format(Date(record.getLong("time"))) + "\n" +
                        record.getJSONArray("causes").optJSONObject(0)?.optString("exception").orEmpty()
                    title to record.toString(2)
                }
            }
            snapshot = loaded.first; records = loaded.second
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
        finally { loading = false }
    }
    AiFullScreen(stringResource(R.string.crash_reports_title), close) {
        Text(stringResource(R.string.crash_reports_privacy), Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (loading) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
        if (failed) Text(stringResource(R.string.crash_reports_failed), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!loading && records.isEmpty()) item { Text(stringResource(R.string.crash_reports_empty)) }
            itemsIndexed(records) { _, record ->
                WorkbenchSecondaryButton(onClick = { detail = record.second }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(record.first, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            WorkbenchPrimaryButton(onClick = { export.launch("zakocoder-crashes.json") }, enabled = !loading && !failed && records.isNotEmpty(),
                modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.crash_reports_export)) }
            WorkbenchSecondaryButton(onClick = {
                try { browser.openUri("https://github.com/AYssu/ZakoCoder/issues/new?template=bug_report.yml") }
                catch (_: Exception) { failed = true }
            }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.crash_reports_feedback)) }
            WorkbenchTextButton(onClick = { clearing = true }, enabled = !loading && records.isNotEmpty(),
                modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.crash_reports_clear)) }
        }
    }
    detail?.let { AiFullText(it) { detail = null } }
    if (clearing) WorkbenchAlertDialog(onDismissRequest = { clearing = false },
        title = { Text(stringResource(R.string.crash_reports_clear)) },
        text = { Text(stringResource(R.string.crash_reports_clear_confirm)) },
        confirmButton = { WorkbenchDialogButton(onClick = {
            clearing = false
            scope.launch {
                try { withContext(Dispatchers.IO) { store.clear() }; revision++ }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed = true }
            }
        }) { Text(stringResource(R.string.remove)) } },
        dismissButton = { WorkbenchDialogButton(onClick = { clearing = false }) { Text(stringResource(R.string.cancel)) } })
}
