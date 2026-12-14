package dev.zakocoder.app.ai

// A path stores only non-default choices. Leaves are kept most recently selected first,
// so returning to an earlier choice also restores its last selected descendants.
internal fun AiState.choiceAt(number: Int) = replyPath[number] ?: 0

private fun AiState.samePrefix(other: AiState, number: Int): Boolean =
    turn >= number && other.turn >= number &&
        replyPath.all { (n, v) -> n >= number || other.choiceAt(n) == v } &&
        other.replyPath.all { (n, v) -> n >= number || choiceAt(n) == v }

internal fun AiState.replyChoices(number: Int): List<Int> =
    (otherReplies.filter { samePrefix(it, number) }.map { it.choiceAt(number) } + choiceAt(number)).distinct().sorted()

private fun AiState.leaf() = copy(otherReplies = emptyList(), pendingImages = emptyList(), references = emptyList(),
    fileDraftIds = emptyList(), fileAttachments = fileAttachments.filterNot { file ->
        file.id in fileDraftIds && timeline.none { entry -> entry.inputReferences.any { it.attachment?.id == file.id } }
    },
    conversations = emptyList(), skills = emptyList(), changes = emptyList(), permissionsLoading = false)

internal fun AiState.selectReply(number: Int, choice: Int, deleteCurrent: Boolean): AiState {
    require(choice != choiceAt(number))
    val target = otherReplies.first { samePrefix(it, number) && it.choiceAt(number) == choice }
    val others = otherReplies.filterNot {
        it === target || (deleteCurrent && samePrefix(it, number) && it.choiceAt(number) == choiceAt(number))
    }
    return target.copy(otherReplies = if (deleteCurrent) others else listOf(leaf()) + others,
        projectId = projectId, conversations = conversations, workspaceRevision = workspaceRevision,
        policy = policy, skills = skills, enabledSkills = enabledSkills, skillsInitialized = skillsInitialized,
        skillOnDemand = skillOnDemand, planningMode = planningMode, automaticDelegation = automaticDelegation,
        autoVerify = autoVerify, agentRoutes = agentRoutes, model = model, endpoint = endpoint, configured = configured,
        configurationRevision = configurationRevision, hasKey = hasKey, contextWindowTokens = contextWindowTokens,
        contextOutputReserveTokens = contextOutputReserveTokens, references = references, pendingImages = pendingImages,
        fileDraftIds = fileDraftIds, fileAttachments = (target.fileAttachments + fileAttachments.filter { it.id in fileDraftIds }).distinctBy { it.id })
}

internal fun AiState.contextNumbersWith(number: Int): List<Int> =
    if (contextTurns.size == contextTurnNumbers.size) contextTurnNumbers + number else emptyList()

internal fun AiState.retryBefore(number: Int, checkpoints: Map<Int, String>): AiState {
    val previous = copy(replyCheckpoints = replyCheckpoints ?: checkpoints)
    val next = replyChoices(number).last() + 1
    val base = forkBeforeTurn(number, includeRetryInput = true).copy(conversationId = conversationId,
        replyPath = replyPath.filterKeys { it < number } + (number to next),
        otherReplies = listOf(previous.leaf()) + otherReplies,
        replyCheckpoints = previous.replyCheckpoints!!.filterKeys { it < number })
    // Never reuse a summary that may already include the replaced answer or a later turn.
    val numbers = when {
        contextTurnNumbers.size == contextTurns.size -> contextTurnNumbers
        contextSummary.isEmpty() && contextTurns.size == turn -> (1..turn).toList()
        else -> return base.copy(summaryThrough = number - 1)
    }
    if (contextSummary.isNotEmpty() && (summaryThrough ?: Int.MAX_VALUE) >= number)
        return base.copy(summaryThrough = number - 1)
    val kept = numbers.takeWhile { it < number }
    val turns = contextTurns.take(kept.size)
    return base.copy(contextSummary = contextSummary, summaryThrough = summaryThrough, contextCompactions = contextCompactions,
        contextTurns = turns, contextTurnNumbers = kept, contextChars = contextSummary.length + turns.sumOf { it.length },
        estimatedContextTokens = estimateAiTokens(contextSummary) + turns.sumOf { estimateAiTokens(it) }, historyTrimmed = historyTrimmed)
}

internal fun AiState.retryMayRepeatActions(number: Int) = historyTrimmed || events.any {
    it.turn == number && (it.tool?.writes != false || it.tool == AiTool.AgentControl) && it.status != AiToolStatus.Denied
}
