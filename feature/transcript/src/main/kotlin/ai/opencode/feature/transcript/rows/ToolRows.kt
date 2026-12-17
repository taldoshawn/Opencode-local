package ai.opencode.feature.transcript.rows

import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.sharing.TranscriptVerbosity
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconSize
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.RollingNumber
import ai.opencode.feature.media.AgentFileCards
import ai.opencode.feature.media.SyntaxHighlighter
import androidx.compose.ui.platform.LocalUriHandler
import ai.opencode.feature.media.DiffPreview
import ai.opencode.feature.media.DiffPreviewLines
import ai.opencode.feature.media.TranscriptImagePreview
import ai.opencode.feature.media.TranscriptMetrics
import ai.opencode.feature.media.mcpapp.McpAppView
import ai.opencode.feature.transcript.InlineRowMetrics
import ai.opencode.feature.transcript.LocalTranscriptRowContext
import ai.opencode.feature.transcript.R
import ai.opencode.feature.transcript.TranscriptAction
import ai.opencode.feature.transcript.TranscriptDisclosureState
import ai.opencode.feature.transcript.TranscriptEntry
import ai.opencode.feature.transcript.TranscriptSubagent
import ai.opencode.feature.transcript.markdown.rememberMarkdownBlocks
import ai.opencode.feature.transcript.markdown.ui.BandClock
import ai.opencode.feature.transcript.markdown.ui.DisclosedContent
import ai.opencode.feature.transcript.markdown.ui.DisclosedTransition
import ai.opencode.feature.transcript.markdown.ui.LocalMarkdownSecondary
import ai.opencode.feature.transcript.markdown.ui.MarkdownBlocksView
import ai.opencode.feature.transcript.markdown.ui.TranscriptBand
import ai.opencode.feature.transcript.user.TranscriptDragPayload
import ai.opencode.feature.transcript.user.transcriptDragSource
import ai.opencode.server.model.AgentDisplayName
import ai.opencode.server.model.OpenCodeQuestion
import ai.opencode.server.model.OpenCodeToolCall
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.model.TranscriptNoticeKind
import ai.opencode.server.model.nonEmpty
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.expandVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

private val Kind = TranscriptDisclosureState.Kind.Tools

private fun OpenCodeToolCall.isSubagent(): Boolean = name == "subagent" || name == "task"

private fun OpenCodeToolCall.isRunningOrStreaming(): Boolean =
    status in setOf(OpenCodeToolCall.Status.Running, OpenCodeToolCall.Status.Streaming, OpenCodeToolCall.Status.Waiting)

// Tool rows

/** iOS `toolView(id:call:)`: a lone subagent card or an answered question; other tools only show in groups. */
@Composable
internal fun ToolView(entry: TranscriptEntry, id: String, call: OpenCodeToolCall, subagents: Map<String, TranscriptSubagent>) {
    if (call.isSubagent()) {
        SubagentToolView(call, subagents)
    } else {
        val questions = call.questions ?: return
        InlineQuestionView(entry, id, call, questions)
    }
}

/**
 * iOS `subagentToolView`: like the desktop card, the glyph alone says this subagent is working;
 * the session's own “Working…” line stays the main run's. Opens the child when it's known.
 */
