package com.alexdiaz.mailtriage

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import java.text.DateFormat
import java.util.Date
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class ReaderState(
    val email: TriagedEmail,
    val loading: Boolean = true,
    val full: MailFetcher.FullEmail? = null,
    val error: String? = null,
    val folders: List<String>? = null,     // null = not loaded yet
    val foldersError: String? = null
)

/** "Check whole inbox against spam list": scan first, you confirm, then everything moves. */
data class CleanupState(
    val phase: Phase = Phase.SCANNING,
    val progress: String = "",
    val hits: Map<String, List<MailFetcher.SpamHit>> = emptyMap(),   // accountId -> matches
    val errors: List<String> = emptyList(),
    val result: String = ""
) {
    enum class Phase { SCANNING, REVIEW, MOVING, DONE }
    val total: Int get() = hits.values.sumOf { it.size }
}

/** Sender report: inbox emails per domain across all accounts, most first. */
data class DomainRow(
    val domain: String,
    val total: Int,
    val perAccount: Map<String, Int>,                     // accountId -> count
    val addresses: List<MailFetcher.SenderCount>          // merged across accounts, most first
)

data class ReportState(
    val scanning: Boolean = true,
    val progress: String = "",
    val rows: List<DomainRow> = emptyList(),
    val totalEmails: Int = 0,
    val errors: List<String> = emptyList(),
    val busy: String? = null              // "Moving emails from x.com to Spam…"
)

/** The "Today" card at the top of the inbox. */
data class DigestState(
    val text: String = "",
    val day: String = "",           // yyyy-MM-dd it was written for
    val generatedAt: Long = 0L,
    val loading: Boolean = false,
    val error: String? = null
)

/** Re-summarize: estimate first, you confirm, then it runs. */
data class ResummarizeState(
    val phase: Phase = Phase.ESTIMATE,
    val count: Int = 0,
    val estimate: String = "",
    val progress: String = "",
    val result: String = "",
    val errors: List<String> = emptyList()
) {
    enum class Phase { ESTIMATE, RUNNING, DONE }
}

enum class ComposeMode(val title: String) { REPLY("Reply"), REPLY_ALL("Reply all"), FORWARD("Forward") }

data class ComposeState(
    val mode: ComposeMode,
    val emailKey: String,              // the email being answered / forwarded
    val to: String,
    val cc: String,
    val subject: String,
    val body: String,
    val attachments: List<MailFetcher.Attachment> = emptyList(),
    val loadingAttachments: Boolean = false,
    val sending: Boolean = false,
    val error: String? = null,
    val inReplyTo: String? = null,
    val references: String? = null
)

data class UiState(
    val accounts: List<MailAccount> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val emails: List<TriagedEmail> = emptyList(),
    val refreshing: Boolean = false,
    val status: String = "",
    val lastRefresh: Long = 0L,
    val reader: ReaderState? = null,
    val rules: List<LearnedRule> = emptyList(),
    val spamList: List<SpamEntry> = emptyList(),
    val compose: ComposeState? = null,
    val cleanup: CleanupState? = null,
    val report: ReportState? = null,
    val digest: DigestState = DigestState(),
    val resummarize: ResummarizeState? = null
)

