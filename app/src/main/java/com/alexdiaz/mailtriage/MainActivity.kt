@file:OptIn(ExperimentalMaterial3Api::class)

package com.alexdiaz.mailtriage

import android.os.Bundle
import android.text.format.DateUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.text.selection.SelectionContainer
import android.content.Intent
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.launch
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                App()
            }
        }
    }
}

private enum class Screen { INBOX, ACCOUNTS, SETTINGS, RULES, SPAM, REPORT }

@Composable
private fun App(vm: MainViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    var screen by remember { mutableStateOf(Screen.INBOX) }

    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val reader = state.reader

    val compose = state.compose
    var confirmDiscard by remember { mutableStateOf(false) }

    BackHandler(enabled = reader != null) { vm.closeReader() }
    BackHandler(enabled = reader == null && screen != Screen.INBOX) {
        screen = if (screen == Screen.RULES || screen == Screen.SPAM || screen == Screen.REPORT) Screen.SETTINGS else Screen.INBOX
    }

    val onArchive: (TriagedEmail) -> Unit = { e ->
        vm.archiveEmail(e)
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val r = snackbar.showSnackbar(
                message = "Archived", actionLabel = "Undo", duration = SnackbarDuration.Short
            )
            if (r == SnackbarResult.ActionPerformed) vm.undoDelete(e.key)
        }
    }

    val onDelete: (TriagedEmail) -> Unit = { e ->
        vm.deleteEmail(e)
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val r = snackbar.showSnackbar(
                message = "Moved to Trash", actionLabel = "Undo", duration = SnackbarDuration.Short
            )
            if (r == SnackbarResult.ActionPerformed) vm.undoDelete(e.key)
        }
    }

    BackHandler(enabled = compose != null) { confirmDiscard = true }
    if (confirmDiscard && compose != null) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard this ${compose.mode.title.lowercase()}?") },
            confirmButton = { TextButton(onClick = { confirmDiscard = false; vm.discardCompose() }) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } }
        )
    }
    LaunchedEffect(Unit) {
        vm.messages.collect { m ->
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(m, duration = SnackbarDuration.Short)
        }
    }

    LaunchedEffect(Unit) {
        vm.events.collect { ev ->
            snackbar.currentSnackbarData?.dismiss()
            val r = snackbar.showSnackbar(
                message = ev.message, actionLabel = "Undo", duration = SnackbarDuration.Long
            )
            if (r == SnackbarResult.ActionPerformed) vm.undoAuto(ev.keys)
        }
    }

    val onMove: (TriagedEmail, String) -> Unit = { e, folder ->
        vm.moveEmail(e, folder)
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val r = snackbar.showSnackbar(
                message = "Moved to ${folderLabel(folder)}", actionLabel = "Undo", duration = SnackbarDuration.Short
            )
            if (r == SnackbarResult.ActionPerformed) vm.undoDelete(e.key)
        }
    }
    var spamFor by remember { mutableStateOf<TriagedEmail?>(null) }
    val onSpam: (TriagedEmail) -> Unit = { e -> spamFor = e }
    spamFor?.let { e ->
        SpamChoiceDialog(
            e = e,
            onConfirm = { entry ->
                spamFor = null
                val more = vm.markSpam(e, entry)
                scope.launch {
                    snackbar.currentSnackbarData?.dismiss()
                    val r = snackbar.showSnackbar(
                        message = (if (entry == null) "Moved to Spam" else "Moved to Spam · ${entry.pattern} blocked") +
                            (if (more > 0) " · $more more from them" else ""),
                        actionLabel = "Undo", duration = SnackbarDuration.Short
                    )
                    if (r == SnackbarResult.ActionPerformed) vm.undoSpam(e.key)
                }
            },
            onDismiss = { spamFor = null }
        )
    }

    state.cleanup?.let { c -> CleanupDialog(c, state, vm) }
    state.resummarize?.let { r -> ResummarizeDialog(r, vm) }

    var showMove by remember { mutableStateOf(false) }
    if (reader == null) showMove = false
    if (showMove && reader != null) {
        MoveDialog(
            reader = reader,
            onPick = { folder -> showMove = false; onMove(reader.email, folder) },
            onRetry = vm::loadFolders,
            onDismiss = { showMove = false }
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    if (compose != null) Text(compose.mode.title)
                    else if (reader != null) Text("") else Text(
                        when (screen) {
                            Screen.INBOX -> "Mail Triage"
                            Screen.ACCOUNTS -> "Accounts"
                            Screen.SETTINGS -> "Settings"
                            Screen.RULES -> "Learned rules"
                            Screen.SPAM -> "Spam list"
                            Screen.REPORT -> "Sender report"
                        }
                    )
                },
                navigationIcon = {
                    if (compose != null) TextButton(onClick = { confirmDiscard = true }) { Text("‹ Discard") }
                    else if (reader != null) TextButton(onClick = vm::closeReader) { Text("‹ Back") }
                    else if (screen != Screen.INBOX) TextButton(onClick = { screen = Screen.INBOX }) { Text("‹ Back") }
                },
                actions = {
                    if (compose != null) {
                        Button(
                            onClick = vm::sendCompose,
                            enabled = !compose.sending && !compose.loadingAttachments,
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            if (compose.sending) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                            }
                            Text("Send")
                        }
                    } else if (reader != null) {
                        TextButton(onClick = { vm.loadFolders(); showMove = true }) { Text("Move") }
                        TextButton(onClick = { onSpam(reader.email) }) { Text("Spam") }
                        TextButton(onClick = { onArchive(reader.email) }) { Text("Archive") }
                        TextButton(onClick = { onDelete(reader.email) }) { Text("Delete") }
                    } else if (screen == Screen.INBOX) {
                        TextButton(onClick = { screen = Screen.ACCOUNTS }) { Text("Accounts") }
                        TextButton(onClick = { screen = Screen.SETTINGS }) { Text("Settings") }
                    }
                }
            )
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            if (compose != null) ComposeScreen(compose, vm, state.accounts)
            else if (reader != null) ReaderScreen(reader, vm, accountColor(state.accounts, reader.email.key))
            else when (screen) {
                Screen.INBOX -> InboxScreen(state, vm, onDelete, onArchive, onSpam)
                Screen.ACCOUNTS -> AccountsScreen(state, vm)
                Screen.SETTINGS -> SettingsScreen(state, vm,
                    onOpenRules = { screen = Screen.RULES }, onOpenSpam = { screen = Screen.SPAM },
                    onOpenReport = { if (state.report == null) vm.startReport(); screen = Screen.REPORT })
                Screen.REPORT -> ReportScreen(state, vm)
                Screen.RULES -> RulesScreen(state, vm)
                Screen.SPAM -> SpamListScreen(state, vm)
            }
        }
    }
}

