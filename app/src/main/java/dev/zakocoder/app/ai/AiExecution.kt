package dev.zakocoder.app.ai

import dev.zakocoder.app.R

/** Stable native tool catalog, separate from vendor wire syntax. */
enum class AiTool(val wire: String, val label: Int, val description: Int, val writes: Boolean = false) {
    ListFiles("list_files", R.string.ai_tool_list, R.string.ai_tool_list_desc),
    ReadFile("read_file", R.string.ai_tool_read, R.string.ai_tool_read_desc),
    LoadSkill("load_skill", R.string.ai_tool_load_skill, R.string.ai_tool_load_skill_desc),
    SearchFiles("search_files", R.string.ai_tool_search, R.string.ai_tool_search_desc),
    WriteFile("write_file", R.string.ai_tool_write, R.string.ai_tool_write_desc, true),
    EditFile("edit_file", R.string.ai_tool_edit, R.string.ai_tool_edit_desc, true),
    MakeDirectory("make_directory", R.string.ai_tool_directory, R.string.ai_tool_directory_desc, true),
    RunCommand("run_command", R.string.ai_tool_run, R.string.ai_tool_run_desc, true),
    ReadCommandLog("read_command_log", R.string.ai_command_log_read, R.string.ai_command_log_read_desc),
    EnvironmentStatus("environment_status", R.string.ai_environment_status, R.string.ai_environment_status_desc),
    InstallEnvironment("install_environment", R.string.ai_environment_install, R.string.ai_environment_install_desc, true),
    ListTerminals("list_terminals", R.string.ai_terminal_list, R.string.ai_terminal_list_desc),
    ReadTerminal("read_terminal", R.string.ai_terminal_read, R.string.ai_terminal_read_desc),
    StartTerminal("start_terminal", R.string.ai_terminal_start, R.string.ai_terminal_start_desc, true),
    SendTerminalInput("send_terminal_input", R.string.ai_terminal_input, R.string.ai_terminal_input_desc, true),
    CloseTerminal("close_terminal", R.string.ai_terminal_close, R.string.ai_terminal_close_desc, true),
    DeviceShell("device_shell", R.string.ai_device_shell_tool, R.string.ai_device_shell_tool_desc, true),
    AndroidTest("android_test", R.string.ai_screen_test_tool, R.string.ai_screen_test_tool_desc, true),
    Browser("browser", R.string.browser_title, R.string.browser_tool_description, true),
    RecallHistory("recall_history", R.string.recall_history, R.string.recall_history_desc),
    SearchMemory("search_memory", R.string.memory_search_tool, R.string.memory_search_tool_desc),
    ReadMemory("read_memory", R.string.memory_read_tool, R.string.memory_read_tool_desc),
    ProposeMemory("propose_memory", R.string.memory_propose_tool, R.string.memory_propose_tool_desc, true),
    UseMcp("use_mcp", R.string.ai_tool_mcp, R.string.ai_tool_mcp_desc, true),
    AskUser("ask_user", R.string.ai_tool_ask_user, R.string.ai_tool_ask_user_desc),
    AgentControl("agent_control", R.string.ai_agent_control, R.string.ai_agent_control_desc),
    DelegateWorker("delegate_worker", R.string.ai_worker, R.string.ai_worker_desc, true),
    DelegateReadOnly("delegate_readonly", R.string.ai_tool_delegate, R.string.ai_tool_delegate_desc),
    SetTaskMode("set_task_mode", R.string.ai_tool_task_mode, R.string.ai_tool_task_mode_desc),
    UpdatePlan("update_plan", R.string.ai_tool_plan, R.string.ai_tool_plan_desc);
    companion object { fun named(name: String) = entries.singleOrNull { it.wire == name } }
}
enum class AiPermission(val label: Int) { Allow(R.string.ai_permission_allow), Ask(R.string.ai_permission_ask), Deny(R.string.ai_permission_deny) }
data class AiPolicy(val default: AiPermission = AiPermission.Ask, val overrides: Map<AiTool, AiPermission> = AiTool.entries.filterNot { it.writes || it == AiTool.ReadTerminal || it == AiTool.RecallHistory || it == AiTool.ReadCommandLog }.associateWith { AiPermission.Allow }, val yolo: Boolean = false, val mode: AiPermissionPreset? = null) {
    // YOLO is a separately confirmed project choice. It grants app tool execution only;
    // capability packages, target leases and Android system authorization still apply.
    fun permission(tool: AiTool): AiPermission = if (tool == AiTool.LoadSkill) permission(AiTool.ReadFile) else if (tool == AiTool.ReadMemory) permission(AiTool.SearchMemory) else if (yolo) AiPermission.Allow else overrides[tool] ?: (if (tool == AiTool.EditFile) overrides[AiTool.WriteFile] else null) ?: default
    fun source(tool: AiTool): Int = if (tool == AiTool.LoadSkill) source(AiTool.ReadFile) else if (tool == AiTool.ReadMemory) source(AiTool.SearchMemory) else if (yolo) R.string.ai_permission_yolo_rule else if (mode != null && permission(tool) != AiPermission.Deny) R.string.ai_permission_mode_rule else if (tool in overrides) R.string.ai_permission_tool_rule else if (tool == AiTool.EditFile && AiTool.WriteFile in overrides) R.string.ai_edit_inherited_permission else R.string.ai_permission_default_rule
}
/** Selected modes apply to a validated individual call; unknown scripts and external actions ask. */
internal fun AiPolicy.permission(tool: AiTool, risk: AiPermissionRisk): AiPermission {
    val ordinary = permission(tool)
    if (ordinary == AiPermission.Deny || yolo || mode == null) return ordinary
    return when (risk) {
        AiPermissionRisk.Read -> AiPermission.Allow
        AiPermissionRisk.WorkspaceWrite -> if (mode == AiPermissionPreset.ReadOnly) AiPermission.Ask else AiPermission.Allow
        AiPermissionRisk.NetworkRead -> if (mode == AiPermissionPreset.Elevated) AiPermission.Allow else AiPermission.Ask
        AiPermissionRisk.Unknown -> AiPermission.Ask
    }
}