@Composable
internal fun SubagentToolView(call: OpenCodeToolCall, subagents: Map<String, TranscriptSubagent>, modifier: Modifier = Modifier) {
    val context = LocalTranscriptRowContext.current
    val colors = OpenCodeTheme.colors
    val childID = call.metadata["sessionID"]?.string
    val child = childID?.let { subagents[it] }
    val isKnown = child?.isKnown == true
    val name = AgentDisplayName.of(child?.agent ?: call.input.obj?.get("agent")?.string) ?: TranscriptNoticeKind.Source.Subagent.title
    val running = call.isRunningOrStreaming() || child?.isRunning == true
    val failed = call.status in setOf(OpenCodeToolCall.Status.Error, OpenCodeToolCall.Status.Interrupted)
    val phase = when {
        failed -> AgentGlyphState.Phase.Failed
        running -> if (call.status == OpenCodeToolCall.Status.Streaming || childID == null) AgentGlyphState.Phase.Spawning else AgentGlyphState.Phase.Running
        else -> AgentGlyphState.Phase.Done
    }
    val shape = RoundedCornerShape(TranscriptMetrics.cardCornerRadius)
    val failedLabel = stringResource(R.string.transcript_tool_failed)
    val runningLabel = stringResource(R.string.transcript_tool_running)
    val completedLabel = if (call.status == OpenCodeToolCall.Status.Completed) {
        stringResource(R.string.transcript_tool_completed)
    } else {
        ActivityReports.report(call).state
    }
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = TranscriptMetrics.minimumHitSide)
            .clip(shape)
            .background(colors.userBubble)
            .clickable(enabled = isKnown, role = Role.Button, onClickLabel = if (isKnown) stringResource(R.string.transcript_subagent_open_click_label) else null) {
                if (childID != null) context.send(TranscriptAction.SubagentTapped(childID))
            }
            .semantics(mergeDescendants = true) {
                stateDescription = if (failed) failedLabel else if (running) runningLabel else completedLabel
            }
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.width(18.dp).heightIn(min = 20.dp), contentAlignment = Alignment.Center) {
            AgentActivityGlyph(AgentGlyphState(childID, phase, needsInput = child?.needsInput == true), Modifier.clearAndSetSemantics {})
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TranscriptMetrics.compact)) {
            Text(name, style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.Medium), color = colors.text)
            (child?.title ?: call.input.obj?.get("description")?.string)?.let {
                Text(it, style = OpenCodeTextStyles.subheadline, color = colors.secondaryText)
            }
            if (failed) {
                Text(failedLabel, style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium), color = colors.danger)
            }
        }
        if (isKnown) {
            OpenCodeIcon("chevron.right", contentDescription = null, Modifier.align(Alignment.CenterVertically), size = 14.dp, tint = colors.tertiaryText)
        }
    }
}

// Used N