// ------------------------------------------------------------------ Inbox

@Composable
private fun InboxScreen(
    state: UiState, vm: MainViewModel,
    onDelete: (TriagedEmail) -> Unit, onArchive: (TriagedEmail) -> Unit,
    onSpam: (TriagedEmail) -> Unit
) {
    var tab by remember { mutableIntStateOf(0) }
    var unreadOnly by remember { mutableStateOf(false) }
    // Emails you just read stay visible in the Unread view until you switch filters.
    val justRead = remember { mutableStateListOf<String>() }
    var accountId by remember { mutableStateOf<String?>(null) }     // null = all accounts
    if (accountId != null && state.accounts.none { it.id == accountId }) accountId = null
    val cats = Category.entries
    val inAccount = if (accountId == null) state.emails
        else state.emails.filter { it.key.startsWith("$accountId:") }
    val visible = if (unreadOnly) inAccount.filter { it.unread || it.key in justRead } else inAccount
    val onExpand: (TriagedEmail) -> Unit = { e ->
        if (e.unread) { if (unreadOnly) justRead += e.key; vm.markRead(e) }
    }
    val shown = visible.filter { it.category == cats[tab] }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (state.lastRefresh == 0L) "Never checked"
                    else "Checked " + DateUtils.getRelativeTimeSpanString(state.lastRefresh),
                    style = MaterialTheme.typography.labelMedium
                )
                if (state.status.isNotBlank()) {
                    Text(state.status, style = MaterialTheme.typography.bodySmall, maxLines = 4)
                }
            }
            Button(onClick = vm::refresh, enabled = !state.refreshing) {
                if (state.refreshing) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text("Refresh")
            }
        }

        if (state.settings.dailyDigest && state.settings.claudeApiKey.isNotBlank()) {
            DigestCard(state.digest, onUpdate = { vm.updateDigest(force = true) })
        }

        Row(
            Modifier.padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(selected = !unreadOnly, onClick = { unreadOnly = false; justRead.clear() },
                label = { Text("All (${inAccount.size})") })
            FilterChip(selected = unreadOnly, onClick = { unreadOnly = true; justRead.clear() },
                label = { Text("Unread (${inAccount.count { it.unread }})") })
        }

        if (state.accounts.size > 1) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(selected = accountId == null, onClick = { accountId = null },
                    label = { Text("All accounts") })
                state.accounts.forEach { a ->
                    val n = state.emails.count { it.key.startsWith("${a.id}:") }
                    FilterChip(
                        selected = accountId == a.id,
                        onClick = { accountId = if (accountId == a.id) null else a.id },
                        leadingIcon = {
                            Box(Modifier.size(10.dp).clip(CircleShape).background(Color(a.color)))
                        },
                        label = { Text("${a.email.substringBefore('@')} ($n)") }
                    )
                }
            }
        }

        TabRow(selectedTabIndex = tab) {
            cats.forEachIndexed { i, c ->
                val n = visible.count { it.category == c }
                Tab(selected = tab == i, onClick = { tab = i }, text = {
                    Text("${c.name.lowercase().replaceFirstChar { it.uppercase() }} ($n)")
                })
            }
        }

        if (shown.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (state.accounts.isEmpty()) "Add an account to get started"
                    else if (unreadOnly) "No unread emails here"
                    else "Nothing here",
                    style = MaterialTheme.typography.bodyLarge
                )
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(shown, key = { it.key }) { email -> SwipeActions(email, onDelete, onArchive) { EmailCard(email, vm, accountColor(state.accounts, email.key), onArchive, onExpand, onSpam) } }
            }
        }
    }
}

/** Color of the account an email belongs to (gray if the account was removed). */
private fun accountColor(accounts: List<MailAccount>, key: String): Color =
    accounts.firstOrNull { key.startsWith("${it.id}:") }?.let { Color(it.color) } ?: Color(0xFF9E9E9E)