/** Full Access skips app tool confirmations; system authorizations remain independent. */
internal fun AiPolicy.skipsToolApproval(tool: AiTool, taskGranted: Boolean, forceConfirmation: Boolean,
    risk: AiPermissionRisk? = null): Boolean {
    val effective = if (risk == null) permission(tool) else permission(tool, risk)
    return effective != AiPermission.Deny &&
        (yolo || (!forceConfirmation && (effective == AiPermission.Allow || taskGranted)))
}

enum class AiToolStatus(val label: Int) {
    Queued(R.string.ai_status_queued), Waiting(R.string.ai_status_waiting), Running(R.string.ai_status_running),
    Succeeded(R.string.ai_status_succeeded), Failed(R.string.ai_status_failed), Denied(R.string.ai_status_denied), Cancelled(R.string.ai_status_cancelled), Incomplete(R.string.ai_status_incomplete);
    val terminal get() = this !in setOf(Queued, Waiting, Running)
}
enum class AiPhase(val label: Int) { Compacting(R.string.ai_phase_compacting), Idle(R.string.ai_phase_idle), Requesting(R.string.ai_phase_requesting), Receiving(R.string.ai_phase_receiving), AwaitingAnswer(R.string.ai_question_waiting),
    Waiting(R.string.ai_status_waiting), Executing(R.string.ai_phase_executing), Stopping(R.string.ai_phase_stopping), Completed(R.string.ai_phase_completed), Failed(R.string.ai_status_failed), Cancelled(R.string.ai_status_cancelled) }
enum class AiDecision { Once, TaskTarget, TaskTool, Reject, PolicyChanged }
data class AiToolEvent(val id: String, val callId: String, val tool: AiTool?, val name: String, val input: String, val reason: String,
    val target: String, val status: AiToolStatus = AiToolStatus.Queued, val permission: AiPermission = AiPermission.Ask,
    val permissionSource: Int = R.string.ai_permission_default_rule, val preview: String = "", val output: String = "", val truncated: Boolean = false,
    val exitCode: Int? = null, val started: Long? = null, val finished: Long? = null, val turn: Int = 0)
enum class AiRole { User, Assistant, Notice }
internal const val AI_REASONING_DISPLAY_LIMIT = 64000

data class AiEntry(val id: String, val text: String = "", val toolId: String? = null, val role: AiRole = AiRole.Notice, val turn: Int = 0,
    val reasoning: String = "", val reasoningTruncated: Boolean = false, val images: List<AiImageAttachment> = emptyList(),
    val inputLength: Int? = null, val inputReferences: List<AiReference> = emptyList()) {
    /** New records keep the typed input boundary separately from their displayed references. */
    val originalInput: String get() = inputLength?.let { text.take(it) } ?: text
}
data class AiConversation(val id: String, val title: String, val updated: Long, val turns: Int)
data class AiPlanStep(val title: String, val status: String)
data class AiCallDraft(val index: Int, val name: String, val arguments: String, val argumentTail: String = "", val previewLine: String = "")

/** User-facing failures are constructed exclusively from local string resources. */
class AiTerminalException(message: String) : IllegalStateException(message)