/** The collapsed Used N header: “Used 12 tools”, or a red “· 1 failed” (iOS `InlineToolGroupHeaderLabel`). */
@Composable
private fun InlineToolGroupHeaderLabel(header: InlineToolGroupHeader, expanded: Boolean, modifier: Modifier = Modifier) {
    val colors = OpenCodeTheme.colors
    val style = TranscriptFonts.metaFont().copy(fontFeatureSettings = "tnum")
    val failedCount = stringResource(R.string.transcript_tool_group_failed_count, header.failed)
    if (isAccessibilityTextSize()) {
        val text = buildAnnotatedString {
            withStyle(SpanStyle(color = colors.secondaryText)) { append(header.title) }
            header.detail?.let { withStyle(SpanStyle(color = colors.tertiaryText)) { append(" $it") } }
            if (header.failed > 0) withStyle(SpanStyle(color = colors.danger)) { append(" · $failedCount") }
            header.cue?.let { withStyle(SpanStyle(color = colors.secondaryText)) { append(" · $it") } }
        }
        Text(text, modifier, style = style)
    } else {
        // Top-aligned, not by baseline: the pieces share one style, so their baselines already
        // agree (RollingNumber's canvas rounds its ascender up, under a pixel). Baseline alignment
        // queried RollingNumber's alignment lines during measure while it swapped its subtree
        // (canvas ↔ crossfaded text on lifecycle and fit changes), which crashes compose-ui
        // 1.12.1 with "LayoutNode N not found in RectList" (b/549552303, fixed in 1.13.0-beta01;
        // found against a live server). Restore alignByBaseline once Compose is on 1.13.
        Row(modifier) {
            // RollingNumber falls back to plain text when it doesn't fit (iOS `ViewThatFits`).
            RollingNumber(header.title, Modifier.inlineRowPulse(header.isRunning), style = style, color = colors.secondaryText)
            header.detail?.let {
                Text(
                    it,
                    Modifier.weight(1f, fill = false).padding(start = 6.dp),
                    style = style,
                    color = colors.tertiaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (header.failed > 0) {
                RollingNumber(" · $failedCount", style = style, color = colors.danger)
            }
            header.cue?.let {
                Text(" · $it", style = style, color = colors.secondaryText, maxLines = 1, softWrap = false)
            }
            // The desktop's disclosure chevron.
            val reducedMotion = rememberReduceMotion()
            val rotation by animateFloatAsState(
                if (!reducedMotion && expanded) 90f else 0f,
                if (reducedMotion) snap() else DisclosureMotion.animation(expanded),
                label = "ToolGroupChevron",
            )
            OpenCodeIcon(
                if (reducedMotion && expanded) "chevron.down" else "chevron.right",
                contentDescription = null,
                modifier = Modifier.align(Alignment.CenterVertically).padding(start = 4.dp).graphicsLayer { rotationZ = rotation },
                size = 16.dp,
                tint = colors.tertiaryText,
            )
        }
    }
}

/**
 * iOS `inlineToolGroupView`: “Used 12 tools”, opening to one row per tool on the band code and
 * tables use. Grouping, notices and counting are unchanged. [key] is the row's identity, so the
 * group stays open when a member joins ahead of its first one.
 */
@Composable
internal fun InlineToolGroupView(entry: TranscriptEntry, key: String, items: List<OpenCodeTranscriptItem>, subagents: Map<String, TranscriptSubagent>) {
    val context = LocalTranscriptRowContext.current
    val tools = remember(items) { InlineToolRow.flattened(items) }
    val disclosure = context.disclosure
    val groupStartsOpen = disclosure.verbosity != TranscriptVerbosity.Low
    val images = entry.toolImageAttachments
    val header = InlineToolGroupHeader(tools)
    val rows = InlineToolRow.rows(tools)
    val thought = rows.singleOrNull()?.takeIf { it.kind is InlineToolRow.Kind.Thought }
    // A lone thought's header is its row, and its group opens with it so it is still open once tools join it.
    val isExpanded = if (thought != null) {
        disclosure.isOpen(Kind, thought.id, thought.startsOpen(disclosure.verbosity))
    } else {
        disclosure.isOpen(TranscriptDisclosureState.Kind.ToolGroups, key, groupStartsOpen)
    }
    val toggle: () -> Unit = {
        if (thought != null) {
            disclosure.setOpen(TranscriptDisclosureState.Kind.ToolGroups, key, !isExpanded)
            disclosure.toggle(Kind, thought.id, entry.id, crossFades = true, startsOpen = thought.startsOpen(disclosure.verbosity))
        } else {
            disclosure.toggle(TranscriptDisclosureState.Kind.ToolGroups, key, entry.id, crossFades = true, startsOpen = groupStartsOpen)
        }
    }
    val expandedLabel = stringResource(R.string.transcript_expanded)
    val collapsedLabel = stringResource(R.string.transcript_collapsed)
    val toolImageLabel = stringResource(R.string.transcript_tool_image)
    Column {
        InlineToolGroupHeaderLabel(
            header,
            isExpanded,
            Modifier
                .fillMaxWidth()
                .rowHitTarget(
                    target = Modifier
                        .rowClickable(onClick = toggle)
                        .clearAndSetSemantics {
                            contentDescription = header.spoken
                            stateDescription = if (isExpanded) expandedLabel else collapsedLabel
                            role = Role.Button
                            onClick { toggle(); true }
                        },
                ),
        )
        if (images.isNotEmpty()) {
            ToolImageMosaic(images, Modifier.padding(top = TranscriptMetrics.clustered)) { id ->
                TranscriptImagePreview.fromAttachments(images, id, toolImageLabel, context.server)?.let { context.send(TranscriptAction.PreviewImage(it)) }
            }
        }
        val server = context.server
        val sessionID = context.sessionID
        if (server != null && sessionID != null) {
            for (call in entry.toolCalls) {
                for ((row, app) in call.mcpApps) {
                    key(call.callID, row) {
                        McpAppView(
                            app, server, context.directory, sessionID,
                            onOpenLink = { context.send(TranscriptAction.LinkTapped(it)) },
                            Modifier.padding(top = TranscriptMetrics.clustered),
                        )
                    }
                }
            }
        }
        val videos = entry.toolVideoReferences
        if (videos.isNotEmpty()) AgentFileCards(videos, onOpen = { context.send(TranscriptAction.OpenFile(it)) })
        val kind = thought?.kind as? InlineToolRow.Kind.Thought
        val hasBody = kind == null || InlineToolRow.thoughtBody(kind.text, kind.inProgress).isNotEmpty()
        DisclosedBand(isExpanded && hasBody) {
            Column {
                for (row in rows) InlineToolRowView(entry, row, subagents, isAlone = thought != null)
            }
        }
    }
}

@Composable
private fun InlineToolRowView(entry: TranscriptEntry, row: InlineToolRow, subagents: Map<String, TranscriptSubagent>, isAlone: Boolean) {
    when (val kind = row.kind) {
        // The subagent card stays a card, in the band.
        is InlineToolRow.Kind.Tool if kind.call.isSubagent() ->
            SubagentToolView(kind.call, subagents, Modifier.padding(vertical = InlineRowMetrics.rowPadding))
        is InlineToolRow.Kind.Notice -> InlineRowLabel(row, Modifier.semantics(mergeDescendants = true) {})
        is InlineToolRow.Kind.Tool -> InlineRowDisclosure(entry, row, listOf(row.id to kind.call))
        is InlineToolRow.Kind.Reads -> InlineRowDisclosure(entry, row, row.memberIDs.zip(kind.calls))
        is InlineToolRow.Kind.Thought -> InlineRowDisclosure(entry, row, emptyList(), thought = kind, isAlone = isAlone)
    }
}

@Composable
private fun ThoughtBody(id: String, thought: InlineToolRow.Kind.Thought, modifier: Modifier = Modifier) {
    val body = InlineToolRow.thoughtBody(thought.text, thought.inProgress)
    if (body.isEmpty()) return
    val blocks = rememberMarkdownBlocks(id, body, isStreaming = thought.inProgress)
    CompositionLocalProvider(LocalContentColor provides OpenCodeTheme.colors.secondaryText, LocalMarkdownSecondary provides true) {
        MarkdownBlocksView(blocks, modifier.fillMaxWidth(), revealItem = null)
    }
}

@Composable
private fun InlineRowDisclosure(
    entry: TranscriptEntry,
    row: InlineToolRow,
    bodies: List<Pair<String, OpenCodeToolCall>>,
    thought: InlineToolRow.Kind.Thought? = null,
    isAlone: Boolean = false,
) {
    val disclosure = LocalTranscriptRowContext.current.disclosure
    val startsOpen = row.startsOpen(disclosure.verbosity)
    val expanded = disclosure.isOpen(Kind, row.id, startsOpen)
    val toggle = { disclosure.toggle(Kind, row.id, entry.id, crossFades = true, startsOpen = startsOpen) }
    val failedLabel = stringResource(R.string.transcript_tool_failed)
    val runningLabel = stringResource(R.string.transcript_tool_running)
    val expandedLabel = stringResource(R.string.transcript_expanded)
    val collapsedLabel = stringResource(R.string.transcript_collapsed)
    val labelHeight: FiniteAnimationSpec<IntSize> = if (rememberReduceMotion()) snap() else DisclosureMotion.spring(opening = true).spec(IntSize.VisibilityThreshold)
    Column {
        // A lone thought's group header is its label; its own label arrives when a tool joins it.
        AnimatedVisibility(
            visible = !isAlone,
            enter = DisclosedTransition.enter + expandVertically(labelHeight, expandFrom = Alignment.Top),
            exit = ExitTransition.None,
        ) {
            InlineRowLabel(
                row,
                Modifier
                    .rowHitTarget(
                        top = 0.dp,
                        bottom = 0.dp,
                        target = Modifier.rowClickable(
                            role = Role.Button,
                            onClickLabel = if (expanded) stringResource(R.string.transcript_tool_hide_click_label) else stringResource(R.string.transcript_tool_show_click_label),
                            onClick = toggle,
                        ),
                    )
                    .semantics(mergeDescendants = true) {
                        stateDescription = listOfNotNull(
                            if (row.isFailed) failedLabel else if (row.isRunning) runningLabel else null,
                            if (expanded) expandedLabel else collapsedLabel,
                        ).joinToString(", ")
                    },
            )
        }
        DisclosedContent(expanded) {
            if (thought != null) {
                val shape = RoundedCornerShape(TranscriptMetrics.controlCornerRadius)
                ThoughtBody(
                    row.id,
                    thought,
                    Modifier
                        .padding(top = TranscriptMetrics.compact, end = TranscriptMetrics.compact, bottom = TranscriptMetrics.clustered)
                        .clip(shape)
                        .background(OpenCodeTheme.colors.canvas)
                        .border(0.5.dp, OpenCodeTheme.colors.border, shape)
                        .padding(TranscriptMetrics.standard),
                )
            } else {
                Column(Modifier.padding(top = TranscriptMetrics.compact), verticalArrangement = Arrangement.spacedBy(TranscriptMetrics.clustered)) {
                    for ((id, call) in bodies) ToolBody(entry, id, call)
                }
            }
        }
    }
}

/**
 * The desktop's tool row (`basic-tool.css`): a faint tool glyph, a medium-weight name and a muted
 * detail; only commands are mono, and only failures are marked, in red.
 */
@Composable
private fun InlineRowLabel(row: InlineToolRow, modifier: Modifier = Modifier) {
    val colors = OpenCodeTheme.colors
    val style = OpenCodeTextStyles.subheadline
    Row(
        modifier.fillMaxWidth().padding(vertical = InlineRowMetrics.rowPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.height(with(LocalDensity.current) { style.lineHeight.toDp() }), contentAlignment = Alignment.Center) {
            OpenCodeIcon(
                toolGlyph(row),
                contentDescription = null,
                size = 16.dp,
                tint = if (row.isFailed) colors.danger else colors.tertiaryText,
            )
        }
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            InlineRowText(row, style)
        }
    }
}

/** The tool's glyph, by name (the desktop shows one per tool kind). */
private fun callName(row: InlineToolRow) = (row.kind as? InlineToolRow.Kind.Tool)?.call?.name
private fun toolGlyph(row: InlineToolRow): String {
    (row.kind as? InlineToolRow.Kind.Tool)?.call?.let { ActivityReports.operation(it)?.let { op -> return op.icon } }
    if (row.detailIsCommand) return "terminal"
    if (row.kind is InlineToolRow.Kind.Reads) return "doc.text"
    if (row.kind is InlineToolRow.Kind.Thought) return "text.bubble"
    val name = row.name.lowercase()
    return when {
        // Before "write": todowrite.
        "todo" in name -> "checklist"
        "read" in name -> "doc.text"
        "write" in name -> "doc"
        "edit" in name || "patch" in name -> "pencil"
        "grep" in name || "glob" in name || "search" in name || "find" in name || "list" in name -> "magnifyingglass"
        "fetch" in name || "web" in name -> "globe"
        else -> "hammer.fill"
    }
}

@Composable
private fun RowScope.InlineRowText(row: InlineToolRow, style: TextStyle) {
    val colors = OpenCodeTheme.colors
    run {
        Text(
            (row.kind as? InlineToolRow.Kind.Tool)?.call?.let { ActivityReports.operation(it)?.label } ?: when (callName(row)) {
                "read" -> "Leitura"
                "write" -> "Gravação"
                "edit" -> "Edição"
                "patch", "apply_patch" -> "Patch"
                "glob" -> "Buscar arquivos"
                "grep" -> "Buscar texto"
                "shell","bash" -> "Shell local"
                else -> row.name
            },
            Modifier.alignByBaseline().inlineRowPulse(row.isRunning),
            style = style.copy(fontWeight = FontWeight.Medium),
            color = if (row.isFailed) colors.danger else colors.text,
        )
        val call = (row.kind as? InlineToolRow.Kind.Tool)?.call
        val detail = if (call != null && ActivityReports.operation(call) != null) {
            val report = remember(call) { ActivityReports.report(call) }
            listOfNotNull(report.state, call.inputPath?.substringAfterLast('/') ?: call.input.obj?.get("workflow_id")?.string).joinToString(" · ")
        } else row.detail
        if (detail != null) {
            val unlimited = isAccessibilityTextSize()
            Text(
                detail,
                Modifier.alignByBaseline().weight(1f, fill = false),
                style = if (row.detailIsCommand) TranscriptFonts.toolFont else style,
                color = if (row.isFailed) colors.danger else colors.secondaryText,
                maxLines = if (unlimited) Int.MAX_VALUE else 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        row.repeatCount?.let { Text("×$it", Modifier.alignByBaseline(), style = style, color = colors.tertiaryText) }
        // Denying is an answer, not a failure.
        if (row.isDenied) Text(stringResource(R.string.transcript_tool_denied), Modifier.alignByBaseline(), style = style, color = colors.secondaryText)
    }
}

@Composable
private fun ToolBody(entry: TranscriptEntry, id: String, call: OpenCodeToolCall) {
    val context = LocalTranscriptRowContext.current
    val colors = OpenCodeTheme.colors
    val report = remember(call) { ActivityReports.report(call) }
    val remote = ActivityReports.githubName(call.name) != null
    val uri = LocalUriHandler.current
    val shape = RoundedCornerShape(TranscriptMetrics.controlCornerRadius)
    Column(
        Modifier
            .padding(end = TranscriptMetrics.compact, bottom = TranscriptMetrics.clustered)
            .fillMaxWidth()
            .clip(shape)
            // The page's own fill, so the box stands off the opened group's faint band around it
            // (on the band's fill it nearly vanished in light).
            .background(colors.canvas)
            .border(0.5.dp, colors.border, shape),
    ) {
        Column(Modifier.padding(horizontal = TranscriptMetrics.standard, vertical = TranscriptMetrics.clustered)) {
            Text(report.state, style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
                color = if (report.failed) colors.danger else colors.text)
            for (fact in report.facts) Text(fact, style = TranscriptFonts.toolFont, color = colors.secondaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
            call.declineReason?.let { ActivityPages("Motivo", null, it) }
            call.error?.let { Text(it.take(300), style = TranscriptFonts.toolFont, color = colors.danger, maxLines = 4, overflow = TextOverflow.Ellipsis) }
            report.link?.let { url ->
                var unavailable by remember(url) { mutableStateOf(false) }
                ActivityButton(if (unavailable) url else "Abrir no GitHub ↗") {
                    unavailable = runCatching { uri.openUri(url) }.isFailure
                }
                val monitor = LocalRunMonitor.current
                if (monitor != null && ActivityReports.operation(call)?.kind == "action" && RunMonitor.accepts(url)) {
                    val watches by monitor.watches.collectAsState()
                    val watch = watches[url]
                    var limitReached by remember(url) { mutableStateOf(false) }
                    ActivityButton(if (watch?.active == true) "Parar acompanhamento" else "Acompanhar execução") {
                        limitReached = false
                        if (watch?.active == true) monitor.stop(url)
                        else limitReached = !monitor.start(url)
                    }
                    watch?.snapshot?.let { snapshot ->
                        val current = remember(call, snapshot) { ActivityReports.report(call.copy(output = listOf(snapshot.result))) }
                        Text("Última consulta · " + current.state, style = OpenCodeTextStyles.footnote,
                            color = if (current.failed) colors.danger else colors.text)
                        val details = remember(snapshot) { ActivityReports.jobDetails(snapshot) }
                        details?.let { ActivityPages("Jobs do GitHub", null, it) }
                    }
                    val warning = if (limitReached) "Limite de acompanhamentos simultâneos atingido." else watch?.warning
                    warning?.let { Text(it, style = TranscriptFonts.toolFont, color = colors.danger) }
                }
                if (unavailable) SelectionContainer { Text(url, style = TranscriptFonts.toolFont) }
            }
            val language = call.inputPath?.substringAfterLast('.', "")
            if (ActivityReports.githubName(call.name) == "create_or_update_file" && report.patch == null) {
                val comparison by androidx.compose.runtime.produceState<String?>(null, entry, call) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        ActivityReports.comparison(entry.toolCalls,call)
                    }
                }
                comparison?.let { patch ->
                    val summary = remember(patch) {
                        val added = patch.lineSequence().count { it.startsWith("+") }
                        val removed = patch.lineSequence().count { it.startsWith("-") }
                        "Comparar proposta · +$added  −$removed"
                    }
                    ActivityPages(summary,"diff",patch)
                }
            }
            val patches = remember(call) { call.fileChanges.mapNotNull { it.patch } + listOfNotNull(report.patch) }
            for ((index, patch) in patches.withIndex()) {
                ActivityPages("Alterações · ${index + 1}", "diff", patch)
            }
            if (patches.isEmpty() && call.name == "edit") {
                val old = call.input.obj?.get("oldString")?.string
                val new = call.input.obj?.get("newString")?.string
                if (old != null && new != null) ActivityPages("Substituição solicitada", "diff", remember(old,new) {
                    old.prependIndent("-") + "\n" + new.prependIndent("+")
                })
            }
            if (call.output.any { it.endsWith("\n… output truncated") } || call.input.obj?.values?.any { it.string?.endsWith("\n… output truncated") == true } == true)
                Text("Prévia limitada. Consulte o registro do motor para ver os dados disponíveis.", style = OpenCodeTextStyles.footnote, color = colors.secondaryText)
            val content = call.input.obj?.get("content")?.string
            if (content != null) ActivityPages("Conteúdo · ${content.length} caracteres", language, content)
            val command = call.input.obj?.get("command")?.string
            if (command != null) ActivityPages("Comando", "shell", command)
            var params by remember(id) { mutableStateOf(false) }
            if (call.input.obj?.isEmpty() != true) {
                ActivityButton(if (params) "Ocultar parâmetros" else "Parâmetros") { params = !params }
                if (params) ActivityPages("Entrada", "json", remember(call.input) { call.input.displayText }, true)
            }
            call.output.forEachIndexed { index, value ->
                if (value.isNotEmpty()) ActivityPages(if (call.isShell) "Log · ${index+1}" else "Resultado · ${index+1}", language, value)
            }
            val session = context.sessionID
            val server = context.server
            val message = call.messageID
            if (session != null && server != null && message != null && !call.isRunningOrStreaming()) {
                var fetch by remember(id) { mutableStateOf(false) }
                ActivityButton(if (fetch) "Fechar registro do motor" else "Consultar entrada e saída no motor") { fetch = !fetch }
                if (fetch) {
                    val response by androidx.compose.runtime.produceState<Result<List<String>>?>(null,server,session,message,call.callID) {
                        value = try {
                            Result.success(ai.opencode.server.live.requestToolText(server,session,message,call.callID))
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Exception) { Result.failure(e) }
                    }
                    val pages = response?.getOrNull()
                    if (pages == null) Text(if (response == null) "Consultando…" else "Registro indisponível. Feche e tente novamente.",
                        style = OpenCodeTextStyles.footnote, color = colors.secondaryText)
                    else pages.forEachIndexed { index, text ->
                        ActivityPages(if (index == 0) "Entrada original" else "Saída original · $index", if (index==0) "json" else language, text)
                    }
                }
            }
            call.error?.let { ActivityPages("Erro completo", null, it) }
        }
        val file = if (remote) null else call.fileReference
        if (file != null && !call.isRunningOrStreaming()) {
            HorizontalDivider(thickness = 0.5.dp, color = colors.border)
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = TranscriptMetrics.minimumHitSide)
                    .transcriptDragSource(
                        TranscriptDragPayload.AgentFile(file, context.server, context.directory),
                        cornerRadius = TranscriptMetrics.controlCornerRadius,
                    )
                    .clickable(role = Role.Button) { context.send(TranscriptAction.OpenFile(file)) }
                    .padding(horizontal = TranscriptMetrics.standard),
                horizontalArrangement = Arrangement.spacedBy(TranscriptMetrics.clustered),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val name = file.name
                val style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium)
                OpenCodeIcon(file.symbolName, contentDescription = null, size = OpenCodeIconSize.small, tint = colors.secondaryText)
                Text(stringResource(R.string.transcript_open_named, name), Modifier.weight(1f), style = style, color = colors.text, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                OpenCodeIcon("chevron.right", contentDescription = null, size = 14.dp, tint = colors.tertiaryText)
            }
        }
    }
}