/** The "Today" digest card: collapsible, with an Update button. */
@Composable
private fun DigestCard(d: DigestState, onUpdate: () -> Unit) {
    val today = remember { SpamList.today() }
    var open by rememberSaveable(d.generatedAt) { mutableStateOf(d.day == today) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(Modifier.clickable { open = !open }, verticalAlignment = Alignment.CenterVertically) {
                Text("Today", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (d.loading) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    when {
                        d.loading -> "Writing…"
                        d.generatedAt == 0L -> ""
                        d.day != today -> "from " + DateUtils.formatDateTime(ctx, d.generatedAt, DateUtils.FORMAT_SHOW_DATE)
                        else -> DateUtils.formatDateTime(ctx, d.generatedAt, DateUtils.FORMAT_SHOW_TIME)
                    },
                    style = MaterialTheme.typography.labelSmall
                )
                Text(if (open) "  ▲" else "  ▼", style = MaterialTheme.typography.labelSmall)
            }
            if (open) {
                Spacer(Modifier.height(6.dp))
                when {
                    d.text.isNotBlank() -> d.text.lines().filter { it.isNotBlank() }.forEach { line ->
                        val header = line.trimEnd().endsWith(":") && !line.trimStart().startsWith("•")
                        Text(
                            line.trim(),
                            style = if (header) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodySmall,
                            fontWeight = if (header) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.padding(top = if (header) 6.dp else 1.dp)
                        )
                    }
                    !d.loading -> Text(
                        "Tap Refresh, or Update below, to get today's summary.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                d.error?.let { Text("Couldn't write the digest: $it", color = Color(0xFFD32F2F), style = MaterialTheme.typography.bodySmall) }
                TextButton(onClick = onUpdate, enabled = !d.loading, contentPadding = PaddingValues(0.dp)) {
                    Text("Update")
                }
            }
        }
    }
}

private fun priorityColor(p: Int) = when (p) {
    1 -> Color(0xFFD32F2F)
    2 -> Color(0xFFF57C00)
    3 -> Color(0xFFFBC02D)
    4 -> Color(0xFF64B5F6)
    else -> Color(0xFF9E9E9E)
}

@Composable
private fun EmailCard(
    e: TriagedEmail, vm: MainViewModel, acctColor: Color,
    onArchive: (TriagedEmail) -> Unit, onExpand: (TriagedEmail) -> Unit,
    onSpam: (TriagedEmail) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().clickable {
        expanded = !expanded
        if (expanded) onExpand(e)
    }) {
      Row(Modifier.height(IntrinsicSize.Min)) {
        Box(Modifier.width(6.dp).fillMaxHeight().background(acctColor))
        Column(Modifier.weight(1f).padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(priorityColor(e.priority)))
                Spacer(Modifier.width(8.dp))
                Text(
                    e.from.substringBefore(" <"),
                    fontWeight = if (e.unread) FontWeight.ExtraBold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    DateUtils.getRelativeTimeSpanString(e.dateMillis).toString(),
                    style = MaterialTheme.typography.labelSmall
                )
            }
            Text(
                e.subject, style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (e.unread) FontWeight.Bold else FontWeight.Normal, maxLines = if (expanded) 4 else 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            Text(
                e.summary, style = MaterialTheme.typography.bodySmall,
                maxLines = if (expanded) 10 else 2, overflow = TextOverflow.Ellipsis
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    e.accountEmail, style = MaterialTheme.typography.labelSmall, fontSize = 10.sp,
                    color = acctColor, fontWeight = FontWeight.SemiBold
                )
                if (!e.aiSummarized) Text(
                    " · preview", style = MaterialTheme.typography.labelSmall, fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.outline
                )
            }
            if (expanded) {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(onClick = { vm.openEmail(e) }) { Text("Open") }
                    FilledTonalButton(onClick = { onArchive(e) }) { Text("Archive") }
                    OutlinedButton(onClick = { onSpam(e) }) { Text("Spam") }
                    Category.entries.filter { it != e.category }.forEach { c ->
                        AssistChip(
                            onClick = { vm.recategorize(e, c) },
                            label = { Text("Move to ${c.name.lowercase()}") }
                        )
                    }
                }
            }
        }
      }
    }
}

@Composable
private fun SwipeActions(
    e: TriagedEmail,
    onDelete: (TriagedEmail) -> Unit,
    onArchive: (TriagedEmail) -> Unit,
    content: @Composable () -> Unit
) {
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            when (value) {
                SwipeToDismissBoxValue.StartToEnd -> { onDelete(e); true }    // swipe right
                SwipeToDismissBoxValue.EndToStart -> { onArchive(e); true }   // swipe left
                else -> false
            }
        },
        positionalThreshold = { total -> total * 0.4f }
    )
    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = true,
        enableDismissFromEndToStart = true,
        backgroundContent = {
            val toRight = dismissState.dismissDirection == SwipeToDismissBoxValue.StartToEnd
            val toLeft = dismissState.dismissDirection == SwipeToDismissBoxValue.EndToStart
            Box(
                Modifier.fillMaxSize().clip(MaterialTheme.shapes.medium)
                    .background(
                        when {
                            toRight -> Color(0xFFD32F2F)
                            toLeft -> Color(0xFF2E7D32)
                            else -> Color.Transparent
                        }
                    )
                    .padding(horizontal = 20.dp),
                contentAlignment = if (toLeft) Alignment.CenterEnd else Alignment.CenterStart
            ) {
                if (toRight) Text("🗑  Delete", color = Color.White, fontWeight = FontWeight.SemiBold)
                if (toLeft) Text("Archive  📥", color = Color.White, fontWeight = FontWeight.SemiBold)
            }
        }
    ) { content() }
}

