package com.alexdiaz.mailtriage

import com.sun.mail.imap.IMAPFolder
import java.util.Date
import java.util.Properties
import javax.mail.Address
import javax.mail.Folder
import javax.mail.Message
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.Session
import javax.mail.Store
import javax.mail.Flags
import javax.mail.internet.InternetAddress
import javax.mail.FetchProfile
import javax.mail.UIDFolder

/**
 * Reads recent INBOX messages over IMAP (read-only: it never moves, deletes or
 * marks anything on the server).
 */
object MailFetcher {

    // ---- One connection at a time per account, with retry when the server drops it ----
    private val accountLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** True for "server hung up" errors (e.g. "* BYE IMAP4rev1 Server logging out"). */
    private fun isConnectionDrop(e: Throwable): Boolean = generateSequence(e) { it.cause }.any { t ->
        t is javax.mail.FolderClosedException || t is javax.mail.StoreClosedException ||
            t is java.net.SocketException || t is java.net.SocketTimeoutException ||
            t is java.io.EOFException ||
            (t.message?.contains("BYE", ignoreCase = true) == true) ||
            (t.message?.contains("connection", ignoreCase = true) == true)
    }

    /**
     * Runs [block] holding this account's lock (servers like AOL/Yahoo reject too many
     * connections at once) and retries up to 3 times if the server drops the connection.
     * Every operation is safe to repeat (moves skip messages already gone).
     */
    private inline fun <T> withAccount(account: MailAccount, block: () -> T): T {
        val lock = accountLocks.getOrPut(account.id) { Any() }
        synchronized(lock) {
            var attempt = 0
            while (true) {
                try {
                    return block()
                } catch (e: Exception) {
                    attempt++
                    if (attempt >= 3 || !isConnectionDrop(e)) throw e
                    Thread.sleep(1500L * attempt)
                }
            }
        }
    }

