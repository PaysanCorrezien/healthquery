package app.healthquery.sync

data class SyncFrequency(
    val minutes: Int,
    val label: String,
    val description: String,
)

object SyncFrequencies {
    val options = listOf(
        SyncFrequency(60, "Every hour", "Best for near-live updates"),
        SyncFrequency(6 * 60, "Every 6 hours", "Four background syncs per day"),
        SyncFrequency(12 * 60, "Every 12 hours", "Twice per day"),
        SyncFrequency(24 * 60, "Once a day", "A balanced default for most people"),
        SyncFrequency(3 * 24 * 60, "Every 3 days", "Lower battery and network use"),
        SyncFrequency(7 * 24 * 60, "Once a week", "The lightest automatic schedule"),
    )

    val default = options.first()

    fun optionFor(minutes: Int): SyncFrequency? = options.firstOrNull { it.minutes == minutes }

    fun normalizedMinutes(minutes: Int): Int = optionFor(minutes)?.minutes ?: default.minutes

    fun labelFor(minutes: Int): String = optionFor(minutes)?.label ?: default.label
}