@Composable
private fun MoveDialog(
    reader: ReaderState,
    onPick: (String) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Move to folder") },
        text = {
            when {
                reader.foldersError != null -> Column {
                    Text(reader.foldersError!!)
                    TextButton(onClick = onRetry) { Text("Try again") }
                }
                reader.folders == null -> Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                reader.folders!!.isEmpty() -> Text("This account has no other folders.")
                else -> LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(reader.folders!!) { f ->
                        Text(
                            folderLabel(f),
                            modifier = Modifier.fillMaxWidth().clickable { onPick(f) }.padding(vertical = 12.dp),
                            style = MaterialTheme.typography.bodyLarge
                        )
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

// ------------------------------------------------------------------ Reader

@Composable
private fun ReaderScreen(r: ReaderState, vm: MainViewModel, acctColor: Color) {
    var showImages by remember(r.email.key) { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(r.full?.subject ?: r.email.subject, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(acctColor))
                Spacer(Modifier.width(6.dp))
                Text(r.email.accountEmail, style = MaterialTheme.typography.labelMedium,
                    color = acctColor, fontWeight = FontWeight.SemiBold)
            }
            Text("From: " + (r.full?.from ?: r.email.from), style = MaterialTheme.typography.bodySmall)
            r.full?.to?.takeIf { it.isNotBlank() }?.let {
                Text("To: $it", style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text(
                DateUtils.formatDateTime(
                    ctx, r.email.dateMillis,
                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR
                ),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline
            )
            if (r.email.summary.isNotBlank() && r.email.aiSummarized) {
                Spacer(Modifier.height(6.dp))
                Text("Summary: " + r.email.summary, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            }
            if (r.full != null) {
                if (r.full!!.attachmentNames.isNotEmpty()) {
                    Text(
                        "📎 " + r.full!!.attachmentNames.joinToString(", "),
                        style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Button(onClick = { vm.startCompose(ComposeMode.REPLY) }) { Text("Reply") }
                    FilledTonalButton(onClick = { vm.startCompose(ComposeMode.REPLY_ALL) }) { Text("Reply all") }
                    FilledTonalButton(onClick = { vm.startCompose(ComposeMode.FORWARD) }) { Text("Forward") }
                }
            }
            if (r.full?.html != null && !showImages) {
                TextButton(onClick = { showImages = true }, contentPadding = PaddingValues(0.dp)) {
                    Text("Show images")
                }
            }
        }
        HorizontalDivider()
        when {
            r.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            r.error != null -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(r.error!!, style = MaterialTheme.typography.bodyMedium)
            }
            r.full?.html != null -> EmailWebView(r.full!!.html!!, showImages)
            else -> SelectionContainer {
                Text(
                    r.full?.text.orEmpty().ifBlank { "(This email has no text content)" },
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}

/** Renders the email's HTML. Scripts are off, links open in your browser, remote images only on request. */
@Composable
private fun EmailWebView(html: String, showImages: Boolean) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = true
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                        return true
                    }
                }
            }
        },
        update = { web ->
            val key = "${html.hashCode()}:$showImages"
            if (web.tag != key) {
                web.tag = key
                web.settings.blockNetworkImage = !showImages
                web.settings.loadsImagesAutomatically = true
                web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
            }
        }
    )
}

// ------------------------------------------------------------------ Accounts

@Composable
private fun AccountsScreen(state: UiState, vm: MainViewModel) {
    var provider by remember { mutableStateOf(Provider.GMAIL) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }

    var reauthId by remember { mutableStateOf<String?>(null) }
    val reauthLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        reauthId?.let { vm.finishOutlookReauth(it, res.data) }
        reauthId = null
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        vm.finishOutlookSignIn(email, res.data)
        email = ""
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Connected", style = MaterialTheme.typography.titleMedium)
        if (state.accounts.isEmpty()) Text("No accounts yet.")
        state.accounts.forEach { a ->
            var picking by remember(a.id) { mutableStateOf(false) }
            Card(Modifier.fillMaxWidth()) {
              Row(Modifier.height(IntrinsicSize.Min)) {
                Box(Modifier.width(6.dp).fillMaxHeight().background(Color(a.color)))
                Column(Modifier.weight(1f).padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(28.dp).clip(CircleShape).background(Color(a.color))
                                .clickable { picking = !picking }
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(a.email, fontWeight = FontWeight.SemiBold)
                            Text(a.provider.label + " · tap the circle to change color",
                                style = MaterialTheme.typography.labelSmall)
                        }
                        if (a.provider.oauth) {
                            TextButton(onClick = {
                                reauthId = a.id
                                vm.signInAgainIntentFor(a)?.let { reauthLauncher.launch(it) }
                            }) { Text("Sign in again") }
                        }
                        TextButton(onClick = { vm.removeAccount(a) }) { Text("Remove") }
                    }
                    if (picking) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            AccountColors.palette.forEach { c ->
                                val selected = c == a.color
                                Box(
                                    Modifier.size(if (selected) 34.dp else 28.dp).clip(CircleShape)
                                        .background(Color(c))
                                        .clickable { vm.setAccountColor(a.id, c); picking = false },
                                    contentAlignment = Alignment.Center
                                ) { if (selected) Text("✓", color = Color.White, fontWeight = FontWeight.Bold) }
                            }
                        }
                    }
                }
              }
            }
        }

        HorizontalDivider()
        Text("Add account", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Provider.entries.forEach { p ->
                FilterChip(selected = provider == p, onClick = { provider = p }, label = { Text(p.label) })
            }
        }
        OutlinedTextField(
            value = email, onValueChange = { email = it }, label = { Text("Email address") },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email)
        )

        if (provider.oauth) {
            Text(
                "Microsoft requires signing in through its own page. " +
                    "Make sure your Azure client ID is saved in Settings.",
                style = MaterialTheme.typography.bodySmall
            )
            Button(
                onClick = { vm.signInIntentFor(email)?.let { launcher.launch(it) } },
                enabled = email.contains("@")
            ) { Text("Sign in with Microsoft") }
        } else {
            if (provider == Provider.OTHER) {
                OutlinedTextField(
                    value = host, onValueChange = { host = it }, label = { Text("IMAP server (e.g. imap.example.com)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
            }
            OutlinedTextField(
                value = password, onValueChange = { password = it }, label = { Text("App password") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation()
            )
            Text(appPasswordHelp(provider), style = MaterialTheme.typography.bodySmall)
            Button(
                onClick = {
                    vm.addPasswordAccount(provider, email, password, host)
                    email = ""; password = ""; host = ""
                },
                enabled = email.contains("@") && password.isNotBlank() &&
                    (provider != Provider.OTHER || host.isNotBlank())
            ) { Text("Add account") }
        }
        if (state.status.isNotBlank()) Text(state.status, style = MaterialTheme.typography.bodySmall)
    }
}

private fun appPasswordHelp(p: Provider) = when (p) {
    Provider.GMAIL -> "Turn on 2-Step Verification, then create an app password at myaccount.google.com/apppasswords."
    Provider.AOL -> "AOL: Account Security → Generate app password."
    Provider.YAHOO -> "Yahoo: Account Security → Generate app password."
    else -> "Use your provider's app password if it offers one."
}

// ------------------------------------------------------------------ Learned rules

@Composable
private fun RulesScreen(state: UiState, vm: MainViewModel) {
    val need = state.settings.learnAfter
    if (state.rules.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                "Nothing learned yet. Delete, move or re-sort a few emails and the app will start " +
                    "doing the same for similar ones from that sender.",
                style = MaterialTheme.typography.bodyMedium
            )
        }
        return
    }
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(state.rules, key = { it.key }) { r ->
            val active = r.enabled && r.count >= need
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(r.describe(), fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        Text(
                            when {
                                !r.enabled -> "Paused"
                                active -> "Active"
                                else -> "Learning ${r.count}/$need"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (active) Color(0xFF2E7D32) else MaterialTheme.colorScheme.outline
                        )
                    }
                    Text("From: ${r.sender}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "Subject like: ${r.subjectPattern.ifBlank { "(empty)" }}",
                        style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "Done by you ${r.count}× · by the app ${r.applied}×",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline
                    )
                    Row {
                        TextButton(onClick = { vm.toggleRule(r.key) }) { Text(if (r.enabled) "Pause" else "Resume") }
                        TextButton(onClick = { vm.removeRule(r.key) }) { Text("Remove") }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ Sender report

private data class SpamAsk(val match: SpamMatch, val pattern: String, val example: String, val count: Int)

@Composable
private fun ReportScreen(state: UiState, vm: MainViewModel) {
    val r = state.report
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var expanded by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var ask by remember { mutableStateOf<SpamAsk?>(null) }
    ask?.let { a ->
        AlertDialog(
            onDismissRequest = { ask = null },
            title = { Text("Move to Spam?") },
            text = {
                Text(
                    "Moves all ${a.count} inbox email" + (if (a.count == 1) "" else "s") +
                        " from ${a.pattern} to Spam, in every account, and blocks " +
                        (if (a.match == SpamMatch.DOMAIN) "the whole domain" else "this sender") +
                        " from now on. You can still find them in each account's Spam folder."
                )
            },
            confirmButton = {
                Button(onClick = { vm.spamFromReport(a.match, a.pattern, a.example, a.count); ask = null }) {
                    Text("Move to Spam")
                }
            },
            dismissButton = { TextButton(onClick = { ask = null }) { Text("Cancel") } }
        )
    }
    if (r == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Button(onClick = vm::startReport) { Text("Build sender report") }
        }
        return
    }
    val q = query.trim().lowercase()
    val rows = if (q.isEmpty()) r.rows else r.rows.filter { row ->
        row.domain.contains(q) || row.addresses.any { it.address.contains(q) || it.name.lowercase().contains(q) }
    }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            if (r.scanning) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                Text("Counting senders… ${r.progress}", style = MaterialTheme.typography.bodySmall)
            } else {
                Text(
                    "${r.totalEmails} inbox emails from ${r.rows.size} domains, most first",
                    style = MaterialTheme.typography.titleSmall
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = vm::startReport) { Text("Recount") }
                    Button(onClick = { shareCsv(ctx, vm.reportCsv()) }) { Text("Share as spreadsheet (CSV)") }
                }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, label = { Text("Search domain or sender") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
            }
            r.busy?.let { b ->
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(b, style = MaterialTheme.typography.bodySmall)
            }
            r.errors.forEach { Text(it, color = Color(0xFFD32F2F), style = MaterialTheme.typography.bodySmall) }
        }
        val idle = r.busy == null && !r.scanning
        LazyColumn(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(rows, key = { it.domain }) { row ->
                val open = expanded == row.domain
                val blocked = vm.isBlockedDomain(row.domain)
                Card(Modifier.fillMaxWidth().clickable { expanded = if (open) null else row.domain }) {
                    Column(Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                row.total.toString(), fontWeight = FontWeight.Bold,
                                modifier = Modifier.width(48.dp), style = MaterialTheme.typography.titleMedium
                            )
                            Column(Modifier.weight(1f)) {
                                Text(row.domain, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    state.accounts.forEach { a ->
                                        val n = row.perAccount[a.id] ?: 0
                                        if (n > 0) {
                                            Box(Modifier.size(8.dp).clip(CircleShape).background(Color(a.color)))
                                            Text(" $n  ", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                    Text(
                                        "${row.addresses.size} sender" + if (row.addresses.size == 1) "" else "s",
                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline
                                    )
                                }
                            }
                            if (blocked) Text("Blocked", style = MaterialTheme.typography.labelSmall, color = Color(0xFFD32F2F))
                        }
                        if (open) {
                            Spacer(Modifier.height(8.dp))
                            if (row.domain !in SpamList.freeProviders && row.domain != "(no domain)") {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(enabled = idle, onClick = {
                                        ask = SpamAsk(SpamMatch.DOMAIN, row.domain,
                                            row.addresses.firstOrNull()?.latestSubject.orEmpty(), row.total)
                                    }) { Text("Spam all ${row.total}") }
                                    if (!blocked) OutlinedButton(enabled = idle, onClick = {
                                        vm.blockFromReport(SpamMatch.DOMAIN, row.domain,
                                            row.addresses.firstOrNull()?.latestSubject.orEmpty(), row.total)
                                    }) { Text("Only block domain") }
                                }
                            }
                            row.addresses.forEach { a ->
                                val aBlocked = blocked || vm.isBlockedAddress(a.address)
                                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text("${a.count}", modifier = Modifier.width(40.dp), style = MaterialTheme.typography.bodySmall)
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            if (a.name.isNotBlank()) "${a.name} <${a.address}>" else a.address,
                                            style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis
                                        )
                                        if (a.latestSubject.isNotBlank()) Text(
                                            a.latestSubject, style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.outline, maxLines = 1, overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (aBlocked) Text("Blocked ", style = MaterialTheme.typography.labelSmall, color = Color(0xFFD32F2F))
                                    else TextButton(enabled = idle, onClick = {
                                        vm.blockFromReport(SpamMatch.ADDRESS, a.address, a.latestSubject, a.count)
                                    }) { Text("Block") }
                                    TextButton(enabled = idle, onClick = {
                                        ask = SpamAsk(SpamMatch.ADDRESS, a.address, a.latestSubject, a.count)
                                    }) { Text("Spam", color = Color(0xFFD32F2F)) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Saves the CSV to the app's cache and opens Android's share sheet (Drive, Gmail, etc.). */
private fun shareCsv(ctx: android.content.Context, csv: String) {
    val dir = java.io.File(ctx.cacheDir, "reports").apply { mkdirs() }
    val stamp = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
    val file = java.io.File(dir, "Mail senders $stamp.csv")
    file.writeText("\uFEFF" + csv)   // BOM so Excel reads accents correctly
    val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "com.alexdiaz.mailtriage.files", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/csv"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "Mail senders by domain ($stamp)")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(send, "Share sender report"))
}

// ------------------------------------------------------------------ Re-summarize

@Composable
private fun ResummarizeDialog(r: ResummarizeState, vm: MainViewModel) {
    val running = r.phase == ResummarizeState.Phase.RUNNING
    AlertDialog(
        onDismissRequest = { if (!running) vm.closeResummarize() },
        title = {
            Text(when (r.phase) {
                ResummarizeState.Phase.ESTIMATE -> "Re-summarize with Claude"
                ResummarizeState.Phase.RUNNING -> "Summarizing…"
                ResummarizeState.Phase.DONE -> "Done"
            })
        },
        text = {
            Column {
                when (r.phase) {
                    ResummarizeState.Phase.ESTIMATE -> {
                        Text(r.estimate)
                        if (r.count > 0) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "The app downloads each email's text again and sends it to Claude in batches. " +
                                    "Categories you changed by hand are kept. Today's digest is rewritten at the end.",
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline
                            )
                        }
                    }
                    ResummarizeState.Phase.RUNNING -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                        Text(r.progress, style = MaterialTheme.typography.bodySmall)
                    }
                    ResummarizeState.Phase.DONE -> Text(r.result)
                }
                r.errors.forEach { Text(it, color = Color(0xFFD32F2F), style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            when (r.phase) {
                ResummarizeState.Phase.ESTIMATE ->
                    if (r.count > 0) Button(onClick = vm::confirmResummarize) { Text("Summarize ${r.count}") }
                    else TextButton(onClick = vm::closeResummarize) { Text("Close") }
                ResummarizeState.Phase.DONE -> TextButton(onClick = vm::closeResummarize) { Text("Close") }
                else -> {}
            }
        },
        dismissButton = {
            if (r.phase == ResummarizeState.Phase.ESTIMATE && r.count > 0) {
                TextButton(onClick = vm::closeResummarize) { Text("Cancel") }
            }
        }
    )
}

// ------------------------------------------------------------------ Whole-inbox cleanup

@Composable
private fun CleanupDialog(c: CleanupState, state: UiState, vm: MainViewModel) {
    val busy = c.phase == CleanupState.Phase.SCANNING || c.phase == CleanupState.Phase.MOVING
    AlertDialog(
        onDismissRequest = { if (!busy) vm.closeCleanup() },
        title = {
            Text(when (c.phase) {
                CleanupState.Phase.SCANNING -> "Checking your inboxes…"
                CleanupState.Phase.REVIEW -> if (c.total == 0) "No spam found" else "${c.total} emails match your spam list"
                CleanupState.Phase.MOVING -> "Moving to Spam…"
                CleanupState.Phase.DONE -> "Done"
            })
        },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    Text(c.progress, style = MaterialTheme.typography.bodySmall)
                    if (c.phase == CleanupState.Phase.SCANNING) Text(
                        "Only senders and subjects are read. Nothing moves until you confirm.",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline
                    )
                }
                if (c.phase == CleanupState.Phase.REVIEW && c.total > 0) {
                    // Per account
                    state.accounts.forEach { a ->
                        val n = c.hits[a.id]?.size ?: 0
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(10.dp).clip(CircleShape).background(Color(a.color)))
                            Spacer(Modifier.width(6.dp))
                            Text("${a.email}: $n", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    // Per spam-list entry
                    Text("Caught by", style = MaterialTheme.typography.labelLarge)
                    val byEntry = c.hits.values.flatten().groupingBy { it.entryId }.eachCount()
                        .entries.sortedByDescending { it.value }
                    byEntry.forEach { (id, n) ->
                        val en = state.spamList.firstOrNull { it.id == id }
                        Text("$n × ${en?.pattern ?: "?"}", style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("Examples", style = MaterialTheme.typography.labelLarge)
                    c.hits.values.flatten().take(40).forEach { h ->
                        Text(
                            "${h.from.substringBefore(" <")} — ${h.subject}",
                            style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "They go to each account's Spam folder, where you can still find them. " +
                            "If an entry looks wrong, cancel, switch it off in the spam list, and check again.",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline
                    )
                }
                if (c.phase == CleanupState.Phase.DONE) Text(c.result)
                c.errors.forEach { Text(it, color = Color(0xFFD32F2F), style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            when (c.phase) {
                CleanupState.Phase.REVIEW ->
                    if (c.total > 0) Button(onClick = vm::confirmCleanup) { Text("Move ${c.total} to Spam") }
                    else TextButton(onClick = vm::closeCleanup) { Text("Close") }
                CleanupState.Phase.DONE -> TextButton(onClick = vm::closeCleanup) { Text("Close") }
                else -> {}
            }
        },
        dismissButton = {
            if (c.phase == CleanupState.Phase.SCANNING || (c.phase == CleanupState.Phase.REVIEW && c.total > 0)) {
                TextButton(onClick = vm::closeCleanup) { Text("Cancel") }
            }
        }
    )
}

// ------------------------------------------------------------------ Compose

@Composable
private fun ComposeScreen(c: ComposeState, vm: MainViewModel, accounts: List<MailAccount>) {
    val acct = accounts.firstOrNull { c.emailKey.startsWith("${it.id}:") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        vm.addAttachments(uris)
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (acct != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(Color(acct.color)))
            Spacer(Modifier.width(6.dp))
            Text("From: ${acct.email}", style = MaterialTheme.typography.labelMedium,
                color = Color(acct.color), fontWeight = FontWeight.SemiBold)
        }
        OutlinedTextField(
            value = c.to, onValueChange = { v -> vm.updateCompose { it.copy(to = v) } },
            label = { Text("To") }, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email)
        )
        OutlinedTextField(
            value = c.cc, onValueChange = { v -> vm.updateCompose { it.copy(cc = v) } },
            label = { Text("Cc") }, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email)
        )
        OutlinedTextField(
            value = c.subject, onValueChange = { v -> vm.updateCompose { it.copy(subject = v) } },
            label = { Text("Subject") }, singleLine = true, modifier = Modifier.fillMaxWidth()
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("📎 Attach files") }
            Spacer(Modifier.width(8.dp))
            if (c.loadingAttachments) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
                Text("Getting the original attachments…", style = MaterialTheme.typography.labelSmall)
            }
        }
        c.attachments.forEachIndexed { i, a ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${a.name}  (${formatSize(a.bytes.size.toLong())})",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                TextButton(onClick = { vm.removeAttachment(i) }) { Text("Remove") }
            }
        }
        if (c.attachments.isNotEmpty()) {
            Text(
                "Total ${formatSize(c.attachments.sumOf { it.bytes.size.toLong() })} (limit about 20 MB)",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline
            )
        }

        c.error?.let { Text(it, color = Color(0xFFD32F2F), style = MaterialTheme.typography.bodySmall) }

        OutlinedTextField(
            value = c.body, onValueChange = { v -> vm.updateCompose { it.copy(body = v) } },
            label = { Text("Message") }, modifier = Modifier.fillMaxWidth(), minLines = 12
        )
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1_048_576 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1_048_576.0)
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

// ------------------------------------------------------------------ Spam

/** Spam button: choose what else to block besides moving this email. */
@Composable
private fun SpamChoiceDialog(e: TriagedEmail, onConfirm: (SpamEntry?) -> Unit, onDismiss: () -> Unit) {
    val addr = remember(e.key) { SpamList.addressEntry(e) }
    val dom = remember(e.key) { SpamList.domainEntry(e) }
    var choice by remember(e.key) { mutableIntStateOf(0) }   // 0 address, 1 domain, 2 only this email
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Move to Spam") },
        text = {
            Column {
                Text(e.from, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(8.dp))
                SpamOption(choice == 0, { choice = 0 }, "Block this sender", addr.pattern)
                if (dom != null) SpamOption(choice == 1, { choice = 1 }, "Block the whole domain", "everything from ${dom.pattern}")
                SpamOption(choice == 2, { choice = 2 }, "Only this email", "don't add anything to the spam list")
            }
        },
        confirmButton = {
            Button(onClick = {
                onConfirm(when (choice) { 0 -> addr; 1 -> dom; else -> null })
            }) { Text("Move to Spam") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun SpamOption(selected: Boolean, onClick: () -> Unit, title: String, sub: String) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column {
            Text(title)
            Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
        }
    }
}

@Composable
private fun SpamListScreen(state: UiState, vm: MainViewModel) {
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<SpamEntry?>(null) }
    var adding by remember { mutableStateOf(false) }
    val q = query.trim().lowercase()
    val shown = state.spamList.filter {
        q.isEmpty() || it.pattern.lowercase().contains(q) || it.example.lowercase().contains(q)
    }

    if (adding || editing != null) {
        SpamEntryDialog(
            initial = editing,
            onSave = { vm.upsertSpamEntry(it); adding = false; editing = null },
            onDismiss = { adding = false; editing = null }
        )
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = query, onValueChange = { query = it }, label = { Text("Search") },
                singleLine = true, modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = { adding = true }) { Text("Add") }
        }
        OutlinedButton(
            onClick = vm::startCleanup, enabled = state.accounts.isNotEmpty(),
            modifier = Modifier.padding(horizontal = 12.dp)
        ) { Text("Check whole inbox against this list") }
        Text(
            "${state.spamList.count { it.block }} active · ${state.spamList.count { !it.block }} off. " +
                "Switched-off entries are kept so you remember you allowed them.",
            style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 16.dp)
        )
        LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(shown, key = { it.id }) { en ->
                Card(Modifier.fillMaxWidth().clickable { editing = en }) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(en.pattern, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = if (en.block) Color.Unspecified else MaterialTheme.colorScheme.outline)
                            Text(en.match.label, style = MaterialTheme.typography.labelSmall)
                            if (en.example.isNotBlank()) Text(
                                "e.g. " + en.example, style = MaterialTheme.typography.bodySmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                listOfNotNull(
                                    if (en.timesSeen > 0) "caught ${en.timesSeen}×" else null,
                                    en.lastSeen.ifBlank { null }?.let { "last $it" },
                                    en.source.ifBlank { null }
                                ).joinToString(" · "),
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline
                            )
                        }
                        Switch(checked = en.block, onCheckedChange = { vm.toggleSpamEntry(en.id) })
                    }
                }
            }
        }
    }
}

@Composable
private fun SpamEntryDialog(initial: SpamEntry?, onSave: (SpamEntry) -> Unit, onDismiss: () -> Unit, vm: MainViewModel = viewModel()) {
    var match by remember { mutableStateOf(initial?.match ?: SpamMatch.ADDRESS) }
    var pattern by remember { mutableStateOf(initial?.pattern ?: "") }
    var block by remember { mutableStateOf(initial?.block ?: true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Add to spam list" else "Edit entry") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SpamMatch.entries.forEach { m ->
                        FilterChip(selected = match == m, onClick = { match = m }, label = { Text(m.label) })
                    }
                }
                OutlinedTextField(
                    value = pattern, onValueChange = { pattern = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    label = {
                        Text(when (match) {
                            SpamMatch.DOMAIN -> "Domain, e.g. deals.example.com"
                            SpamMatch.ADDRESS -> "Email address"
                            SpamMatch.NAME -> "Text in the sender's name"
                            SpamMatch.SUBJECT -> "Text in the subject"
                        })
                    }
                )
                if (match == SpamMatch.DOMAIN && pattern.trim().lowercase() in SpamList.freeProviders) {
                    Text(
                        "That would block everyone on ${pattern.trim()}. Block a single address instead.",
                        color = Color(0xFFD32F2F), style = MaterialTheme.typography.bodySmall
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Block", modifier = Modifier.weight(1f))
                    Switch(checked = block, onCheckedChange = { block = it })
                }
                if (initial != null) {
                    TextButton(onClick = { vm.deleteSpamEntry(initial.id); onDismiss() }) {
                        Text("Delete entry", color = Color(0xFFD32F2F))
                    }
                }
            }
        },
        confirmButton = {
            val clean = pattern.trim()
            val bad = clean.isEmpty() || (match == SpamMatch.DOMAIN && clean.lowercase() in SpamList.freeProviders)
            Button(enabled = !bad, onClick = {
                onSave(
                    (initial ?: SpamEntry(match = match, pattern = clean, source = "Added by you", lastSeen = ""))
                        .copy(match = match, pattern = clean.removePrefix("@"), block = block)
                )
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

// ------------------------------------------------------------------ Settings

@Composable
private fun SettingsScreen(
    state: UiState, vm: MainViewModel, onOpenRules: () -> Unit, onOpenSpam: () -> Unit,
    onOpenReport: () -> Unit
) {
    var key by remember(state.settings) { mutableStateOf(state.settings.claudeApiKey) }
    var model by remember(state.settings) { mutableStateOf(state.settings.claudeModel) }
    var clientId by remember(state.settings) { mutableStateOf(state.settings.azureClientId) }
    var max by remember(state.settings) { mutableStateOf(state.settings.maxPerAccount.toString()) }
    var autoLearn by remember(state.settings) { mutableStateOf(state.settings.autoLearn) }
    var dailyDigest by remember(state.settings) { mutableStateOf(state.settings.dailyDigest) }
    var learnAfter by remember(state.settings) { mutableStateOf(state.settings.learnAfter.toString()) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        OutlinedTextField(
            value = key, onValueChange = { key = it }, label = { Text("Claude API key") },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation()
        )
        Text(
            "From console.anthropic.com → API Keys. Without a key, the app sorts with built-in rules and shows previews instead of summaries.",
            style = MaterialTheme.typography.bodySmall
        )
        OutlinedTextField(
            value = model, onValueChange = { model = it }, label = { Text("Claude model") },
            singleLine = true, modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = clientId, onValueChange = { clientId = it }, label = { Text("Azure client ID (for Hotmail/Outlook)") },
            singleLine = true, modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = max, onValueChange = { max = it.filter(Char::isDigit) },
            label = { Text("Newest emails to load per account") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )
        Text(
            "When you delete or move emails, older ones fill the list on the next refresh. " +
                "Claude summarizes each email only once.",
            style = MaterialTheme.typography.bodySmall
        )
        Button(onClick = {
            vm.saveSettings(
                AppSettings(
                    claudeApiKey = key,
                    claudeModel = model.ifBlank { "claude-haiku-5-5" },
                    azureClientId = clientId,
                    maxPerAccount = max.toIntOrNull()?.coerceIn(10, 1000) ?: 200,
                    autoLearn = autoLearn,
                    learnAfter = learnAfter.toIntOrNull()?.coerceIn(1, 10) ?: 2,
                    dailyDigest = dailyDigest
                )
            )
        }) { Text("Save") }

        val previews = state.emails.count { !it.aiSummarized }
        OutlinedButton(onClick = vm::startResummarize, enabled = state.settings.claudeApiKey.isNotBlank()) {
            Text("Re-summarize emails without a Claude summary ($previews)")
        }
        Text(
            "Shows the estimated cost first; nothing is sent until you confirm.",
            style = MaterialTheme.typography.labelSmall
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Daily digest", style = MaterialTheme.typography.titleSmall)
                Text(
                    "A short \"Today\" summary at the top of the inbox, written by Claude on your first Refresh each day. Needs the API key.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Spacer(Modifier.width(8.dp))
            Switch(checked = dailyDigest, onCheckedChange = { dailyDigest = it })
        }
        Text("Tap Save after changing this.", style = MaterialTheme.typography.labelSmall)

        HorizontalDivider()
        Text("Spam list", style = MaterialTheme.typography.titleMedium)
        Text(
            "Emails matching an active entry go to that account's Spam folder on every Refresh. " +
                "Use the Spam button on an email to add its sender here.",
            style = MaterialTheme.typography.bodySmall
        )
        OutlinedButton(onClick = onOpenSpam) {
            Text("Edit spam list (${state.spamList.count { it.block }} active of ${state.spamList.size})")
        }
        Button(onClick = vm::startCleanup, enabled = state.accounts.isNotEmpty()) {
            Text("Check whole inbox against spam list")
        }
        OutlinedButton(onClick = onOpenReport, enabled = state.accounts.isNotEmpty()) {
            Text("Sender report: emails per domain")
        }

        HorizontalDivider()
        Text("Learn from what I do", style = MaterialTheme.typography.titleMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "When I delete, move or re-sort an email, do the same for the next one from that sender with a similar subject.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Switch(checked = autoLearn, onCheckedChange = { autoLearn = it })
        }
        OutlinedTextField(
            value = learnAfter, onValueChange = { learnAfter = it.filter(Char::isDigit) },
            label = { Text("Start after doing it this many times") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )
        Text("Tap Save after changing these.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = onOpenRules) { Text("Learned rules (${state.rules.size})") }
        if (state.status.isNotBlank()) Text(state.status, style = MaterialTheme.typography.bodySmall)
    }
}
