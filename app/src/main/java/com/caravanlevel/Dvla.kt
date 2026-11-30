package com.caravanlevel

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * DVLA Vehicle Enquiry Service: tax and MOT status and the registration details for a UK
 * registration. Each person uses their own free API key, typed into Settings; it stays on this
 * phone (its own prefs file, left out of backups) and is never in the app or the repo.
 */
object Dvla {
    private const val URL_VES = "https://driver-vehicle-licensing.api.gov.uk/vehicle-enquiry/v1/vehicles"
    const val APPLY_URL = "https://register-for-ves.driver-vehicle-licensing.api.gov.uk"
    private const val PREFS = "dvla"

    fun key(ctx: Context): String = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("key", "") ?: ""
    fun setKey(ctx: Context, k: String) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("key", k.trim()).apply()

    class Info(val o: JSONObject) {
        fun s(k: String) = o.optString(k).takeIf { o.has(k) && !o.isNull(k) && it.isNotBlank() }
        fun n(k: String) = if (o.has(k) && !o.isNull(k)) o.optInt(k).takeIf { it > 0 } else null
        val taxStatus get() = s("taxStatus")
        val taxDue get() = date(s("taxDueDate"))
        val motStatus get() = s("motStatus")
        val motExpiry get() = date(s("motExpiry"))
        val make get() = s("make")?.let { titleCase(it) }
        val colour get() = s("colour")?.let { titleCase(it) }
        val fuel get() = s("fuelType")?.let { titleCase(it) }
        val engineCc get() = n("engineCapacity")
        val yearMade get() = n("yearOfManufacture")
        val firstReg get() = n("yearOfFirstRegistration")?.let { y -> n("monthOfFirstRegistration")?.let { m -> "%02d/%d".format(m, y) } ?: "$y" }
        val co2 get() = n("co2Emissions")
        val revenueWeight get() = n("revenueWeight")
        val euro get() = s("euroStatus")
        val wheelplan get() = s("wheelPlan")
        val export get() = o.optBoolean("markedForExport", false)
        val scrapped get() = o.optBoolean("markedAsScrapped", false)
        val v5c get() = date(s("dateOfLastV5CIssued"))

        fun lines(): List<String> = listOfNotNull(
            "Tax: ${taxStatus ?: "not known"}" + (taxDue?.let { ", due ${Units.date(it)}" } ?: ""),
            "MOT: ${motStatus ?: "not known"}" + (motExpiry?.let { ", expires ${Units.date(it)}" } ?: ""),
            "",
            make?.let { "Make: $it" },
            colour?.let { "Colour: $it" },
            fuel?.let { "Fuel: $it" },
            engineCc?.let { "Engine: $it cc" },
            yearMade?.let { "Year of manufacture: $it" },
            firstReg?.let { "First registered: $it" },
            co2?.let { "CO2: $it g/km" },
            euro?.let { "Euro status: $it" },
            revenueWeight?.let { "Revenue weight: $it kg" },
            wheelplan?.let { "Wheelplan: ${titleCase(it)}" },
            v5c?.let { "Last V5C issued: ${Units.date(it)}" },
            if (export) "Marked for export" else null,
            if (scrapped) "Marked as scrapped" else null
        )

        private fun titleCase(s: String) = s.lowercase(Locale.UK).split(" ").joinToString(" ") { w ->
            if (w in setOf("bmw", "mg", "vw", "ds")) w.uppercase(Locale.UK) else w.replaceFirstChar { it.titlecase(Locale.UK) }
        }
    }

    private fun date(s: String?): Long? = try {
        s?.let { SimpleDateFormat("yyyy-MM-dd", Locale.UK).parse(it)?.time?.plus(12 * 3600_000L) }
    } catch (_: Exception) { null }

    /** Registration as DVLA wants it: letters and numbers only, in capitals. */
    fun clean(reg: String) = reg.uppercase(Locale.UK).filter { it.isLetterOrDigit() }

    /** Runs on a background thread. Returns the details, or throws with a message to show. */
    fun lookup(key: String, reg: String): Info {
        val c = URL(URL_VES).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 15000; c.readTimeout = 15000
            c.doOutput = true
            c.setRequestProperty("x-api-key", key)
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Accept", "application/json")
            c.outputStream.use { it.write(JSONObject().put("registrationNumber", clean(reg)).toString().toByteArray()) }
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code in 200..299) return Info(JSONObject(body))
            val detail = try {
                JSONObject(body).optJSONArray("errors")?.optJSONObject(0)?.let { it.optString("detail").ifBlank { it.optString("title") } }
            } catch (_: Exception) { null }
            throw Exception(when (code) {
                400 -> "DVLA didn't accept that registration" + (detail?.let { ": $it" } ?: ".")
                403 -> "DVLA didn't accept the API key. Check it in Settings > Experimental."
                404 -> "DVLA has no vehicle with that registration."
                429 -> "Too many checks just now. Try again in a minute."
                in 500..599 -> "The DVLA service isn't working just now. Try again later."
                else -> "DVLA check failed ($code)" + (detail?.let { ": $it" } ?: "")
            })
        } finally { c.disconnect() }
    }
}

