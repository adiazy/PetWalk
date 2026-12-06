package com.alexdiaz.mailtriage

import java.util.Date
import java.util.Properties
import javax.activation.DataHandler
import javax.mail.Message
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart
import javax.mail.util.ByteArrayDataSource

/** An email ready to go out. */
data class OutgoingEmail(
    val to: List<String>,
    val cc: List<String>,
    val subject: String,
    val body: String,
    val attachments: List<MailFetcher.Attachment>,
    val inReplyTo: String? = null,
    val references: String? = null
)

/** Sends mail over SMTP with the same login the account uses for IMAP. */
object MailSender {

    private data class Smtp(val host: String, val port: Int, val ssl: Boolean)

    private fun smtpFor(account: MailAccount): Smtp = when (account.provider) {
        Provider.GMAIL -> Smtp("smtp.gmail.com", 465, true)
        Provider.OUTLOOK -> Smtp("smtp-mail.outlook.com", 587, false)    // STARTTLS + OAuth
        Provider.AOL -> Smtp("smtp.aol.com", 465, true)
        Provider.YAHOO -> Smtp("smtp.mail.yahoo.com", 465, true)
        Provider.OTHER -> Smtp(account.host.replaceFirst("imap.", "smtp."), 465, true)
    }

    /** Gmail and Outlook keep a copy in Sent automatically; the others need one saved. */
    fun needsSentCopy(account: MailAccount) =
        account.provider != Provider.GMAIL && account.provider != Provider.OUTLOOK

    /**
     * Sends [mail] from [account]. [secret] is the app password, or a fresh Microsoft token.
     * Returns the sent message (so a copy can be filed in Sent).
     */
    fun send(account: MailAccount, secret: String, mail: OutgoingEmail): MimeMessage {
        val smtp = smtpFor(account)
        val props = Properties().apply {
            put("mail.transport.protocol", "smtp")
            put("mail.smtp.host", smtp.host)
            put("mail.smtp.port", smtp.port.toString())
            put("mail.smtp.auth", "true")
            put("mail.smtp.connectiontimeout", "20000")
            put("mail.smtp.timeout", "60000")
            put("mail.smtp.writetimeout", "60000")
            if (smtp.ssl) {
                put("mail.smtp.ssl.enable", "true")
            } else {
                put("mail.smtp.starttls.enable", "true")
                put("mail.smtp.starttls.required", "true")
            }
            if (account.provider.oauth) {
                put("mail.smtp.auth.mechanisms", "XOAUTH2")
                put("mail.smtp.auth.login.disable", "true")
                put("mail.smtp.auth.plain.disable", "true")
            }
        }
        val session = Session.getInstance(props)
        val msg = MimeMessage(session).apply {
            setFrom(InternetAddress(account.email))
            setRecipients(Message.RecipientType.TO, mail.to.joinToString(","))
            if (mail.cc.isNotEmpty()) setRecipients(Message.RecipientType.CC, mail.cc.joinToString(","))
            setSubject(mail.subject, "UTF-8")
            sentDate = Date()
            mail.inReplyTo?.let { setHeader("In-Reply-To", it) }
            val refs = listOfNotNull(mail.references, mail.inReplyTo).joinToString(" ").trim()
            if (refs.isNotEmpty()) setHeader("References", refs)

            val textPart = MimeBodyPart().apply { setText(mail.body, "UTF-8") }
            if (mail.attachments.isEmpty()) {
                setContent(MimeMultipart().apply { addBodyPart(textPart) })
            } else {
                val mp = MimeMultipart("mixed")
                mp.addBodyPart(textPart)
                mail.attachments.forEach { a ->
                    mp.addBodyPart(MimeBodyPart().apply {
                        dataHandler = DataHandler(ByteArrayDataSource(a.bytes, a.mimeType))
                        fileName = a.name
                        disposition = javax.mail.Part.ATTACHMENT
                    })
                }
                setContent(mp)
            }
            saveChanges()
        }

        val transport = session.getTransport("smtp")
        try {
            transport.connect(smtp.host, smtp.port, account.email, secret)
            transport.sendMessage(msg, msg.allRecipients)
        } finally {
            transport.close()
        }
        return msg
    }

    /** Splits "a@x.com, b@y.com; c@z.com" into clean addresses. */
    fun parseAddresses(s: String): List<String> =
        s.split(',', ';', ' ', '\n').map { it.trim().trim('<', '>') }.filter { it.contains('@') }

    /** "Re: " / "Fwd: " without stacking prefixes. */
    fun prefixed(prefix: String, subject: String): String {
        val bare = subject.trim()
        return if (bare.lowercase().startsWith(prefix.lowercase())) bare else "$prefix $bare"
    }
}
