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