/** A reminder that doesn't match DVLA's date: [oldMs] null and [exists] false = to be created. */
class DvlaChange(val title: String, val dueMs: Long, val oldMs: Long?, val exists: Boolean) {
    val text get() = if (!exists) "$title: create for ${Units.date(dueMs)}"
        else "$title: change from ${oldMs?.let { Units.date(it) } ?: "no date"} to ${Units.date(dueMs)}"
}

object DvlaReminders {
    /** What would need changing so the "MOT" and "Road tax" reminders match DVLA's dates. */
    fun changes(v: Vehicle, d: Dvla.Info): List<DvlaChange> = listOfNotNull(
        one(v, "MOT", d.motExpiry), one(v, "Road tax", d.taxDue)
    )

    private fun one(v: Vehicle, title: String, due: Long?): DvlaChange? {
        due ?: return null
        val r = v.reminders.firstOrNull { it.title.equals(title, true) }
        if (r?.dueMs?.let { Units.startOfDay(it) == Units.startOfDay(due) } == true) return null
        return DvlaChange(title, due, r?.dueMs, r != null)
    }

    fun apply(v: Vehicle, changes: List<DvlaChange>) = changes.forEach { c ->
        val r = v.reminders.firstOrNull { it.title.equals(c.title, true) }
        val note = if (c.title == "MOT") "MOT expiry date from DVLA." else "Tax due date from DVLA."
        v.setReminder(c.title, c.dueMs, repeatMonths = r?.repeatMonths?.takeIf { it > 0 } ?: 12,
            repeatMiles = r?.repeatMiles ?: 0, notes = if (r == null || r.notes.isBlank()) note else "")
    }
}

/**
 * Checks DVLA in the background (from the daily 9am alarm): weekly, or daily from a month before
 * the MOT or tax is due until DVLA shows the new date. Saves the record; if the reminders no
 * longer match, a notification opens the vehicle page to ask before changing them.
 */
object DvlaAuto {
    private const val DAY = 24 * 3600_000L
    private const val CHANNEL = "dvla"
    const val EXTRA_ASK = "dvlaAsk"

    private fun renewalSoon(d: Dvla.Info): Boolean {
        val soon = System.currentTimeMillis() + 31 * DAY
        return listOfNotNull(d.motExpiry, d.taxDue).any { it < soon }
    }

    fun runIfDue(ctx: Context) {
        val key = Dvla.key(ctx)
        if (key.isBlank()) return
        val g = GarageStore.load(ctx)
        var changed = false
        val now = System.currentTimeMillis()
        for (v in g.vehicles.filter { it.type.motorised }) {
            val reg = Dvla.clean(v.details.firstOrNull { it.label == "Registration" }?.value.orEmpty())
            if (reg.isEmpty()) continue
            val old = try { if (v.dvlaRecord.isBlank()) null else Dvla.Info(JSONObject(v.dvlaRecord)) } catch (_: Exception) { null }
            val gap = if (old != null && renewalSoon(old)) 20 * 3600_000L else 6 * DAY + 20 * 3600_000L
            if (now - v.dvlaCheckedMs < gap) continue
            val d = try { Dvla.lookup(key, reg) } catch (_: Exception) { continue }
            v.dvlaRecord = d.o.toString(); v.dvlaCheckedMs = now; changed = true
            val changes = DvlaReminders.changes(v, d)
            // Ask once for each new set of dates, not every day
            val sig = changes.joinToString("|") { "${it.title}=${Units.date(it.dueMs)}" }
            val prefs = ctx.getSharedPreferences("app", Context.MODE_PRIVATE)
            if (changes.isNotEmpty() && prefs.getString("dvlaAsked_${v.id}", "") != sig) {
                prefs.edit().putString("dvlaAsked_${v.id}", sig).apply()
                notify(ctx, v, changes)
            }
        }
        if (changed) GarageStore.save(ctx, g)
    }

    private fun notify(ctx: Context, v: Vehicle, changes: List<DvlaChange>) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (android.os.Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            android.app.NotificationChannel(CHANNEL, "DVLA checks", android.app.NotificationManager.IMPORTANCE_DEFAULT))
        val open = android.content.Intent(ctx, VehicleActivity::class.java)
            .putExtra(EXTRA_ASK, v.id)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = android.app.PendingIntent.getActivity(ctx, ("dvla" + v.id).hashCode(), open,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
        val b = if (android.os.Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(ctx, CHANNEL)
            else @Suppress("DEPRECATION") android.app.Notification.Builder(ctx)
        nm.notify(("dvla" + v.id).hashCode(), b.setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("New DVLA dates: ${v.name}")
            .setContentText(changes.joinToString("; ") { it.text } + ". Tap to update the reminders.")
            .setStyle(android.app.Notification.BigTextStyle().bigText(changes.joinToString("\n") { it.text } + "\nTap to update the reminders."))
            .setContentIntent(pi).setAutoCancel(true).build())
    }
}
