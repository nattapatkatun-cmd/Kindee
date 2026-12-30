package kindee.core

/** One drink = one waterEvents document. Never a daily total: see WATCH.md. */
data class WaterEvent(val id: String, val date: String, val ml: Int, val at: Long, val src: String) {
    fun toDoc(): Map<String, Any> = mapOf("id" to id, "date" to date, "ml" to ml.toLong(), "at" to at, "src" to src)

    companion object {
        fun drink(ml: Int, now: Long, suffix: String, date: String = appDay(now).toString(), src: String = "watch") =
            WaterEvent("$now-$suffix", date, ml, now, src)

        /** Null for anything the web app would not count either. */
        fun fromDoc(d: Map<String, Any?>): WaterEvent? {
            val id = d["id"] as? String ?: return null
            val date = d["date"] as? String ?: return null
            val ml = (d["ml"] as? Number)?.toInt() ?: return null
            val at = (d["at"] as? Number)?.toLong() ?: return null
            if (ml !in 1..5000) return null
            return WaterEvent(id, date, ml, at, d["src"] as? String ?: "")
        }
    }
}

/** `before` is that date's total from settings/waterLog, from before drinks were stored singly. */
fun waterTotal(events: List<WaterEvent>, before: Int): Int = before + events.sumOf { it.ml }
