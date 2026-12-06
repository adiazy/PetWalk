package com.alexdiaz.mailtriage

import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Your spam sender list, kept in the Google Sheet "Mail Triage – Spam Sender List".
 * Columns used (by header name): Block, Match type, Pattern. Other columns are notes.
 * Only rows with Block = TRUE are applied, to every account.
 */
data class BlockEntry(val type: String, val pattern: String) {
    fun describe() = "$type: $pattern"
}

object SpamList {
    const val DEFAULT_URL =
        "https://docs.google.com/spreadsheets/d/1UdAz3wh6YRsKo4GaeqkH5acvDHA2PVUUgrIWVAzyxyc/gviz/tq?tqx=out:csv&sheet=Blocklist"

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** Downloads the sheet as CSV text. Throws on failure. */
    fun download(url: String): String {
        val req = Request.Builder().url(url).build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
            if (body.trimStart().startsWith("<")) {
                throw RuntimeException("the sheet isn't shared by link (got a sign-in page)")
            }
            return body
        }
    }

    /** Active (Block = TRUE) entries from the CSV. */
    fun parse(csv: String): List<BlockEntry> {
        val rows = parseCsv(csv)
        if (rows.isEmpty()) return emptyList()
        val header = rows.first().map { it.trim().lowercase() }
        val iBlock = header.indexOfFirst { it == "block" }.takeIf { it >= 0 } ?: 0
        val iType = header.indexOfFirst { it.startsWith("match") }.takeIf { it >= 0 } ?: 1
        val iPattern = header.indexOfFirst { it == "pattern" }.takeIf { it >= 0 } ?: 2
        return rows.drop(1).mapNotNull { r ->
            val block = r.getOrNull(iBlock)?.trim()?.lowercase()
            val type = r.getOrNull(iType)?.trim().orEmpty()
            val pattern = r.getOrNull(iPattern)?.trim().orEmpty()
            if (block !in setOf("true", "yes", "1", "x", "✓") || type.isBlank() || pattern.isBlank()) null
            else BlockEntry(type, pattern)
        }
    }

    /** First entry this email matches, or null. */
    fun match(entries: List<BlockEntry>, from: String, subject: String): BlockEntry? {
        val address = Learning.senderOf(from)
        val domain = address.substringAfter('@', "")
        val name = from.substringBefore('<').trim().trim('"').ifBlank { from }.lowercase()
        val subj = subject.lowercase()
        return entries.firstOrNull { e ->
            val p = e.pattern.lowercase()
            when (e.type.trim().lowercase()) {
                "domain" -> domain == p || domain.endsWith(".$p")
                "sender address", "address", "sender" -> address == p
                "sender name contains", "name contains" -> name.contains(p)
                "subject contains", "subject" -> subj.contains(p)
                else -> false
            }
        }
    }

    /** Minimal RFC 4180 CSV reader (quoted fields, doubled quotes, newlines inside quotes). */
    private fun parseCsv(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') { field.append('"'); i++ }
                    else inQuotes = false
                } else field.append(c)
            } else when (c) {
                '"' -> inQuotes = true
                ',' -> { row.add(field.toString()); field.setLength(0) }
                '\r' -> {}
                '\n' -> { row.add(field.toString()); field.setLength(0); rows.add(row); row = mutableListOf() }
                else -> field.append(c)
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) { row.add(field.toString()); rows.add(row) }
        return rows
    }
}