@Composable
private fun ActivityButton(label: String, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = action),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = OpenCodeTextStyles.footnote, color = OpenCodeTheme.colors.text)
        OpenCodeIcon("chevron.right", null, size = 14.dp, tint = OpenCodeTheme.colors.tertiaryText)
    }
}

@Composable
private fun ActivityPages(label: String, language: String?, value: String, always: Boolean = false) {
    var visible by remember(label) { mutableStateOf(false) }
    if (!always) ActivityButton(if (visible) "Ocultar · $label" else label) { visible = !visible }
    if (!visible && !always) return
    var index by remember(label) { mutableStateOf(0) }
    val size = 4096
    val last = (value.length - 1).coerceAtLeast(0) / size
    val page = index.coerceIn(0,last)
    fun boundary(offset: Int): Int = if (offset in 1 until value.length && value[offset].isLowSurrogate()) offset-1 else minOf(offset,value.length)
    val text = value.substring(boundary(page*size), boundary((page+1)*size))
    if (page > 0) ActivityButton("Página anterior · ${page+1}/${last+1}") { index = page - 1 }
    if (language == "diff") {
        DiffPreview(remember(text) { DiffPreviewLines.lines(text, Int.MAX_VALUE) }, wraps = true)
    } else {
        val palette = SyntaxHighlighter.Palette.current
        val styled = remember(text, language, palette) {
            buildAnnotatedString {
                append(text)
                SyntaxHighlighter.applyHighlighting(text, language = language) { start, end, kind ->
                    addStyle(SpanStyle(color = palette.color(kind)), start, end)
                }
            }
        }
        SelectionContainer { Text(styled, style = TranscriptFonts.toolFont, color = OpenCodeTheme.colors.text) }
    }
    if (page < last) ActivityButton("Próxima página · ${page+1}/${last+1}") { index = page + 1 }
}