    /**
     * @param secret app password, or an OAuth access token for Outlook (XOAUTH2).
     */
    /**
     * Returns the newest [maxMessages] emails in INBOX, whatever their date. As you delete
     * or move emails, older ones move up into this window on the next refresh.
     * Bodies are only downloaded for emails not in [knownKeys] (already triaged).
     */
    fun fetch(
        account: MailAccount,
        secret: String,
        maxMessages: Int,
        knownKeys: Set<String>
    ): List<RawEmail> {
        return withAccount(account) {
            val store = connect(account, secret)
            try {
                val inbox = store.getFolder("INBOX") as IMAPFolder
                inbox.open(Folder.READ_ONLY)
                try {
                    val total = inbox.messageCount
                    if (total <= 0) return emptyList()
                    val first = maxOf(1, total - maxMessages + 1)
                    val messages = inbox.getMessages(first, total)

                    // One round trip for headers, flags and UIDs instead of one per email.
                    val fp = FetchProfile().apply {
                        add(FetchProfile.Item.ENVELOPE)
                        add(FetchProfile.Item.FLAGS)
                        add(UIDFolder.FetchProfileItem.UID)
                    }
                    inbox.fetch(messages, fp)

                    return messages.mapNotNull { msg ->
                        runCatching {
                            val key = "${account.id}:${inbox.getUID(msg)}"
                            RawEmail(
                                key = key,
                                accountEmail = account.email,
                                from = formatFrom(msg.from),
                                subject = msg.subject ?: "(no subject)",
                                dateMillis = (msg.receivedDate ?: msg.sentDate ?: Date()).time,
                                body = if (key in knownKeys) "" else extractText(msg).take(2000),
                                unread = !msg.isSet(Flags.Flag.SEEN)
                            )
                        }.getOrNull()
                    }.sortedByDescending { it.dateMillis }
                } finally {
                    inbox.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    /** Re-reads specific INBOX emails (with body text) for re-summarizing. Missing ones are skipped. */
    fun fetchByUids(account: MailAccount, secret: String, uids: List<Long>): List<RawEmail> {
        return withAccount(account) {
            val store = connect(account, secret)
            try {
                val inbox = store.getFolder("INBOX") as IMAPFolder
                inbox.open(Folder.READ_ONLY)
                try {
                    val out = mutableListOf<RawEmail>()
                    uids.chunked(100).forEach { chunk ->
                        val msgs = inbox.getMessagesByUID(chunk.toLongArray()).filterNotNull().toTypedArray()
                        inbox.fetch(msgs, FetchProfile().apply {
                            add(FetchProfile.Item.ENVELOPE); add(FetchProfile.Item.FLAGS); add(UIDFolder.FetchProfileItem.UID)
                        })
                        msgs.forEach { msg ->
                            runCatching {
                                out += RawEmail(
                                    key = "${account.id}:${inbox.getUID(msg)}",
                                    accountEmail = account.email,
                                    from = formatFrom(msg.from),
                                    subject = msg.subject ?: "(no subject)",
                                    dateMillis = (msg.receivedDate ?: msg.sentDate ?: Date()).time,
                                    body = extractText(msg).take(2000),
                                    unread = !msg.isSet(Flags.Flag.SEEN)
                                )
                            }
                        }
                    }
                    out
                } finally {
                    inbox.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    /** Full content of one message, for the reader screen. */
    data class FullEmail(
        val from: String,
        val to: String,
        val subject: String,
        val dateMillis: Long,
        val html: String?,
        val text: String,
        // For reply / forward:
        val replyTo: List<String> = emptyList(),   // plain addresses to reply to
        val toAddrs: List<String> = emptyList(),
        val ccAddrs: List<String> = emptyList(),
        val messageId: String? = null,
        val references: String? = null,
        val attachmentNames: List<String> = emptyList()
    ) {
        /** Body as plain text (from the text part, or the HTML stripped). */
        val plainText: String get() = text.ifBlank { html?.let { htmlToText(it) }.orEmpty() }
    }

    /** One attachment's content (outgoing, or copied from an email being forwarded). */
    class Attachment(val name: String, val mimeType: String, val bytes: ByteArray)

    fun htmlToText(html: String): String = clean(stripHtml(html))

    private fun addrs(a: Array<Address>?): List<String> =
        a?.mapNotNull { (it as? InternetAddress)?.address?.lowercase() }.orEmpty()

    /** Collects attachment parts (any part with a filename that isn't the body). */
    private fun collectAttachments(part: Part, out: MutableList<Part>) {
        if (part.isMimeType("multipart/*")) {
            val mp = part.content as? Multipart ?: return
            for (i in 0 until mp.count) collectAttachments(mp.getBodyPart(i), out)
        } else if (!part.fileName.isNullOrBlank() &&
            (Part.ATTACHMENT.equals(part.disposition, true) || !part.isMimeType("text/*"))) {
            out += part
        }
    }

    /** Downloads the attachments of one INBOX message (used when forwarding). */
    fun fetchAttachments(account: MailAccount, secret: String, uid: Long): List<Attachment> {
        return withAccount(account) {
            val store = connect(account, secret)
            try {
                val inbox = store.getFolder("INBOX") as IMAPFolder
                inbox.open(Folder.READ_ONLY)
                try {
                    val msg = inbox.getMessageByUID(uid) ?: return emptyList()
                    val parts = mutableListOf<Part>()
                    collectAttachments(msg, parts)
                    return parts.map { p ->
                        Attachment(
                            name = javax.mail.internet.MimeUtility.decodeText(p.fileName),
                            mimeType = p.contentType.substringBefore(';').trim().ifBlank { "application/octet-stream" },
                            bytes = p.inputStream.use { it.readBytes() }
                        )
                    }
                } finally {
                    inbox.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    /** Saves a copy of a sent message to the account's Sent folder (for providers that don't do it). */
    fun appendToSent(account: MailAccount, secret: String, message: javax.mail.Message) {
        return withAccount(account) {
            val store = connect(account, secret)
            try {
                val all = store.defaultFolder.list("*")
                val sent = all.firstOrNull { f ->
                    (f as? IMAPFolder)?.attributes?.any { it.equals("\\Sent", true) } == true
                } ?: listOf("Sent", "Sent Items", "Sent Messages", "INBOX.Sent", "Enviados")
                    .firstNotNullOfOrNull { n -> all.firstOrNull { it.fullName.equals(n, true) } }
                ?: return
                message.setFlag(Flags.Flag.SEEN, true)
                sent.appendMessages(arrayOf(message))
            } finally {
                store.close()
            }
        }
    }

    /** Reads the full message and marks it as read on the server. */
    fun fetchFull(account: MailAccount, secret: String, uid: Long): FullEmail {
        return withAccount(account) {
            val store = connect(account, secret)
            try {
                val inbox = store.getFolder("INBOX") as IMAPFolder
                inbox.open(Folder.READ_WRITE)
                try {
                    val msg = inbox.getMessageByUID(uid)
                        ?: throw IllegalStateException("This email is no longer in the inbox")
                    runCatching { msg.setFlag(Flags.Flag.SEEN, true) }
                    return FullEmail(
                        from = formatFrom(msg.from),
                        to = msg.getRecipients(Message.RecipientType.TO)
                            ?.joinToString(", ") { formatFrom(arrayOf(it)) } ?: "",
                        subject = msg.subject ?: "(no subject)",
                        dateMillis = (msg.receivedDate ?: msg.sentDate ?: Date()).time,
                        html = findPart(msg, "text/html"),
                        text = findPart(msg, "text/plain") ?: "",
                        replyTo = addrs(msg.replyTo).ifEmpty { addrs(msg.from) },
                        toAddrs = addrs(msg.getRecipients(Message.RecipientType.TO)),
                        ccAddrs = addrs(msg.getRecipients(Message.RecipientType.CC)),
                        messageId = msg.getHeader("Message-ID")?.firstOrNull(),
                        references = msg.getHeader("References")?.firstOrNull(),
                        attachmentNames = runCatching {
                            val parts = mutableListOf<Part>(); collectAttachments(msg, parts)
                            parts.map { javax.mail.internet.MimeUtility.decodeText(it.fileName) }
                        }.getOrDefault(emptyList())
                    )
                } finally {
                    inbox.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    /**
     * Moves one message from INBOX to the account's Trash folder (recoverable there
     * for the provider's usual period, e.g. 30 days in Gmail).
     */
    fun moveToTrash(account: MailAccount, secret: String, uid: Long) =
        move(account, secret, uid) { store ->
            findTrash(store) ?: throw IllegalStateException("Couldn't find the Trash folder")
        }

    /** Marks one INBOX message read (or unread) on the server. */
    fun setSeen(account: MailAccount, secret: String, uid: Long, seen: Boolean) {
        return withAccount(account) {
            val store = connect(account, secret)
            try {
                val inbox = store.getFolder("INBOX") as IMAPFolder
                inbox.open(Folder.READ_WRITE)
                try {
                    inbox.getMessageByUID(uid)?.setFlag(Flags.Flag.SEEN, seen)
                } finally {
                    inbox.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    /**
     * Archives one message: Gmail -> All Mail (just removes the Inbox label);
     * Outlook/Yahoo/AOL -> their Archive folder. Creates "Archive" if the account has none.
     */
    fun archive(account: MailAccount, secret: String, uid: Long) =
        move(account, secret, uid) { store -> findOrCreateArchive(store) }

    private fun findOrCreateArchive(store: Store): Folder {
        val all = store.defaultFolder.list("*")
        fun attrs(f: Folder) = (f as? IMAPFolder)?.attributes?.toList().orEmpty()
        // RFC 6154 special-use flags: \Archive first, then Gmail's \All (All Mail)
        all.firstOrNull { f -> attrs(f).any { it.equals("\\Archive", true) } }?.let { return it }
        all.firstOrNull { f -> attrs(f).any { it.equals("\\All", true) } }?.let { return it }
        val names = listOf("[Gmail]/All Mail", "[Google Mail]/All Mail", "Archive", "Archives",
            "INBOX.Archive", "Archivo", "[Gmail]/Todos")
        for (n in names) all.firstOrNull { it.fullName.equals(n, ignoreCase = true) }?.let { return it }
        val created = store.getFolder("Archive")
        if (!created.exists()) created.create(Folder.HOLDS_MESSAGES)
        return created
    }

    /** An inbox email that matches your spam list. */
    data class SpamHit(val uid: Long, val from: String, val subject: String, val entryId: String)

    /**
     * Checks EVERY email in INBOX (sender and subject only, in batches) against [entries].
     * Read-only: nothing is moved here. [progress] gets (checked, total).
     */
    fun scanInboxForSpam(
        account: MailAccount, secret: String, entries: List<SpamEntry>,
        progress: (Int, Int) -> Unit
    ): List<SpamHit> {
        return withAccount(account) {
            val store = connect(account, secret)
            try {
                val inbox = store.getFolder("INBOX") as IMAPFolder
                inbox.open(Folder.READ_ONLY)
                try {
                    val total = inbox.messageCount
                    val hits = mutableListOf<SpamHit>()
                    var start = 1
                    while (start <= total) {
                        val end = minOf(total, start + 499)
                        val batch = inbox.getMessages(start, end)
                        inbox.fetch(batch, FetchProfile().apply {
                            add(FetchProfile.Item.ENVELOPE)
                            add(UIDFolder.FetchProfileItem.UID)
                        })
                        batch.forEach { m ->
                            runCatching {
                                val from = formatFrom(m.from)
                                val subject = m.subject ?: ""
                                SpamList.match(entries, from, subject)?.let { e ->
                                    hits += SpamHit(inbox.getUID(m), from, subject, e.id)
                                }
                            }
                        }
                        progress(end, total)
                        start = end + 1
                    }
                    return hits
                } finally {
                    inbox.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    /** One sender seen in an inbox: how many emails, and the newest subject. */
    data class SenderCount(val address: String, val name: String, var count: Int, var latestSubject: String, var latestDate: Long)

    /** Counts emails per sender address across the whole INBOX (sender + subject + date only). */
    fun scanSenders(account: MailAccount, secret: String, progress: (Int, Int) -> Unit): List<SenderCount> {
        return withAccount(account) {
            val store = connect(account, secret)
            try {
                val inbox = store.getFolder("INBOX") as IMAPFolder
                inbox.open(Folder.READ_ONLY)
                try {
                    val total = inbox.messageCount
                    val map = mutableMapOf<String, SenderCount>()
                    var start = 1
                    while (start <= total) {
                        val end = minOf(total, start + 499)
                        val batch = inbox.getMessages(start, end)
                        inbox.fetch(batch, FetchProfile().apply { add(FetchProfile.Item.ENVELOPE) })
                        batch.forEach { m ->
                            runCatching {
                                val a = m.from?.firstOrNull() as? InternetAddress ?: return@runCatching
                                val addr = a.address?.lowercase() ?: return@runCatching
                                val date = (m.receivedDate ?: m.sentDate)?.time ?: 0L
                                val sc = map.getOrPut(addr) { SenderCount(addr, a.personal ?: "", 0, "", 0L) }
                                sc.count++
                                if (date >= sc.latestDate) { sc.latestDate = date; sc.latestSubject = m.subject ?: "" }
                            }
                        }
                        progress(end, total)
                        start = end + 1
                    }
                    return map.values.toList()
                } finally {
                    inbox.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    /** Moves many INBOX messages to Spam/Junk in batches. Returns how many were moved. */
    fun bulkMoveToSpam(account: MailAccount, secret: String, uids: List<Long>, progress: (Int, Int) -> Unit): Int {
        return withAccount(account) {
            if (uids.isEmpty()) return 0
            val store = connect(account, secret)
            try {
                val dest = findJunk(store) ?: findTrash(store)
                    ?: throw IllegalStateException("Couldn't find a Spam or Trash folder")
                val inbox = store.getFolder("INBOX") as IMAPFolder
                inbox.open(Folder.READ_WRITE)
                var moved = 0
                try {
                    uids.chunked(200).forEach { chunk ->
                        val msgs = inbox.getMessagesByUID(chunk.toLongArray()).filterNotNull().toTypedArray()
                        if (msgs.isNotEmpty()) {
                            try {
                                inbox.moveMessages(msgs, dest)
                            } catch (e: Exception) {
                                inbox.copyMessages(msgs, dest)
                                msgs.forEach { it.setFlag(Flags.Flag.DELETED, true) }
                                inbox.expunge(msgs)
                            }
                            moved += msgs.size
                        }
                        progress(moved, uids.size)
                    }
                } finally {
                    if (inbox.isOpen) inbox.close(false)
                }
                return moved
            } finally {
                store.close()
            }
        }
    }

    /** Moves one message to the account's Spam/Junk folder (Trash if it has none). */
    fun moveToSpam(account: MailAccount, secret: String, uid: Long) =
        move(account, secret, uid) { store ->
            findJunk(store) ?: findTrash(store)
                ?: throw IllegalStateException("Couldn't find a Spam or Trash folder")
        }

    private fun findJunk(store: Store): Folder? {
        val all = store.defaultFolder.list("*")
        all.firstOrNull { f ->
            (f as? IMAPFolder)?.attributes?.any { it.equals("\\Junk", ignoreCase = true) } == true
        }?.let { return it }
        val names = listOf("[Gmail]/Spam", "[Google Mail]/Spam", "Junk", "Junk Email", "Junk E-mail",
            "Spam", "Bulk Mail", "Bulk", "INBOX.Junk", "INBOX.Spam", "Correo no deseado")
        for (n in names) all.firstOrNull { it.fullName.equals(n, ignoreCase = true) }?.let { return it }
        return all.firstOrNull { it.name.contains("spam", true) || it.name.contains("junk", true) }
    }

    /** Moves one message from INBOX to the folder with this full name. */
    fun moveToFolder(account: MailAccount, secret: String, uid: Long, folderFullName: String) =
        move(account, secret, uid) { store ->
            store.getFolder(folderFullName).takeIf { it.exists() }
                ?: throw IllegalStateException("Folder \"$folderFullName\" no longer exists")
        }

    private fun move(account: MailAccount, secret: String, uid: Long, target: (Store) -> Folder) {
        return withAccount(account) {
            val store = connect(account, secret)
            try {
                val inbox = store.getFolder("INBOX") as IMAPFolder
                inbox.open(Folder.READ_WRITE)
                try {
                    val msg = inbox.getMessageByUID(uid) ?: return   // already gone
                    val dest = target(store)
                    try {
                        inbox.moveMessages(arrayOf(msg), dest)        // IMAP MOVE
                    } catch (e: Exception) {
                        inbox.copyMessages(arrayOf(msg), dest)        // older servers
                        msg.setFlag(Flags.Flag.DELETED, true)
                        inbox.expunge(arrayOf(msg))
                    }
                } finally {
                    if (inbox.isOpen) inbox.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    /** Folders (Gmail: labels) a message can be moved into, excluding the inbox itself. */
    fun listFolders(account: MailAccount, secret: String): List<String> {
        return withAccount(account) {
            val store = connect(account, secret)
            try {
                return store.defaultFolder.list("*")
                    .filter { f ->
                        !f.fullName.equals("INBOX", ignoreCase = true) &&
                            runCatching { (f.type and Folder.HOLDS_MESSAGES) != 0 }.getOrDefault(false)
                    }
                    .map { it.fullName }
                    .sortedWith(compareBy<String> { it.startsWith("[") }.thenBy { it.lowercase() })
            } finally {
                store.close()
            }
        }
    }

    private fun findTrash(store: Store): Folder? {
        val all = store.defaultFolder.list("*")
        // Preferred: the folder the server marks as Trash (RFC 6154)
        all.firstOrNull { f ->
            (f as? IMAPFolder)?.attributes?.any { it.equals("\\Trash", ignoreCase = true) } == true
        }?.let { return it }
        val names = listOf("[Gmail]/Trash", "[Google Mail]/Trash", "Deleted", "Deleted Items",
            "Deleted Messages", "Trash", "INBOX.Trash", "Papelera", "[Gmail]/Papelera")
        for (n in names) all.firstOrNull { it.fullName.equals(n, ignoreCase = true) }?.let { return it }
        return all.firstOrNull { it.name.contains("trash", true) || it.name.contains("deleted", true) }
    }

    private fun connect(account: MailAccount, secret: String): Store {
        val props = Properties().apply {
            put("mail.store.protocol", "imaps")
            put("mail.imaps.host", account.host)
            put("mail.imaps.port", "993")
            put("mail.imaps.ssl.enable", "true")
            put("mail.imaps.connectiontimeout", "20000")
            put("mail.imaps.timeout", "30000")
            if (account.provider.oauth) {
                put("mail.imaps.auth.mechanisms", "XOAUTH2")
                put("mail.imaps.sasl.enable", "false")
                put("mail.imaps.auth.login.disable", "true")
                put("mail.imaps.auth.plain.disable", "true")
            }
        }
        val session = Session.getInstance(props)
        val store = session.getStore("imaps")
        store.connect(account.host, 993, account.email, secret)
        return store
    }

    private fun formatFrom(addresses: Array<Address>?): String {
        val a = addresses?.firstOrNull() ?: return "(unknown)"
        return if (a is InternetAddress) {
            val name = a.personal
            if (name.isNullOrBlank()) a.address else "$name <${a.address}>"
        } else a.toString()
    }

    /** Prefers text/plain; falls back to stripped HTML. */
    private fun extractText(part: Part): String {
        findPart(part, "text/plain")?.let { return clean(it) }
        findPart(part, "text/html")?.let { return clean(stripHtml(it)) }
        return ""
    }

    private fun findPart(part: Part, mime: String): String? {
        if (part.isMimeType(mime)) return part.content as? String
        if (part.isMimeType("multipart/*")) {
            val mp = part.content as? Multipart ?: return null
            for (i in 0 until mp.count) {
                findPart(mp.getBodyPart(i), mime)?.let { return it }
            }
        }
        if (part.isMimeType("message/rfc822")) {
            (part.content as? Part)?.let { return findPart(it, mime) }
        }
        return null
    }

    private fun stripHtml(html: String): String = html
        .replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
        .replace(Regex("(?i)<br\\s*/?>|</p>|</div>|</tr>"), "\n")
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ").replace("&amp;", "&")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'").replace("&quot;", "\"")

    private fun clean(s: String): String = s
        .replace(Regex("[ \\t\\u00A0]+"), " ")
        .replace(Regex("\\n\\s*\\n+"), "\n")
        .trim()
}
