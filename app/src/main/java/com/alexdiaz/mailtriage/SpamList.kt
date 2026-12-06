package com.alexdiaz.mailtriage

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** How a spam-list entry matches an email. */
enum class SpamMatch(val label: String) {
    DOMAIN("Sender domain"),
    ADDRESS("Sender address"),
    NAME("Sender name contains"),
    SUBJECT("Subject contains");

    companion object {
        fun fromSheet(s: String): SpamMatch = when (s.trim().lowercase()) {
            "domain" -> DOMAIN
            "sender address" -> ADDRESS
            "sender name contains" -> NAME
            else -> SUBJECT
        }
    }
}

/** One entry in your spam list, kept on the phone (encrypted). */
data class SpamEntry(
    val id: String = UUID.randomUUID().toString().take(10),
    val block: Boolean = true,
    val match: SpamMatch,
    val pattern: String,
    val example: String = "",
    val timesSeen: Int = 0,
    val lastSeen: String = "",
    val source: String = "Added by you"
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("block", block).put("match", match.name).put("pattern", pattern)
        .put("example", example).put("seen", timesSeen).put("last", lastSeen).put("source", source)

    companion object {
        fun fromJson(o: JSONObject) = SpamEntry(
            id = o.optString("id").ifBlank { UUID.randomUUID().toString().take(10) },
            block = o.optBoolean("block", true),
            match = runCatching { SpamMatch.valueOf(o.getString("match")) }.getOrDefault(SpamMatch.SUBJECT),
            pattern = o.optString("pattern"),
            example = o.optString("example"),
            timesSeen = o.optInt("seen"),
            lastSeen = o.optString("last"),
            source = o.optString("source")
        )
    }
}

object SpamList {
    /** Free mailbox providers: block the address, never the whole domain. */
    val freeProviders = setOf(
        "gmail.com", "googlemail.com", "yahoo.com", "myyahoo.com", "ymail.com", "aol.com",
        "hotmail.com", "outlook.com", "live.com", "msn.com", "icloud.com", "me.com",
        "proton.me", "protonmail.com", "gmx.com", "mail.com", "yahoo.com.mx", "hotmail.es",
        "outlook.es", "prodigy.net.mx"
    )

    fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** First active entry this email matches, or null. */
    fun match(entries: List<SpamEntry>, from: String, subject: String): SpamEntry? {
        val address = Learning.senderOf(from)
        val domain = address.substringAfter('@', "")
        val name = from.substringBefore('<').trim().trim('"').ifBlank { from }.lowercase()
        val subj = subject.lowercase()
        return entries.firstOrNull { e ->
            if (!e.block || e.pattern.isBlank()) return@firstOrNull false
            val p = e.pattern.trim().lowercase()
            when (e.match) {
                SpamMatch.DOMAIN -> domain == p || domain.endsWith(".$p")
                SpamMatch.ADDRESS -> address == p
                SpamMatch.NAME -> name.contains(p)
                SpamMatch.SUBJECT -> subj.contains(p)
            }
        }
    }

    /** Entries for the Spam button: block this address, or the whole domain (not for free providers). */
    fun addressEntry(e: TriagedEmail) = SpamEntry(
        match = SpamMatch.ADDRESS, pattern = Learning.senderOf(e.from), example = e.subject,
        timesSeen = 1, lastSeen = today(), source = "Spam button"
    )

    fun domainEntry(e: TriagedEmail): SpamEntry? {
        val domain = Learning.senderOf(e.from).substringAfter('@', "")
        if (domain.isBlank() || domain in freeProviders) return null
        return SpamEntry(
            match = SpamMatch.DOMAIN, pattern = domain, example = e.subject,
            timesSeen = 1, lastSeen = today(), source = "Spam button"
        )
    }

    private fun s(block: Boolean, type: String, pattern: String, account: String, seen: Int, last: String, example: String) =
        SpamEntry(
            id = "seed-" + pattern.lowercase().hashCode().toUInt().toString(16),
            block = block, match = SpamMatch.fromSheet(type), pattern = pattern,
            example = example, timesSeen = seen, lastSeen = last,
            source = "From spam folder ($account)"
        )