@Composable
private fun InlineQuestionView(entry: TranscriptEntry, id: String, call: OpenCodeToolCall, questions: List<OpenCodeQuestion>) {
    val disclosure = LocalTranscriptRowContext.current.disclosure
    val colors = OpenCodeTheme.colors
    val expanded = disclosure.isOpen(Kind, id)
    val summary = QuestionRowSummary(questions, call)
    val (lead, value) = summary.parts
    val lines = InlineQuestion.lines(questions, InlineQuestion.options(call), call.questionAnswers, summary.decline != null, summary.reason)
    val toggle = { disclosure.toggle(Kind, id, entry.id, crossFades = true) }
    val style = TranscriptFonts.metaFont()
    val expandedLabel = stringResource(R.string.transcript_expanded)
    val collapsedLabel = stringResource(R.string.transcript_collapsed)
    val hideQuestionLabel = stringResource(R.string.transcript_question_hide_click_label)
    val showQuestionLabel = stringResource(R.string.transcript_question_show_click_label)
    Column {
        val target = Modifier
            .rowClickable(onClick = toggle)
            .clearAndSetSemantics {
                contentDescription = summary.spoken
                stateDescription = if (expanded) expandedLabel else collapsedLabel
                role = Role.Button
                onClick(if (expanded) hideQuestionLabel else showQuestionLabel) { toggle(); true }
            }
        val headerModifier = Modifier.fillMaxWidth().rowHitTarget(target = target)
        if (isAccessibilityTextSize()) {
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = colors.secondaryText)) { append(lead) }
                    if (!expanded && value != null) withStyle(SpanStyle(color = colors.text)) { append(" · $value") }
                },
                headerModifier,
                style = style,
            )
        } else {
            // Top-aligned (one style, so the baselines agree): baseline alignment while
            // AnimatedVisibility adds or drops its text crashes compose-ui 1.12.1 (b/549552303;
            // see InlineToolGroupHeaderLabel).
            Row(headerModifier) {
                Text(lead, style = style, color = colors.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (value != null) {
                    AnimatedVisibility(!expanded, Modifier.weight(1f, fill = false), enter = DisclosedTransition.enter, exit = DisclosedTransition.exit) {
                        Text(" · $value", style = style, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        DisclosedBand(expanded) {
            Column {
                for (line in lines) InlineQuestionLine(line)
            }
        }
    }
}

@Composable
private fun InlineQuestionLine(line: InlineQuestion.Line) {
    val colors = OpenCodeTheme.colors
    val color = when (line.kind) {
        InlineQuestion.Line.Kind.Chosen, InlineQuestion.Line.Kind.Decision -> colors.text
        InlineQuestion.Line.Kind.Header, InlineQuestion.Line.Kind.Prompt, InlineQuestion.Line.Kind.Note -> colors.secondaryText
        InlineQuestion.Line.Kind.Unchosen -> colors.tertiaryText
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = InlineRowMetrics.rowPadding).semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SelectionContainer(Modifier.alignByBaseline().weight(1f, fill = false)) {
            Text(
                line.text,
                style = if (line.kind == InlineQuestion.Line.Kind.Header) {
                    OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold)
                } else {
                    OpenCodeTextStyles.subheadline
                },
                color = color,
            )
        }
        if (line.kind == InlineQuestion.Line.Kind.Chosen) {
            OpenCodeIcon("checkmark", contentDescription = stringResource(R.string.transcript_question_chosen_description), Modifier.align(Alignment.CenterVertically).size(12.dp), size = 12.dp, tint = colors.secondaryText)
        }
    }
}

// Bands

/**
 * An opened Used N group's or answered question's band: helper B's [TranscriptBand] on the
 * row's own disclosure spring ([BandClock]), drawn below the row while it closes.
 */
@Composable
private fun DisclosedBand(isOpen: Boolean, content: @Composable () -> Unit) {
    BandClock(isOpen, Modifier.fillMaxWidth()) {
        TranscriptBand(verticalPadding = InlineRowMetrics.bandPadding) { Column { content() } }
    }
}