/** Emails the app handled on its own during a refresh (shown with an Undo bar). */
data class AutoEvent(val keys: List<String>, val message: String)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val store = SecureStore(app)
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** Emails currently in the inbox, keyed for de-duplication. */
    private var cache: MutableMap<String, TriagedEmail> = mutableMapOf()

    /** Your spam list (on the phone). */
    private var spamList: MutableList<SpamEntry> = mutableListOf()

    /** Learned rules keyed by sender|subject-pattern. */
    private var rules: MutableMap<String, LearnedRule> = mutableMapOf()

    private val _events = MutableSharedFlow<AutoEvent>(extraBufferCapacity = 8)

    /** One-off messages shown as a snackbar (e.g. "Sent"). */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()
    val events: SharedFlow<AutoEvent> = _events.asSharedFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            cache = store.loadCache().toMutableMap()
            rules = store.loadRules().toMutableMap()
            spamList = store.loadSpamList().toMutableList()
            val (dText, dDay, dAt) = store.loadDigest()
            var accts = store.loadAccounts()
            if (accts.any { it.color == 0L }) {           // give existing accounts a color once
                val used = mutableListOf<Long>()
                accts = accts.map { a ->
                    val c = if (a.color != 0L) a.color else AccountColors.next(used + accts.map { it.color })
                    used += c
                    a.copy(color = c)
                }
                store.saveAccounts(accts)
            }
            _state.update {
                it.copy(
                    accounts = accts,
                    settings = store.loadSettings(),
                    emails = sorted(cache.values),
                    lastRefresh = store.lastRefresh(),
                    rules = sortedRules(),
                    spamList = spamList.toList(),
                    digest = DigestState(text = dText, day = dDay, generatedAt = dAt)
                )
            }
        }
    }

    private fun sorted(items: Collection<TriagedEmail>) =
        items.sortedWith(compareBy<TriagedEmail> { it.priority }.thenByDescending { it.dateMillis })


    // ---------- Shared helpers ----------
    private fun accountFor(key: String): MailAccount? =
        _state.value.accounts.firstOrNull { key.startsWith("${it.id}:") }

    private fun uidFor(key: String): Long = key.substringAfterLast(':').toLong()

    /** App password, or a fresh Microsoft token (saving the refreshed sign-in). */
    private suspend fun secretFor(acct: MailAccount): String {
        if (!acct.provider.oauth) return acct.password
        val (token, newState) = OutlookAuth.freshToken(getApplication(), acct.authStateJson)
        if (newState != acct.authStateJson) {
            saveAccounts(_state.value.accounts.map {
                if (it.id == acct.id) it.copy(authStateJson = newState) else it
            })
        }
        return token
    }

    // ---------- Reader ----------
    fun openEmail(e: TriagedEmail) {
        if (e.unread) {
            cache[e.key] = e.copy(unread = false)
            _state.update { it.copy(emails = sorted(cache.values)) }
            viewModelScope.launch(Dispatchers.IO) { store.saveCache(cache.values) }
        }
        _state.update { it.copy(reader = ReaderState(e.copy(unread = false))) }
        viewModelScope.launch {
            try {
                val acct = accountFor(e.key) ?: throw IllegalStateException("Account was removed")
                val secret = secretFor(acct)
                val full = withContext(Dispatchers.IO) {
                    MailFetcher.fetchFull(acct, secret, uidFor(e.key))
                }
                _state.update { st ->
                    if (st.reader?.email?.key == e.key)
                        st.copy(reader = st.reader!!.copy(loading = false, full = full)) else st
                }
            } catch (ex: Exception) {
                _state.update { st ->
                    if (st.reader?.email?.key == e.key)
                        st.copy(reader = st.reader!!.copy(loading = false, error = ex.message ?: "Couldn't open email"))
                    else st
                }
            }
        }
    }

    fun closeReader() = _state.update { it.copy(reader = null) }

    // ---------- Reply / forward ----------
    fun startCompose(mode: ComposeMode) {
        val r = _state.value.reader ?: return
        val full = r.full ?: return
        val acct = accountFor(r.email.key) ?: return
        val me = acct.email.lowercase()
        val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(full.dateMillis))
        val original = full.plainText.take(30000)

        val c = when (mode) {
            ComposeMode.REPLY, ComposeMode.REPLY_ALL -> {
                val to = full.replyTo.filter { it != me }.ifEmpty { full.replyTo }
                val cc = if (mode == ComposeMode.REPLY_ALL)
                    (full.toAddrs + full.ccAddrs).distinct().filter { it != me && it !in to } else emptyList()
                ComposeState(
                    mode = mode, emailKey = r.email.key,
                    to = to.joinToString(", "), cc = cc.joinToString(", "),
                    subject = MailSender.prefixed("Re:", full.subject),
                    body = "\n\nOn $date, ${full.from} wrote:\n" +
                        original.lines().joinToString("\n") { "> $it" },
                    inReplyTo = full.messageId, references = full.references
                )
            }
            ComposeMode.FORWARD -> ComposeState(
                mode = mode, emailKey = r.email.key, to = "", cc = "",
                subject = MailSender.prefixed("Fwd:", full.subject),
                body = "\n\n---------- Forwarded message ----------\n" +
                    "From: ${full.from}\nDate: $date\nSubject: ${full.subject}\n" +
                    (if (full.to.isNotBlank()) "To: ${full.to}\n" else "") + "\n" + original,
                loadingAttachments = full.attachmentNames.isNotEmpty()
            )
        }
        _state.update { it.copy(compose = c) }

        // Forward: bring the original attachments along.
        if (mode == ComposeMode.FORWARD && full.attachmentNames.isNotEmpty()) {
            viewModelScope.launch {
                try {
                    val secret = secretFor(acct)
                    val atts = withContext(Dispatchers.IO) { MailFetcher.fetchAttachments(acct, secret, uidFor(r.email.key)) }
                    updateCompose { it.copy(attachments = atts + it.attachments, loadingAttachments = false) }
                } catch (e: Exception) {
                    updateCompose { it.copy(loadingAttachments = false, error = "Couldn't load the original attachments: ${e.message}") }
                }
            }
        }
    }

    fun updateCompose(f: (ComposeState) -> ComposeState) =
        _state.update { st -> st.copy(compose = st.compose?.let(f)) }

    fun discardCompose() = _state.update { it.copy(compose = null) }

    /** Reads files the user picked and adds them as attachments. */
    fun addAttachments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val added = withContext(Dispatchers.IO) {
                val cr = getApplication<Application>().contentResolver
                uris.mapNotNull { uri ->
                    runCatching {
                        val name = cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                            if (c.moveToFirst()) c.getString(0) else null
                        } ?: uri.lastPathSegment ?: "attachment"
                        val type = cr.getType(uri) ?: "application/octet-stream"
                        val bytes = cr.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching null
                        MailFetcher.Attachment(name, type, bytes)
                    }.getOrNull()
                }
            }
            updateCompose { it.copy(attachments = it.attachments + added, error = null) }
        }
    }

    fun removeAttachment(index: Int) =
        updateCompose { c -> c.copy(attachments = c.attachments.filterIndexed { i, _ -> i != index }) }

    fun sendCompose() {
        val c = _state.value.compose ?: return
        if (c.sending || c.loadingAttachments) return
        val to = MailSender.parseAddresses(c.to)
        val cc = MailSender.parseAddresses(c.cc)
        if (to.isEmpty()) { updateCompose { it.copy(error = "Add at least one recipient") }; return }
        val total = c.attachments.sumOf { it.bytes.size.toLong() }
        if (total > MAX_ATTACH_BYTES) {
            updateCompose { it.copy(error = "Attachments are ${total / 1_048_576} MB; the limit is about 20 MB") }
            return
        }
        val acct = accountFor(c.emailKey)
        if (acct == null) { updateCompose { it.copy(error = "That account was removed") }; return }
        updateCompose { it.copy(sending = true, error = null) }
        viewModelScope.launch {
            try {
                val secret = secretFor(acct)
                val mail = OutgoingEmail(to, cc, c.subject, c.body, c.attachments, c.inReplyTo, c.references)
                val sent = withContext(Dispatchers.IO) { MailSender.send(acct, secret, mail) }
                if (MailSender.needsSentCopy(acct)) {
                    withContext(Dispatchers.IO) { runCatching { MailFetcher.appendToSent(acct, secret, sent) } }
                }
                _state.update { it.copy(compose = null) }
                _messages.tryEmit("Sent from ${acct.email}")
            } catch (e: Exception) {
                val hint = if (acct.provider.oauth)
                    " — if this keeps happening, go to Accounts and tap \"Sign in again\" on ${acct.email}" else ""
                updateCompose { it.copy(sending = false, error = "Not sent: ${e.message}$hint") }
            }
        }
    }


    /** Called when you expand a preview: marks it read here and on the server. */
    fun markRead(e: TriagedEmail) {
        val cur = cache[e.key] ?: return
        if (!cur.unread) return
        cache[e.key] = cur.copy(unread = false)
        _state.update { it.copy(emails = sorted(cache.values)) }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.saveCache(cache.values) }
            try {
                val acct = accountFor(e.key) ?: return@launch
                val secret = secretFor(acct)
                withContext(Dispatchers.IO) { MailFetcher.setSeen(acct, secret, uidFor(e.key), true) }
            } catch (_: Exception) {
                // Not critical: the server copy stays unread and the next refresh will show that.
            }
        }
    }

    // ---------- Folders ----------
    private val folderCache = mutableMapOf<String, List<String>>()

    fun loadFolders() {
        val r = _state.value.reader ?: return
        val acct = accountFor(r.email.key) ?: return
        folderCache[acct.id]?.let { f ->
            _state.update { st -> st.copy(reader = st.reader?.copy(folders = f, foldersError = null)) }
            return
        }
        _state.update { st -> st.copy(reader = st.reader?.copy(folders = null, foldersError = null)) }
        viewModelScope.launch {
            try {
                val secret = secretFor(acct)
                val list = withContext(Dispatchers.IO) { MailFetcher.listFolders(acct, secret) }
                folderCache[acct.id] = list
                _state.update { st -> st.copy(reader = st.reader?.copy(folders = list)) }
            } catch (ex: Exception) {
                _state.update { st ->
                    st.copy(reader = st.reader?.copy(foldersError = ex.message ?: "Couldn't load folders"))
                }
            }
        }
    }

    // ---------- Delete / move (with a short undo window before touching the server) ----------
    private val pendingDeletes = mutableMapOf<String, Pair<TriagedEmail, Job>>()

    fun deleteEmail(e: TriagedEmail) = moveOut(e, RuleAction.DELETE)

    fun archiveEmail(e: TriagedEmail) = moveOut(e, RuleAction.ARCHIVE)

    fun moveEmail(e: TriagedEmail, folderFullName: String) = moveOut(e, RuleAction.MOVE, folderFullName)

    /** Takes the email out of the inbox: DELETE = Trash, ARCHIVE = archive folder, MOVE = [folder]. */
    private fun moveOut(
        e: TriagedEmail, action: RuleAction, folder: String = "",
        auto: Boolean = false, undoMs: Long = UNDO_WINDOW_MS
    ) {
        cache.remove(e.key)
        _state.update { st ->
            st.copy(
                emails = sorted(cache.values),
                reader = if (st.reader?.email?.key == e.key) null else st.reader
            )
        }
        val job = viewModelScope.launch {
            delay(undoMs)
            try {
                val acct = accountFor(e.key) ?: return@launch
                val secret = secretFor(acct)
                val uid = uidFor(e.key)
                withContext(Dispatchers.IO) {
                    when (action) {
                        RuleAction.DELETE -> MailFetcher.moveToTrash(acct, secret, uid)
                        RuleAction.ARCHIVE -> MailFetcher.archive(acct, secret, uid)
                        RuleAction.MOVE -> MailFetcher.moveToFolder(acct, secret, uid, folder)
                        RuleAction.SPAM -> MailFetcher.moveToSpam(acct, secret, uid)
                        RuleAction.CATEGORY -> Unit
                    }
                }
                withContext(Dispatchers.IO) { store.saveCache(cache.values) }
                if (auto) markApplied(e) else if (action != RuleAction.SPAM) learn(e, action, folder = folder)
            } catch (ex: Exception) {
                cache[e.key] = e   // put it back so nothing silently disappears
                _state.update {
                    it.copy(emails = sorted(cache.values),
                        status = when (action) {
                            RuleAction.DELETE -> "Couldn't delete: "
                            RuleAction.ARCHIVE -> "Couldn't archive: "
                            else -> "Couldn't move: "
                        } + friendlyError(ex))
                }
            } finally {
                pendingDeletes.remove(e.key)
            }
        }
        pendingDeletes[e.key] = e to job
    }

    fun undoDelete(key: String) {
        val (e, job) = pendingDeletes.remove(key) ?: return
        job.cancel()
        cache[key] = e
        _state.update { it.copy(emails = sorted(cache.values)) }
    }

    /** Turns raw mail-server errors into something readable. */
    private fun friendlyError(e: Exception): String {
        val m = e.message.orEmpty()
        return when {
            m.contains("BYE", true) || m.contains("connection", true) ->
                "the mail server kept dropping the connection. The email is back in your list; try again in a minute."
            m.contains("AUTHENTICATIONFAILED", true) || m.contains("LOGIN failed", true) ->
                "the account's password was rejected. Check the app password under Accounts."
            else -> m
        }
    }

    companion object {
        const val UNDO_WINDOW_MS = 6000L
        const val AUTO_UNDO_WINDOW_MS = 12000L
        const val MAX_ATTACH_BYTES = 20L * 1024 * 1024
    }

    // ---------- Settings ----------
    fun saveSettings(s: AppSettings) {
        store.saveSettings(s)
        _state.update { it.copy(settings = s, status = "Settings saved") }
    }

    // ---------- Accounts ----------
    fun addPasswordAccount(provider: Provider, email: String, password: String, host: String) {
        val acct = MailAccount(
            id = UUID.randomUUID().toString().take(8),
            provider = provider,
            email = email.trim(),
            host = host.trim().ifBlank { provider.host },
            password = password.replace(" ", ""),  // app passwords are often shown with spaces
            color = AccountColors.next(_state.value.accounts.map { it.color })
        )
        saveAccounts(_state.value.accounts + acct)
    }

    fun signInIntentFor(email: String): Intent? {
        val clientId = _state.value.settings.azureClientId
        if (clientId.isBlank()) {
            _state.update { it.copy(status = "Add your Azure client ID in Settings first") }
            return null
        }
        return OutlookAuth.signInIntent(getApplication(), clientId, email)
    }

    fun finishOutlookSignIn(email: String, data: Intent?) {
        if (data == null) {
            _state.update { it.copy(status = "Microsoft sign-in cancelled") }
            return
        }
        viewModelScope.launch {
            try {
                val authJson = OutlookAuth.completeSignIn(getApplication(), data)
                val acct = MailAccount(
                    id = UUID.randomUUID().toString().take(8),
                    provider = Provider.OUTLOOK,
                    email = email.trim(),
                    host = Provider.OUTLOOK.host,
                    authStateJson = authJson,
                    color = AccountColors.next(_state.value.accounts.map { it.color })
                )
                saveAccounts(_state.value.accounts + acct)
                _state.update { it.copy(status = "Added ${acct.email}") }
            } catch (e: Exception) {
                _state.update { it.copy(status = "Microsoft sign-in failed: ${e.message}") }
            }
        }
    }

    fun setAccountColor(id: String, color: Long) {
        saveAccounts(_state.value.accounts.map { if (it.id == id) it.copy(color = color) else it })
    }

    /** Signs an Outlook account in again (e.g. to grant permission to send mail). */
    fun signInAgainIntentFor(acct: MailAccount): Intent? = signInIntentFor(acct.email)

    fun finishOutlookReauth(accountId: String, data: Intent?) {
        if (data == null) { _state.update { it.copy(status = "Microsoft sign-in cancelled") }; return }
        viewModelScope.launch {
            try {
                val authJson = OutlookAuth.completeSignIn(getApplication(), data)
                saveAccounts(_state.value.accounts.map { if (it.id == accountId) it.copy(authStateJson = authJson) else it })
                _state.update { it.copy(status = "Signed in again — sending is ready") }
            } catch (e: Exception) {
                _state.update { it.copy(status = "Microsoft sign-in failed: ${e.message}") }
            }
        }
    }

    fun removeAccount(acct: MailAccount) {
        saveAccounts(_state.value.accounts.filterNot { it.id == acct.id })
        cache.keys.removeAll { it.startsWith("${acct.id}:") }
        store.saveCache(cache.values)
        _state.update { it.copy(emails = sorted(cache.values)) }
    }

    private fun saveAccounts(list: List<MailAccount>) {
        store.saveAccounts(list)
        _state.update { it.copy(accounts = list) }
    }

    // ---------- Refresh ----------
    fun refresh() {
        if (_state.value.refreshing) return
        val accounts = _state.value.accounts
        val settings = _state.value.settings
        if (accounts.isEmpty()) {
            _state.update { it.copy(status = "Add an account first") }
            return
        }
        _state.update { it.copy(refreshing = true, status = "Checking mail…") }

        viewModelScope.launch {
            val errors = mutableListOf<String>()
            val fetched = mutableListOf<RawEmail>()
            val updatedAccounts = accounts.toMutableList()

            for ((i, acct) in accounts.withIndex()) {
                _state.update { it.copy(status = "Checking ${acct.email}…") }
                try {
                    val secret = if (acct.provider.oauth) {
                        val (token, newState) = OutlookAuth.freshToken(getApplication(), acct.authStateJson)
                        updatedAccounts[i] = acct.copy(authStateJson = newState)
                        token
                    } else acct.password

                    val known = cache.keys.toSet() + pendingDeletes.keys
                    fetched += withContext(Dispatchers.IO) {
                        MailFetcher.fetch(acct, secret, settings.maxPerAccount, known)
                    }
                } catch (e: Exception) {
                    errors += "${acct.email}: ${e.message ?: e.javaClass.simpleName}"
                }
            }
            if (updatedAccounts != accounts) saveAccounts(updatedAccounts)

            // Only send emails we haven't seen before to Claude.
            // Your spam list: matching emails go to that account's Spam folder.
            val spamOut = mutableListOf<TriagedEmail>()
            fetched.filter { it.key !in pendingDeletes }.forEach { f ->
                val hit = SpamList.match(spamList, f.from, f.subject)
                if (hit != null) {
                    spamOut += cache.remove(f.key) ?: Rules.classify(f)
                    bumpSpam(hit, f.subject)
                }
            }
            if (spamOut.isNotEmpty()) saveSpam()
            val spamKeys = spamOut.map { it.key }.toSet()

            // Keep read/unread in sync for emails we already have.
            fetched.forEach { f -> cache[f.key]?.let { c -> if (c.unread != f.unread) cache[f.key] = c.copy(unread = f.unread) } }
            val newOnes = fetched.filter { it.key !in cache && it.key !in pendingDeletes && it.key !in spamKeys }

            // Learned rules first: deletes/moves skip Claude entirely.
            val autoOut = mutableListOf<Pair<TriagedEmail, LearnedRule>>()
            val categoryRules = mutableMapOf<String, LearnedRule>()
            val toTriage = newOnes.filter { raw ->
                val r = activeRule(raw)
                when (r?.action) {
                    RuleAction.DELETE, RuleAction.ARCHIVE, RuleAction.MOVE, RuleAction.SPAM -> { autoOut += Rules.classify(raw) to r!!; false }
                    RuleAction.CATEGORY -> { categoryRules[raw.key] = r!!; true }
                    null -> true
                }
            }

            if (toTriage.isNotEmpty()) {
                _state.update { it.copy(status = "Summarizing ${toTriage.size} new emails…") }
                val triaged = withContext(Dispatchers.IO) {
                    if (settings.claudeApiKey.isBlank()) toTriage.map(Rules::classify)
                    else try {
                        ClaudeTriage(settings.claudeApiKey, settings.claudeModel).triage(toTriage)
                    } catch (e: Exception) {
                        errors += "Summaries: ${e.message}"
                        toTriage.map(Rules::classify)
                    }
                }
                triaged.forEach { t ->
                    val r = categoryRules[t.key]
                    cache[t.key] = if (r != null) {
                        rules[r.key]?.let { cur -> rules[r.key] = cur.copy(applied = cur.applied + 1) }
                        t.copy(category = r.category, priority = priorityFor(r.category, t.priority))
                    } else t
                }
                if (categoryRules.isNotEmpty()) saveRules()
            }

            // Drop cached emails that are no longer in the fetched window,
            // but only for accounts that fetched successfully.
            val okAccountIds = accounts.map { it.id }.filter { id ->
                errors.none { err -> err.startsWith(accounts.first { it.id == id }.email) }
            }
            val fetchedKeys = fetched.map { it.key }.toSet()
            cache.keys.removeAll { key ->
                okAccountIds.any { key.startsWith("$it:") } && key !in fetchedKeys
            }

            withContext(Dispatchers.IO) { store.saveCache(cache.values) }
            val important = cache.values.count { it.category == Category.IMPORTANT }
            _state.update {
                it.copy(
                    emails = sorted(cache.values),
                    refreshing = false,
                    lastRefresh = System.currentTimeMillis(),
                    status = (if (errors.isEmpty())
                        "${newOnes.size} new · $important important"
                    else "Some problems:\n" + errors.joinToString("\n")) +
                        (if (autoOut.isNotEmpty()) " · ${autoOut.size} handled by your rules" else "") +
                        (if (spamOut.isNotEmpty()) " · ${spamOut.size} to Spam" else "")
                )
            }

            updateDigest()

            if (autoOut.isNotEmpty() || spamOut.isNotEmpty()) {
                autoOut.forEach { (e, r) ->
                    moveOut(e, r.action, r.folder, auto = true, undoMs = AUTO_UNDO_WINDOW_MS)
                }
                spamOut.forEach { e ->
                    moveOut(e, RuleAction.SPAM, auto = true, undoMs = AUTO_UNDO_WINDOW_MS)
                }
                val deleted = autoOut.count { it.second.action == RuleAction.DELETE }
                val archived = autoOut.count { it.second.action == RuleAction.ARCHIVE }
                val moved = autoOut.size - deleted - archived
                val parts = listOfNotNull(
                    if (spamOut.isNotEmpty()) "${spamOut.size} to Spam" else null,
                    if (deleted > 0) "$deleted deleted" else null,
                    if (archived > 0) "$archived archived" else null,
                    if (moved > 0) "$moved moved" else null
                )
                _events.tryEmit(AutoEvent(
                    autoOut.map { it.first.key } + spamOut.map { it.key },
                    "Handled for you: " + parts.joinToString(", ")
                ))
            }
        }
    }

    /** Lets you correct the category by hand (kept until the email ages out). */
    fun recategorize(email: TriagedEmail, category: Category) {
        cache[email.key] = email.copy(category = category, priority = priorityFor(category, email.priority))
        store.saveCache(cache.values)
        _state.update { it.copy(emails = sorted(cache.values)) }
        learn(email, RuleAction.CATEGORY, category = category)
    }





    // ---------- Re-summarize emails that only have a preview ----------
    private var resummarizeJob: Job? = null

    /** Opens the estimate: how many emails and roughly what it will cost. Nothing is sent yet. */
    fun startResummarize() {
        val st = _state.value
        val todo = cache.values.filter { !it.aiSummarized }
        val model = st.settings.claudeModel
        // Each email: up to ~1,200 characters of body + sender/subject (~400 tokens) plus its
        // share of the instructions (~30 tokens); Claude replies with ~70 tokens per email.
        val inTok = todo.size * 430L
        val outTok = todo.size * 70L
        val cost = Pricing.cost(model, inTok, outTok)
        val estimate = when {
            st.settings.claudeApiKey.isBlank() -> "Add your Claude API key in Settings first."
            todo.isEmpty() -> "Every loaded email already has a Claude summary."
            else -> "${todo.size} emails · about ${"%,d".format(inTok)} tokens in and ${"%,d".format(outTok)} out " +
                "with $model.\nEstimated cost: " + (cost?.let { Pricing.format(it) } ?: "unknown for this model")
        }
        _state.update { it.copy(resummarize = ResummarizeState(count = todo.size, estimate = estimate)) }
    }

    fun confirmResummarize() {
        val st = _state.value
        val r = st.resummarize ?: return
        if (r.phase != ResummarizeState.Phase.ESTIMATE || r.count == 0 || st.settings.claudeApiKey.isBlank()) return
        val todo = cache.values.filter { !it.aiSummarized }
        _state.update { it.copy(resummarize = r.copy(phase = ResummarizeState.Phase.RUNNING, progress = "Getting email text…")) }
        resummarizeJob = viewModelScope.launch {
            val errors = mutableListOf<String>()
            val claude = ClaudeTriage(st.settings.claudeApiKey, st.settings.claudeModel)
            var done = 0
            for (acct in st.accounts) {
                val mine = todo.filter { it.key.startsWith("${acct.id}:") }
                if (mine.isEmpty()) continue
                try {
                    val secret = secretFor(acct)
                    val raws = withContext(Dispatchers.IO) { MailFetcher.fetchByUids(acct, secret, mine.map { uidFor(it.key) }) }
                    raws.chunked(15).forEach { batch ->
                        val triaged = withContext(Dispatchers.IO) { claude.triage(batch) }
                        triaged.forEach { t ->
                            val old = cache[t.key] ?: return@forEach
                            // Keep a category you set by hand (a learned re-sort for this sender/subject).
                            val manual = rules[Learning.keyFor(old.from, old.subject)]?.action == RuleAction.CATEGORY
                            cache[t.key] = if (manual) t.copy(category = old.category, priority = old.priority, unread = old.unread)
                                           else t.copy(unread = old.unread)
                        }
                        done += batch.size
                        _state.update { s2 ->
                            s2.copy(
                                emails = sorted(cache.values),
                                resummarize = s2.resummarize?.copy(progress = "Summarized $done of ${todo.size}")
                            )
                        }
                    }
                } catch (e: Exception) {
                    errors += "${acct.email}: ${e.message}"
                }
            }
            withContext(Dispatchers.IO) { store.saveCache(cache.values) }
            val actual = Pricing.cost(st.settings.claudeModel, claude.inputTokens, claude.outputTokens)
            _state.update {
                it.copy(
                    emails = sorted(cache.values),
                    resummarize = it.resummarize?.copy(
                        phase = ResummarizeState.Phase.DONE, progress = "", errors = errors,
                        result = "Summarized $done emails. Actual cost: " +
                            (actual?.let { c -> Pricing.format(c) } ?: "${claude.inputTokens} tokens in, ${claude.outputTokens} out") +
                            " (${"%,d".format(claude.inputTokens)} tokens in, ${"%,d".format(claude.outputTokens)} out)."
                    )
                )
            }
            updateDigest(force = true)
        }
    }

    fun closeResummarize() {
        if (_state.value.resummarize?.phase == ResummarizeState.Phase.RUNNING) return
        _state.update { it.copy(resummarize = null) }
    }

    // ---------- Daily digest ----------
    /** Writes the "Today" digest. Without [force], only if today's hasn't been written yet. */
    fun updateDigest(force: Boolean = false) {
        val st = _state.value
        if (!st.settings.dailyDigest || st.settings.claudeApiKey.isBlank() || st.digest.loading) return
        val today = SpamList.today()
        if (!force && st.digest.day == today && st.digest.text.isNotBlank()) return
        val items = cache.values.filter { it.category != Category.NOISE }
            .sortedWith(compareBy<TriagedEmail> { it.priority }.thenByDescending { it.dateMillis })
            .take(80)
        if (items.isEmpty()) return
        _state.update { it.copy(digest = it.digest.copy(loading = true, error = null)) }
        viewModelScope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    ClaudeTriage(st.settings.claudeApiKey, st.settings.claudeModel)
                        .digest(items, st.accounts.size > 1,
                            java.text.SimpleDateFormat("EEEE, MMMM d, yyyy", java.util.Locale.US).format(Date()))
                }
                val now = System.currentTimeMillis()
                withContext(Dispatchers.IO) { store.saveDigest(text, today, now) }
                _state.update { it.copy(digest = DigestState(text = text, day = today, generatedAt = now)) }
            } catch (e: Exception) {
                _state.update { it.copy(digest = it.digest.copy(loading = false, error = e.message)) }
            }
        }
    }

    // ---------- Sender report ----------
    private var reportJob: Job? = null

    fun startReport() {
        if (reportJob?.isActive == true) return
        val accounts = _state.value.accounts
        _state.update { it.copy(report = ReportState()) }
        reportJob = viewModelScope.launch {
            val perAccount = mutableMapOf<String, List<MailFetcher.SenderCount>>()
            val errors = mutableListOf<String>()
            for (acct in accounts) {
                try {
                    val secret = secretFor(acct)
                    perAccount[acct.id] = withContext(Dispatchers.IO) {
                        MailFetcher.scanSenders(acct, secret) { done, total ->
                            _state.update { st -> st.copy(report = st.report?.copy(progress = "${acct.email}: $done of $total")) }
                        }
                    }
                } catch (e: Exception) {
                    errors += "${acct.email}: ${e.message}"
                }
            }
            val rows = withContext(Dispatchers.Default) { buildDomainRows(perAccount) }
            _state.update {
                it.copy(report = ReportState(
                    scanning = false, rows = rows, totalEmails = rows.sumOf { r -> r.total }, errors = errors
                ))
            }
        }
    }

    private fun buildDomainRows(perAccount: Map<String, List<MailFetcher.SenderCount>>): List<DomainRow> {
        class Acc(var total: Int = 0, val byAccount: MutableMap<String, Int> = mutableMapOf(),
                       val byAddress: MutableMap<String, MailFetcher.SenderCount> = mutableMapOf())
        val byDomain = mutableMapOf<String, Acc>()
        perAccount.forEach { (acctId, senders) ->
            senders.forEach { sc ->
                val d = sc.address.substringAfter('@', "(no domain)")
                val acc = byDomain.getOrPut(d) { Acc() }
                acc.total += sc.count
                acc.byAccount[acctId] = (acc.byAccount[acctId] ?: 0) + sc.count
                val merged = acc.byAddress[sc.address]
                if (merged == null) acc.byAddress[sc.address] = sc.copy()
                else {
                    merged.count += sc.count
                    if (sc.latestDate > merged.latestDate) { merged.latestDate = sc.latestDate; merged.latestSubject = sc.latestSubject }
                }
            }
        }
        return byDomain.map { (d, a) ->
            DomainRow(d, a.total, a.byAccount, a.byAddress.values.sortedByDescending { it.count })
        }.sortedWith(compareByDescending<DomainRow> { it.total }.thenBy { it.domain })
    }

    fun closeReport() {
        reportJob?.cancel()
        _state.update { it.copy(report = null) }
    }

    /** CSV of the report (domain, address, count per account, total, latest subject). */
    fun reportCsv(): String {
        val r = _state.value.report ?: return ""
        val accts = _state.value.accounts
        fun q(v: String) = "\"" + v.replace("\"", "\"\"") + "\""
        val sb = StringBuilder()
        sb.append((listOf("Domain", "Sender address", "Total") + accts.map { it.email } + "Latest subject")
            .joinToString(",") { q(it) }).append("\n")
        r.rows.forEach { row ->
            sb.append((listOf(row.domain, "(all)", row.total.toString()) +
                accts.map { (row.perAccount[it.id] ?: 0).toString() } + "").joinToString(",") { q(it) }).append("\n")
        }
        sb.append("\n")
        r.rows.forEach { row ->
            row.addresses.forEach { a ->
                sb.append((listOf(row.domain, a.address, a.count.toString()) + accts.map { "" } + a.latestSubject)
                    .joinToString(",") { q(it) }).append("\n")
            }
        }
        return sb.toString()
    }


    /**
     * From the sender report: block this domain/address AND move every inbox email from it to Spam
     * (all accounts). The report's counts are updated afterwards.
     */
    fun spamFromReport(match: SpamMatch, pattern: String, example: String, count: Int) {
        if (_state.value.report?.busy != null) return
        blockFromReport(match, pattern, example, count)
        val entry = spamList.firstOrNull { it.match == match && it.pattern.equals(pattern, true) } ?: return
        val accounts = _state.value.accounts
        _state.update { st -> st.copy(report = st.report?.copy(busy = "Moving emails from $pattern to Spam…")) }
        viewModelScope.launch {
            var moved = 0
            val errors = mutableListOf<String>()
            val probe = listOf(entry.copy(block = true))
            for (acct in accounts) {
                try {
                    val secret = secretFor(acct)
                    val n = withContext(Dispatchers.IO) {
                        val hits = MailFetcher.scanInboxForSpam(acct, secret, probe) { _, _ -> }
                        hits.forEach { h -> cache.remove("${acct.id}:${h.uid}") }
                        MailFetcher.bulkMoveToSpam(acct, secret, hits.map { it.uid }) { done, total ->
                            _state.update { st -> st.copy(report = st.report?.copy(
                                busy = "Moving emails from $pattern to Spam… ${acct.email}: $done of $total")) }
                        }
                    }
                    moved += n
                } catch (e: Exception) {
                    errors += "${acct.email}: ${e.message}"
                }
            }
            val i = spamList.indexOfFirst { it.id == entry.id }
            if (i >= 0) spamList[i] = spamList[i].copy(timesSeen = spamList[i].timesSeen + moved, lastSeen = SpamList.today())
            saveSpam()
            withContext(Dispatchers.IO) { store.saveCache(cache.values) }

            _state.update { st ->
                val r = st.report ?: return@update st.copy(emails = sorted(cache.values))
                val p = pattern.lowercase()
                val rows = r.rows.mapNotNull { row ->
                    when (match) {
                        SpamMatch.DOMAIN ->
                            if (row.domain == p || row.domain.endsWith(".$p")) null else row
                        SpamMatch.ADDRESS -> {
                            val gone = row.addresses.filter { it.address == p }
                            if (gone.isEmpty()) row else {
                                val left = row.addresses.filter { it.address != p }
                                if (left.isEmpty()) null
                                else row.copy(total = row.total - gone.sumOf { it.count }, addresses = left)
                            }
                        }
                        else -> row
                    }
                }.sortedWith(compareByDescending<DomainRow> { it.total }.thenBy { it.domain })
                st.copy(
                    emails = sorted(cache.values),
                    report = r.copy(rows = rows, totalEmails = rows.sumOf { it.total }, busy = null,
                        errors = r.errors + errors)
                )
            }
            _messages.tryEmit("Moved $moved emails from $pattern to Spam · blocked from now on")
        }
    }

    /** Is this domain / address already caught by an active spam-list entry? */
    fun isBlockedDomain(domain: String) = spamList.any { it.block && it.match == SpamMatch.DOMAIN &&
        (domain == it.pattern.lowercase() || domain.endsWith("." + it.pattern.lowercase())) }

    fun isBlockedAddress(address: String) =
        SpamList.match(spamList, "<$address>", "") != null

    fun blockFromReport(match: SpamMatch, pattern: String, example: String, count: Int) {
        val existing = spamList.firstOrNull { it.match == match && it.pattern.equals(pattern, true) }
        if (existing != null) upsertSpamEntry(existing.copy(block = true))
        else upsertSpamEntry(SpamEntry(match = match, pattern = pattern, example = example,
            timesSeen = 0, lastSeen = "", source = "Sender report ($count in inbox)"))
    }

    // ---------- Whole-inbox spam cleanup ----------
    private var cleanupJob: Job? = null

    fun startCleanup() {
        if (cleanupJob?.isActive == true) return
        val accounts = _state.value.accounts
        val entries = spamList.filter { it.block }
        _state.update { it.copy(cleanup = CleanupState()) }
        cleanupJob = viewModelScope.launch {
            val hits = mutableMapOf<String, List<MailFetcher.SpamHit>>()
            val errors = mutableListOf<String>()
            for (acct in accounts) {
                try {
                    val secret = secretFor(acct)
                    hits[acct.id] = withContext(Dispatchers.IO) {
                        MailFetcher.scanInboxForSpam(acct, secret, entries) { done, total ->
                            _state.update { st -> st.copy(cleanup = st.cleanup?.copy(progress = "${acct.email}: checked $done of $total")) }
                        }
                    }
                } catch (e: Exception) {
                    errors += "${acct.email}: ${e.message}"
                }
            }
            _state.update { st ->
                st.copy(cleanup = st.cleanup?.copy(phase = CleanupState.Phase.REVIEW, hits = hits, errors = errors, progress = ""))
            }
        }
    }

    fun confirmCleanup() {
        val c = _state.value.cleanup ?: return
        if (c.phase != CleanupState.Phase.REVIEW || c.total == 0) return
        _state.update { it.copy(cleanup = c.copy(phase = CleanupState.Phase.MOVING)) }
        cleanupJob = viewModelScope.launch {
            var moved = 0
            val errors = mutableListOf<String>()
            for ((accountId, list) in c.hits) {
                if (list.isEmpty()) continue
                val acct = _state.value.accounts.firstOrNull { it.id == accountId } ?: continue
                try {
                    val secret = secretFor(acct)
                    moved += withContext(Dispatchers.IO) {
                        MailFetcher.bulkMoveToSpam(acct, secret, list.map { it.uid }) { done, total ->
                            _state.update { st -> st.copy(cleanup = st.cleanup?.copy(progress = "${acct.email}: moved $done of $total")) }
                        }
                    }
                    // Drop them from the app's list too.
                    list.forEach { h -> cache.remove("${acct.id}:${h.uid}") }
                } catch (e: Exception) {
                    errors += "${acct.email}: ${e.message}"
                }
            }
            // Count the catches on each spam-list entry.
            c.hits.values.flatten().groupingBy { it.entryId }.eachCount().forEach { (id, n) ->
                val i = spamList.indexOfFirst { it.id == id }
                if (i >= 0) spamList[i] = spamList[i].copy(timesSeen = spamList[i].timesSeen + n, lastSeen = SpamList.today())
            }
            saveSpam()
            withContext(Dispatchers.IO) { store.saveCache(cache.values) }
            _state.update { st ->
                st.copy(
                    emails = sorted(cache.values),
                    cleanup = st.cleanup?.copy(
                        phase = CleanupState.Phase.DONE, progress = "", errors = errors,
                        result = "Moved $moved emails to Spam."
                    )
                )
            }
        }
    }

    fun closeCleanup() {
        if (_state.value.cleanup?.phase == CleanupState.Phase.MOVING) return   // let it finish
        cleanupJob?.cancel()
        _state.update { it.copy(cleanup = null) }
    }

    // ---------- Spam list (on the phone) ----------
    private fun saveSpam() {
        val snapshot = spamList.toList()
        viewModelScope.launch(Dispatchers.IO) { store.saveSpamList(snapshot) }
        _state.update { it.copy(spamList = snapshot) }
    }

    /** Adds a new entry, or replaces the one with the same id. */
    fun upsertSpamEntry(entry: SpamEntry) {
        val i = spamList.indexOfFirst { it.id == entry.id }
        if (i >= 0) spamList[i] = entry else spamList.add(0, entry)
        saveSpam()
    }

    fun deleteSpamEntry(id: String) {
        if (spamList.removeAll { it.id == id }) saveSpam()
    }

    fun toggleSpamEntry(id: String) {
        val i = spamList.indexOfFirst { it.id == id }
        if (i >= 0) { spamList[i] = spamList[i].copy(block = !spamList[i].block); saveSpam() }
    }

    /**
     * Spam button: moves the email to Spam and, if [entry] is given, adds it to your list
     * (or switches on an existing entry for the same thing). Undo reverses both.
     */
    /** Returns how many other loaded emails were swept to Spam with it. */
    fun markSpam(e: TriagedEmail, entry: SpamEntry?): Int {
        if (entry != null) {
            val existing = spamList.firstOrNull {
                it.match == entry.match && it.pattern.equals(entry.pattern, ignoreCase = true)
            }
            if (existing != null) {
                if (!existing.block) {
                    pendingSpamEntries[e.key] = existing          // undo switches it back off
                    upsertSpamEntry(existing.copy(block = true))
                }
            } else {
                pendingSpamEntries[e.key] = null                   // undo removes it
                pendingSpamIds[e.key] = entry.id
                upsertSpamEntry(entry)
            }
        }
        moveOut(e, RuleAction.SPAM)

        // Sweep: other loaded emails the new entry matches go to Spam now, not on the next Refresh.
        if (entry == null) return 0
        val probe = listOf(entry.copy(block = true))
        val others = cache.values.filter { it.key != e.key && SpamList.match(probe, it.from, it.subject) != null }
        others.forEach { moveOut(it, RuleAction.SPAM, auto = true) }
        pendingSpamSweeps[e.key] = others.map { it.key }
        return others.size
    }

    private val pendingSpamSweeps = mutableMapOf<String, List<String>>()
    private val pendingSpamEntries = mutableMapOf<String, SpamEntry?>()
    private val pendingSpamIds = mutableMapOf<String, String>()

    fun undoSpam(key: String) {
        undoDelete(key)
        pendingSpamSweeps.remove(key)?.forEach { undoDelete(it) }
        if (pendingSpamEntries.containsKey(key)) {
            val before = pendingSpamEntries.remove(key)
            val addedId = pendingSpamIds.remove(key)
            if (before != null) upsertSpamEntry(before)
            else if (addedId != null) deleteSpamEntry(addedId)
        }
    }

    /** Counts a hit on the entry that caught an email during refresh. */
    private fun bumpSpam(entry: SpamEntry, subject: String) {
        val i = spamList.indexOfFirst { it.id == entry.id }
        if (i >= 0) spamList[i] = spamList[i].copy(
            timesSeen = spamList[i].timesSeen + 1, lastSeen = SpamList.today(), example = subject
        )
    }

    // ---------- Learning ----------
    private fun sortedRules() = rules.values.sortedWith(
        compareByDescending<LearnedRule> { it.count >= _state.value.settings.learnAfter }.thenByDescending { it.updated }
    )

    private fun saveRules() {
        val snapshot = rules.values.toList()
        viewModelScope.launch(Dispatchers.IO) { store.saveRules(snapshot) }
        _state.update { it.copy(rules = sortedRules()) }
    }

    /** Records something you did by hand. Same action again -> count goes up; different -> starts over. */
    private fun learn(e: TriagedEmail, action: RuleAction, folder: String = "", category: Category = Category.ROUTINE) {
        if (!_state.value.settings.autoLearn) return
        val candidate = LearnedRule(
            sender = Learning.senderOf(e.from),
            subjectPattern = Learning.patternOf(e.subject),
            accountId = e.key.substringBefore(':'),
            action = action, folder = folder, category = category
        )
        val existing = rules[candidate.key]
        rules[candidate.key] = if (existing != null && existing.sameActionAs(candidate))
            existing.copy(count = existing.count + 1, updated = System.currentTimeMillis())
        else candidate
        saveRules()
    }

    private fun markApplied(e: TriagedEmail) {
        val k = Learning.keyFor(e.from, e.subject)
        rules[k]?.let { rules[k] = it.copy(applied = it.applied + 1); saveRules() }
    }

    /** The rule to apply automatically to this email, if one is active. */
    private fun activeRule(raw: RawEmail): LearnedRule? {
        val st = _state.value.settings
        if (!st.autoLearn) return null
        val r = rules[Learning.keyFor(raw.from, raw.subject)] ?: return null
        if (!r.enabled || r.count < st.learnAfter) return null
        if (r.action == RuleAction.MOVE && r.accountId != raw.key.substringBefore(':')) return null
        return r
    }

    fun toggleRule(key: String) {
        rules[key]?.let { rules[key] = it.copy(enabled = !it.enabled); saveRules() }
    }

    fun removeRule(key: String) {
        if (rules.remove(key) != null) saveRules()
    }

    /** Undo for emails the app handled on its own: restores them and resets the rule. */
    fun undoAuto(keys: List<String>) {
        keys.forEach { key ->
            val e = pendingDeletes[key]?.first
            undoDelete(key)
            if (e != null) {
                val rk = Learning.keyFor(e.from, e.subject)
                rules[rk]?.let { rules[rk] = it.copy(count = 0, updated = System.currentTimeMillis()) }
            }
        }
        saveRules()
    }
}