    /** Your list as it was in the Google Sheet on Dec 5, 2026 (loaded once, on first run). */
    val seed: List<SpamEntry> = listOf(
        s(true, "Domain", "infalios.com", "Gmail", 20, "2026-12-04", "¡Bono de bienvenida del 300% en 1xBet!"),
        s(true, "Domain", "norivar.com", "Gmail", 3, "2026-11-17", "Primavera en las Sierras: 4 noches y pagá 3"),
        s(true, "Domain", "ticketmovil.com.mx", "Gmail", 14, "2026-11-26", "Aplica hoy a los Apoyos Financieros CETYS"),
        s(true, "Domain", "iemail.moneylion.com", "Gmail", 11, "2026-12-01", "Claim your personal loan offers."),
        s(true, "Domain", "sandiegorealestatehunter.com", "Gmail", 6, "2026-12-04", "San Diego Market Report"),
        s(true, "Domain", "e.ancel.com", "Gmail", 3, "2026-12-04", "Last Call: 6 Prizes Are Up for Grabs!"),
        s(true, "Domain", "nembol.co.uk", "Gmail", 3, "2026-12-02", "Nembol 50% off: grab your coupon"),
        s(true, "Domain", "hostgator.com.br", "Gmail", 3, "2026-12-01", "Quer ganhar 3 presentes nessa Black?"),
        s(true, "Domain", "immortalitea.com", "Gmail", 3, "2026-11-27", "Final markdown: 60% off"),
        s(true, "Domain", "nedm.asus.com", "Gmail", 2, "2026-11-28", "Happy Thanksgiving From ASUS!"),
        s(true, "Domain", "realvnc.com", "Gmail", 1, "2026-11-26", "Introducing RealVNC's Automation Agent"),
        s(true, "Domain", "r.groupon.com", "Gmail", 1, "2026-11-19", "up to 40% off"),
        s(true, "Sender address", "tara.collins@myyahoo.com", "Gmail", 2, "2026-11-20", "App Strategy"),
        s(true, "Sender address", "rohitsharmaseo92@gmail.com", "Gmail", 1, "2026-11-11", "AI App Development"),
        s(true, "Subject contains", "Has ganado", "Gmail", 3, "2026-11-22", "Has ganado un kit Medicare de Doctoralia"),
        s(true, "Subject contains", "You have won", "Gmail", 1, "2026-11-14", "You have won a YETI PATRIOTIC Bundle"),
        s(true, "Subject contains", "paquete esperando entrega", "Gmail", 1, "2026-11-29", "Tienes (1) paquete esperando entrega"),
        s(true, "Subject contains", "Árbol de Navidad artificial", "Gmail", 1, "2026-11-21", "Estamos preparando tu Árbol de Navidad"),
        s(false, "Domain", "sdzwa.org", "Gmail", 10, "2026-11-30", "Your Wild Holidays Member Preview"),
        s(false, "Sender address", "no-reply@wincher.com", "Gmail", 3, "2026-11-29", "Your Google Position Summary for savonotc.store"),
        s(false, "Sender address", "donotreply@returnsettlement.com", "Gmail", 2, "2026-11-28", "LEGAL NOTICE OF CLASS ACTION SETTLEMENT – AMAZON RETURN POLICY"),
        s(false, "Sender address", "analytics-noreply@google.com", "Gmail", 1, "2026-11-06", "Find new customers during the holidays"),
        s(false, "Sender address", "citicards@info6.citi.com", "Gmail", 1, "2026-11-22", "Reminder: A card is still locked"),
        s(false, "Sender address", "hostgator@eiglatam.com", "Gmail", 1, "2026-11-11", "Verificar datos en el Whois del dominio savonotc.store"),
        s(true, "Domain", "americanretireetoday.com", "AOL", 102, "2026-12-05", "Woman Fatally Stabbed Inside Astoria Bagel Shop"),
        s(true, "Domain", "fluf.io", "AOL", 37, "2026-12-04", "FLUF Market News Brief"),
        s(true, "Domain", "email.universalstudioshollywood.com", "AOL", 28, "2026-12-05", "Your Latest Extras Is Here!"),
        s(true, "Domain", "mkt.enviaflores.com", "AOL", 16, "2026-12-05", "¿Y si este diciembre le sorprendes el DOBLE?"),
        s(true, "Domain", "alidropship.com", "AOL", 16, "2026-12-05", "Your \$100 gift is reserved"),
        s(true, "Domain", "email.bbc.co.uk", "AOL", 15, "2026-12-04", "The fastest ever FA Cup goal"),
        s(true, "Domain", "deals.aliexpress.com", "AOL", 15, "2026-11-10", "See if you like their pick"),
        s(true, "Domain", "mail.aliexpress.com", "AOL", 1, "2026-12-05", "Still browsing EB-BR800ABU…?"),
        s(true, "Domain", "e.upgrade.com", "AOL", 10, "2026-12-05", "Don't miss out on this special offer"),
        s(true, "Domain", "m1.panerabread.com", "AOL", 8, "2026-12-04", "Buy one cookie, get one FREE!"),
        s(true, "Domain", "medicalexpo.com", "AOL", 8, "2026-12-01", "Medical Technical Facilities"),
        s(true, "Sender address", "shop@poshmark.com", "AOL", 7, "2026-12-05", "New Arrivals: Cetaphil"),
        s(true, "Domain", "mail.equipt.com", "AOL", 6, "2026-12-03", "Get dealer offers for your idle equipment"),
        s(true, "Domain", "message.bloomberg.com", "AOL", 5, "2026-12-04", "Where to invest right now"),
        s(true, "Domain", "vacationoffer.com", "AOL", 5, "2026-12-01", "This Travel Tuesday…"),
        s(true, "Domain", "news.hazclickahora.es", "AOL", 5, "2026-11-21", "iPhone 18 PRO 28,50€/mes"),
        s(true, "Domain", "elenvio.lms-la.com", "AOL", 4, "2026-12-01", "No dejes pasar… tus puntos"),
        s(true, "Domain", "thehomeloanconnect.com", "AOL", 3, "2026-12-05", "Monthly newsletter from Meteor Mortgage"),
        s(true, "Domain", "kostalanning.com", "AOL", 3, "2026-12-02", "What Will the 2027 Housing Market Look Like?"),
        s(true, "Domain", "sicap-instituto.com", "AOL", 3, "2026-12-01", "¿Y quién le está enseñando a vivir a tus hijos?"),
        s(true, "Domain", "getprospect.com", "AOL", 3, "2026-11-30", "Black Friday pricing ends December 1"),
        s(true, "Domain", "e.livingspaces.com", "AOL", 2, "2026-12-02", "Your Next Favorite Living Room Set"),
        s(true, "Domain", "windscribe.com", "AOL", 2, "2026-12-02", "Biggest Sale of The Year"),
        s(true, "Domain", "e.grainger.com", "AOL", 2, "2026-12-01", "Corrosion Protection"),
        s(true, "Domain", "gandhi.com.mx", "AOL", 2, "2026-11-30", "Hoy termina Cyber Week en Gandhi"),
        s(true, "Domain", "e.equifax.com", "AOL", 2, "2026-11-28", "Checked your credit score lately?"),
        s(true, "Domain", "newsletter.solidgigs.com", "AOL", 2, "2026-11-27", "This is Too Easy"),
        s(true, "Domain", "rjslawupdates.com", "AOL", 2, "2026-11-25", "A Thanksgiving Message from RJS LAW"),
        s(true, "Domain", "news.devolutions.net", "AOL", 2, "2026-11-24", "Black Friday: a free Devolutions PAM license"),
        s(true, "Domain", "tickpick.com", "AOL", 2, "2026-11-20", "Upcoming San Diego Gulls…"),
        s(true, "Domain", "save.insurify.com", "AOL", 2, "2026-11-17", "Need to find some savings…"),
        s(true, "Domain", "drivemotionandcontrol.com", "AOL", 2, "2026-11-17", "¡Nos vemos en Expo Hule 2026!"),
        s(true, "Domain", "jaggaer.com", "AOL", 2, "2026-12-03", "Your Monthly Jaggaer Newsletter"),
        s(true, "Sender name contains", "Lawsuit", "AOL", 37, "2026-12-03", "DraftKings Losses Over \$40K?"),
        s(true, "Sender name contains", "Cornerstone Law", "AOL", 8, "2026-12-05", "Is Your Child Addicted to Social Media?"),
        s(true, "Sender name contains", "0ffer", "AOL", 8, "2026-11-29", "This Top Card 0ffers 0% Intro APR"),
        s(true, "Sender name contains", "lendwyse", "AOL", 7, "2026-12-05", "Still Carrying High-Interest Debt?"),
        s(true, "Sender name contains", "Martha Villegas", "AOL", 5, "2026-12-04", "Payment & Settlement Confirmation"),
        s(true, "Sender name contains", "insurance", "AOL", 15, "2026-11-28", "Want \$39/month Car Insurance?"),
        s(true, "Subject contains", "Nota Fiscal", "AOL", 5, "2026-11-25", "DANFE e XML da Nota Fiscal"),
        s(true, "Subject contains", "Please confirm r", "AOL", 3, "2026-12-04", "Order is arriving… Please confirm receipt"),
        s(true, "Subject contains", "Your Account has been locked", "AOL", 1, "2026-11-21", "adiazy, Your Account has been locked"),
        s(false, "Domain", "linkedin.com", "AOL", 50, "2026-12-04", "Owens Corning Operations Leader recently posted"),
        s(false, "Domain", "mail.fidelity.com", "AOL", 4, "2026-11-25", "Will you be ready to retire…"),
        s(false, "Domain", "alerts.jobot.com", "AOL", 2, "2026-11-19", "Supply Chain Analyst…"),
        s(false, "Domain", "trisearch.com", "AOL", 2, "2026-12-05", "Last Note – Confidential Plant Manager Search"),
        s(false, "Sender address", "samul.diran@gmail.com", "AOL", 1, "2026-12-03", "Re: Alejandro, a quick one about Director of Operations")
    )
}
