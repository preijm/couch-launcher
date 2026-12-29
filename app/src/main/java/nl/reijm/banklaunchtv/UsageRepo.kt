package nl.reijm.banklaunchtv

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import java.util.Locale

/** Watch time for one app (all its packages together), in milliseconds. */
class AppStats(
    val week: Long,
    val month: Long,
    val year: Long,
    /** This week Monday..Sunday; days still to come are -1. */
    val weekDays: LongArray,
    /** Last week from Monday up to this same day and time; -1 when the TV has no full record of it. */
    val lastWeekSoFar: Long = -1L,
)

/**
 * One week or month: time per app (all apps, by package), or null when the TV has no complete
 * record of it. [total] and [perDay] count the apps in the home list.
 */
class PeriodAverage(val start: Long, val end: Long, val apps: Map<String, Long>?, val days: Int, listed: Set<String>) {
    val total: Long = apps?.filterKeys { it in listed }?.values?.sum() ?: 0L
    val perDay: Long? = apps?.let { total / days.coerceAtLeast(1) }
}

/** History for the analysis screen, for the apps in the list together. */
class History(
    /** The last 8 weeks, oldest first; the last one is this week so far. */
    val weeks: List<PeriodAverage>,
    /** The last 12 months, oldest first; the last one is this month so far. */
    val months: List<PeriodAverage>,
)

/**
 * Reads how long apps were in front, from Android's usage records.
 *
 * Per-day totals are worked out from the usage events (exact, but Android only keeps those for
 * a limited time), and finished days are saved here so week/month/year stay complete later on.
 * For periods that started before this app was tracking, Android's own month/year totals are
 * used when they are larger. Android's "yearly" record doesn't follow the calendar (on this TV
 * it runs from 2 November), so for the year we take the part of each record that falls in it.
 *
 * Needs the usage-access permission, granted once with:
 *   adb shell appops set nl.reijm.banklaunchtv GET_USAGE_STATS allow
 */
class UsageRepo(private val ctx: Context) {

    private val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    private val prefs = ctx.getSharedPreferences("usage_days", Context.MODE_PRIVATE)

    fun hasPermission(): Boolean {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * The numbers from the last load, so the home screen can show them the moment it opens and
     * refresh them after. Null when they're older than [FRESH] (they'd jump a moment later) or missing.
     */
    fun snapshot(): Map<String, AppStats>? = runCatching {
        val j = JSONObject(prefs.getString(SNAPSHOT, null) ?: return null)
        val now = System.currentTimeMillis()
        if (now - j.optLong("at") !in 0..FRESH) return null
        val apps = j.getJSONObject("apps")
        apps.keys().asSequence().associateWith { name ->
            val a = apps.getJSONObject(name)
            val d = a.getJSONArray("days")
            AppStats(a.getLong("w"), a.getLong("m"), a.getLong("y"), LongArray(7) { d.getLong(it) }, a.getLong("l"))
        }
    }.getOrNull()

    private fun saveSnapshot(stats: Map<String, AppStats>, today: Long) {
        val apps = JSONObject()
        stats.forEach { (name, s) ->
            apps.put(name, JSONObject().put("w", s.week).put("m", s.month).put("y", s.year)
                .put("l", s.lastWeekSoFar).put("days", org.json.JSONArray(s.weekDays.toList())))
        }
        val j = JSONObject().put("at", System.currentTimeMillis()).put("week", weekStartOf(today)).put("month", monthStartOf(today)).put("apps", apps)
        prefs.edit().putString(SNAPSHOT, j.toString()).apply()
    }

    private fun weekStartOf(today: Long) = cal(today).apply { set(Calendar.DAY_OF_WEEK, Calendar.MONDAY) }
        .let { if (it.timeInMillis > today) it.apply { add(Calendar.DAY_OF_MONTH, -7) } else it }.timeInMillis
    private fun monthStartOf(today: Long) = cal(today).apply { set(Calendar.DAY_OF_MONTH, 1) }.timeInMillis

    fun load(specs: List<AppSpec>): Map<String, AppStats> {
        // Saved days from an older (wrong) way of counting are thrown away and recounted.
        val now = System.currentTimeMillis()
        val today = dayStart(now)
        if (prefs.getInt("format", 1) != FORMAT) recount(today, now)

        val weekStart = weekStartOf(today)
        val monthStart = monthStartOf(today)
        val yearStart = cal(today).apply { set(Calendar.DAY_OF_YEAR, 1) }.timeInMillis

        // Every day we need per-day totals for: this month and this week.
        val from = minOf(monthStart, weekStart)
        val perDay = LinkedHashMap<Long, Map<String, Long>>()
        var d = from
        while (d <= today) {
            perDay[d] = dayTotals(d, now)
            d = addDays(d, 1)
        }
        val tDays = System.currentTimeMillis()
        // Earlier days of this year only exist in what we saved before.
        val saved = savedDays()
        val savedYear = saved.filter { (day, _) -> day in yearStart until from }
        // From the first day we counted ourselves on, our own count is exact. Android's own
        // records are only needed for the part before that, and asking for them is slow.
        val countedFrom = saved.filterValues { it.isNotEmpty() }.keys.minOrNull()
        fun exactSince(t: Long) = countedFrom != null && countedFrom <= t
        // Android's yearly record runs 2 Nov to 2 Nov, spread evenly: it would only blur an exact year.
        val yearExact = exactSince(yearStart)
        val monthExact = exactSince(from)

        val monthly = if (monthExact) emptyMap() else systemTotals(UsageStatsManager.INTERVAL_MONTHLY, monthStart, now)
        val yearly = if (yearExact) emptyMap() else overlapTotals(UsageStatsManager.INTERVAL_YEARLY, yearStart, now)
        val weekly = if (monthExact) emptyMap() else systemTotals(UsageStatsManager.INTERVAL_WEEKLY, weekStart, now)
        val tSystem = System.currentTimeMillis()

        // Last week up to this moment: its Monday until yesterday-a-week-ago whole, then the same
        // weekday until the same time. Null when any of those days has no record.
        val lastWeekStart = addDays(weekStart, -7)
        val sameDay = addDays(today, -7)
        val sameMoment = cal(now).apply { add(Calendar.DAY_OF_MONTH, -7) }.timeInMillis
        val lastWeek: List<Map<String, Long>>? = run {
            val days = mutableListOf<Map<String, Long>>()
            var x = lastWeekStart
            while (x < sameDay) {
                days += dayTotals(x, now).takeIf { it.isNotEmpty() } ?: return@run null
                x = addDays(x, 1)
            }
            days += lastWeekPartDay(sameDay, sameMoment) ?: return@run null
            days
        }
        val tEnd = System.currentTimeMillis()
        android.util.Log.i("BankLaunch", "Counted in ${tEnd - now} ms: days ${tDays - now}, Android's records ${tSystem - tDays}" +
            (if (monthExact && yearExact) " (not needed)" else "") + ", last week ${tEnd - tSystem}")

        val result = specs.associate { spec ->
            fun sum(m: Map<String, Long>?) = spec.packages.sumOf { m?.get(it) ?: 0L }
            val week = perDay.filterKeys { it >= weekStart }.values.sumOf { sum(it) }
            val month = perDay.filterKeys { it >= monthStart }.values.sumOf { sum(it) }
            val year = perDay.filterKeys { it >= yearStart }.values.sumOf { sum(it) } + savedYear.values.sumOf { sum(it) }
            val weekDays = LongArray(7) { i ->
                val day = addDays(weekStart, i)
                if (day > today) -1L else sum(perDay[day])
            }
            spec.name to AppStats(
                week = maxOf(week, sum(weekly)),
                month = maxOf(month, sum(monthly)),
                year = if (yearExact) maxOf(year, month) else maxOf(year, sum(yearly), month),
                weekDays = weekDays,
                lastWeekSoFar = lastWeek?.sumOf { sum(it) } ?: -1L,
            )
        }
        saveSnapshot(result, today)
        return result
    }

    private var partDay: Pair<Long, Map<String, Long>?>? = null
    private var partDayAt = 0L

    /**
     * Last week's same day up to this time of day. Counted again at most every few minutes:
     * a few minutes more or less doesn't change the comparison, and reading a day's events is slow.
     */
    private fun lastWeekPartDay(day: Long, until: Long): Map<String, Long>? {
        val cached = partDay
        if (cached != null && cached.first == day && until - partDayAt in 0..5 * 60_000L) return cached.second
        return fromEvents(day, until).also { partDay = day to it; partDayAt = until }
    }

    /**
     * Average per day for recent weeks and months. Uses our saved days where we have them and
     * Android's weekly/monthly records otherwise (those don't line up with calendar weeks, so
     * that part is an estimate). Android keeps weekly records for about a month.
     */
    fun history(specs: List<AppSpec>): History {
        val pkgs = specs.flatMap { it.packages }.toSet()
        val now = System.currentTimeMillis()
        val today = dayStart(now)
        val thisWeek = cal(today).apply { set(Calendar.DAY_OF_WEEK, Calendar.MONDAY) }
            .let { if (it.timeInMillis > today) it.apply { add(Calendar.DAY_OF_MONTH, -7) } else it }.timeInMillis
        val thisMonth = cal(today).apply { set(Calendar.DAY_OF_MONTH, 1) }.timeInMillis

        /**
         * Time per app for [start, end). Only when the records cover the whole period; finished
         * periods are saved here for good, because Android throws its own records away after a while.
         */
        fun period(key: String, start: Long, end: Long, interval: Int): PeriodAverage {
            val stop = minOf(end, now)
            val finished = end <= today
            if (finished) prefs.getString(key, null)?.let { saved ->
                val apps = decode(saved)
                val days = apps["#days"]?.toInt() ?: 1
                return PeriodAverage(start, end, apps - "#days", days, pkgs)
            }
            val fromDays = HashMap<String, Long>()
            var days = 0
            var daysWithData = 0
            var d = start
            while (d < stop) {
                val all = dayTotals(d, now)
                if (all.isNotEmpty()) daysWithData++
                all.forEach { (p, ms) -> fromDays[p] = (fromDays[p] ?: 0L) + ms }
                days++
                d = addDays(d, 1)
            }
            days = days.coerceAtLeast(1)
            // Android's records must reach back to the start of the period; a record that only
            // covers its last days would make the whole period look far too quiet.
            val recordsFrom = usm.queryUsageStats(interval, start, stop)
                ?.filter { it.lastTimeStamp > start }?.minOfOrNull { it.firstTimeStamp }
            val covered = stop == now || daysWithData >= days - 1 ||
                (recordsFrom != null && recordsFrom <= addDays(start, 1))
            if (!covered) return PeriodAverage(start, end, null, days, pkgs)
            val estimate = overlapTotals(interval, start, stop)
            fun listed(m: Map<String, Long>) = m.filterKeys { it in pkgs }.values.sum()
            // Every day counted exactly: use that. Otherwise the larger of days and Android's records.
            val apps = if (daysWithData == days || listed(fromDays) >= listed(estimate)) fromDays else estimate
            if (finished) prefs.edit().putString(key, encode(apps + ("#days" to days.toLong()))).apply()
            return PeriodAverage(start, end, apps, days, pkgs)
        }

        val weeks = (7 downTo 0).map { back ->
            val start = addDays(thisWeek, -7 * back)
            period("w:" + dateKey(start), start, addDays(start, 7), UsageStatsManager.INTERVAL_WEEKLY)
        }
        val months = (11 downTo 0).map { back ->
            val start = cal(thisMonth).apply { add(Calendar.MONTH, -back) }.timeInMillis
            val end = cal(start).apply { add(Calendar.MONTH, 1) }.timeInMillis
            period("m:" + dateKey(start), start, end, UsageStatsManager.INTERVAL_MONTHLY)
        }
        return History(weeks, months)
    }

    /** Debug: Android's raw yearly and monthly records, per app (adb ... --ez buckets true). */
    fun rawBuckets(): List<String> {
        val f = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val out = mutableListOf<String>()
        for ((name, interval) in listOf("year" to UsageStatsManager.INTERVAL_YEARLY, "month" to UsageStatsManager.INTERVAL_MONTHLY)) {
            usm.queryUsageStats(interval, 0, System.currentTimeMillis()).orEmpty()
                .groupBy { it.firstTimeStamp }.toSortedMap().forEach { (first, list) ->
                    val last = list.maxOf { it.lastTimeStamp }
                    val top = list.filter { it.totalTimeInForeground > 3_600_000L }.sortedByDescending { it.totalTimeInForeground }
                        .joinToString(" ") { "${it.packageName}=${it.totalTimeInForeground / 3_600_000L}h" }
                    out += "$name ${f.format(first)}..${f.format(last)} $top"
                }
        }
        return out
    }

    /** Every app's time this year, most watched first (for finding apps missing from the list). */
    fun topApps(): List<Pair<String, Long>> {
        val now = System.currentTimeMillis()
        val yearStart = cal(dayStart(now)).apply { set(Calendar.DAY_OF_YEAR, 1) }.timeInMillis
        return overlapTotals(UsageStatsManager.INTERVAL_YEARLY, yearStart, now)
            .toList().sortedByDescending { it.second }
    }

    // ------------------------------------------------------------------ per day

    /** Foreground time per package for the day starting at [start]. Finished days are cached. */
    private fun dayTotals(start: Long, now: Long): Map<String, Long> {
        val key = "d:" + dateKey(start)
        val isToday = start == dayStart(now)
        if (!isToday) prefs.getString(key, null)?.let { return decode(it) }

        val end = if (isToday) now else addDays(start, 1)
        val computed = fromEvents(start, end) ?: run {
            // Older than Android keeps events for: remember that there's nothing, so we don't ask again.
            if (now - start > 21 * 24 * HOUR) prefs.edit().putString(key, "").apply()
            return emptyMap()
        }
        if (!isToday) prefs.edit().putString(key, encode(computed)).apply()
        return computed
    }

    /**
     * Null when Android has no events at all for that range (too old): don't cache zeros then.
     *
     * An app counts as in front while any of its screens (activities) is resumed. Apps like
     * YouTube run more than one screen, so a single screen pausing doesn't stop the clock.
     */
    private fun fromEvents(start: Long, end: Long): Map<String, Long>? {
        val events = usm.queryEvents(start, end) ?: return null
        val e = UsageEvents.Event()
        val resumed = HashMap<String, HashSet<String>>()   // package -> its resumed screens
        val since = HashMap<String, Long>()                 // package -> in front since
        val seen = HashSet<String>()                        // "pkg/class" seen today
        val total = HashMap<String, Long>()
        var any = false
        var screenOn = true        // until told otherwise, the screen was on at the start
        var screenOnSince = start
        var anyResumed = false     // something came on screen since the screen went on
        var offAt = 0L             // when the screen went off with nothing resumed before it

        fun stop(pkg: String, at: Long) {
            val from = since.remove(pkg) ?: return
            if (at > from) total[pkg] = (total[pkg] ?: 0L) + (at - from)
        }

        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            any = true
            val pkg = e.packageName ?: continue
            val screen = pkg + "/" + (e.className ?: "")
            when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    anyResumed = true
                    seen += screen
                    val set = resumed.getOrPut(pkg) { HashSet() }
                    if (set.isEmpty() && pkg !in since) since[pkg] = e.timeStamp
                    set += screen
                }
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> {
                    // Paused without a resume today: it was already open. Count it from when the screen
                    // went on, but only if nothing else came on screen in between; otherwise it was
                    // just sitting in the background (Sony's TV app does that).
                    if (screen !in seen) {
                        seen += screen
                        // TV switched off while watching past midnight: the screen goes off just before
                        // the app says it paused, so count it up to the moment the screen went off.
                        if (e.eventType == UsageEvents.Event.ACTIVITY_PAUSED && !screenOn && e.timeStamp - offAt < 60_000L) {
                            total[pkg] = (total[pkg] ?: 0L) + (offAt - screenOnSince)
                        }
                        if (e.eventType == UsageEvents.Event.ACTIVITY_PAUSED && pkg !in since && screenOn && !anyResumed) {
                            since[pkg] = screenOnSince
                        }
                    }
                    val set = resumed[pkg]
                    set?.remove(screen)
                    if (set.isNullOrEmpty()) stop(pkg, e.timeStamp)
                }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE, UsageEvents.Event.DEVICE_SHUTDOWN -> {
                    since.keys.toList().forEach { stop(it, e.timeStamp) }
                    resumed.clear()
                    if (screenOn) offAt = if (anyResumed) 0L else e.timeStamp
                    screenOn = false
                }
                UsageEvents.Event.SCREEN_INTERACTIVE, UsageEvents.Event.DEVICE_STARTUP -> {
                    screenOn = true
                    screenOnSince = e.timeStamp
                    anyResumed = false
                }
            }
        }
        since.keys.toList().forEach { stop(it, end) }
        return if (any) total else null
    }

    /** Android's own bucket totals, only from buckets that started inside the period. */
    private fun systemTotals(interval: Int, periodStart: Long, now: Long): Map<String, Long> {
        val out = HashMap<String, Long>()
        usm.queryUsageStats(interval, periodStart, now)
            ?.filter { it.firstTimeStamp >= periodStart - 6 * HOUR }
            ?.forEach { out[it.packageName] = (out[it.packageName] ?: 0L) + it.totalTimeInForeground }
        return out
    }

    /**
     * Android's bucket totals, counting each bucket for the share of its time span that falls
     * inside [periodStart, now]. Assumes watching was spread evenly over the bucket: an estimate.
     */
    private fun overlapTotals(interval: Int, periodStart: Long, now: Long): Map<String, Long> {
        // [now] is the end of the period (usually the current time).
        val out = HashMap<String, Long>()
        usm.queryUsageStats(interval, periodStart, now)?.forEach { u ->
            val span = u.lastTimeStamp - u.firstTimeStamp
            if (span <= 0 || u.totalTimeInForeground <= 0) return@forEach
            val inside = minOf(u.lastTimeStamp, now) - maxOf(u.firstTimeStamp, periodStart)
            if (inside <= 0) return@forEach
            val part = (u.totalTimeInForeground * (inside.toDouble() / span)).toLong()
            out[u.packageName] = (out[u.packageName] ?: 0L) + part
        }
        return out
    }

    /**
     * After a change in how we count: recount the days the TV still has all events of, and clean up.
     * A day is only replaced when the TV can really count it again; older days are kept as they are,
     * because Android no longer has them and they'd be lost for good.
     *
     * Format 5 also repairs days, weeks and months that were saved under another date (the date
     * formatter was shared by two threads, which mixed up their dates).
     */
    private fun recount(today: Long, now: Long) {
        val edit = prefs.edit()
        val days = HashMap(savedDays())

        // Not finished yet, or an impossible date: would be taken for real once that day is over.
        prefs.all.keys.filter { it.startsWith("d:") }.forEach { k ->
            val day = keyDay(k)
            if (day == null || day >= today || cal(day).get(Calendar.YEAR) < 2020) { edit.remove(k); days.remove(day) }
        }

        val firstEvent = firstEventSince(addDays(today, -14), now)
        for (back in 14 downTo 1) {
            val day = addDays(today, -back)
            val whole = firstEvent != null && firstEvent <= day
            if (!whole && !days[day].isNullOrEmpty()) continue
            val fresh = fromEvents(day, addDays(day, 1)) ?: continue
            if (!whole && fresh.isEmpty()) continue
            edit.putString("d:" + dateKey(day), encode(fresh))
            days[day] = fresh
        }

        val firstCounted = days.filterValues { it.isNotEmpty() }.keys.minOrNull()
        prefs.all.forEach { (k, v) ->
            if (v !is String || !(k.startsWith("w:") || k.startsWith("m:"))) return@forEach
            val start = keyDay(k)
            if (start == null) { edit.remove(k); return@forEach }
            val week = k.startsWith("w:")
            val c = cal(start)
            val realStart = if (week) c.get(Calendar.DAY_OF_WEEK) == Calendar.MONDAY else c.get(Calendar.DAY_OF_MONTH) == 1
            val end = if (week) addDays(start, 7) else c.apply { add(Calendar.MONTH, 1) }.timeInMillis
            val drop = !realStart || end > today ||
                // This app in a period from before it existed: another period's numbers.
                (firstCounted != null && end <= firstCounted && ctx.packageName in decode(v)) ||
                // Every day counted: add it up again from the days, that's exact.
                generateSequence(start) { addDays(it, 1) }.takeWhile { it < end }.all { !days[it].isNullOrEmpty() }
            if (drop) edit.remove(k)
        }
        edit.putInt("format", FORMAT).apply()
    }

    /** When the oldest event Android still has since [from] happened. */
    private fun firstEventSince(from: Long, now: Long): Long? {
        val events = usm.queryEvents(from, now) ?: return null
        val e = UsageEvents.Event()
        return if (events.getNextEvent(e)) e.timeStamp else null
    }

    private fun savedDays(): Map<Long, Map<String, Long>> =
        prefs.all.mapNotNull { (k, v) ->
            if (!k.startsWith("d:") || v !is String) return@mapNotNull null
            val day = keyDay(k) ?: return@mapNotNull null
            day to decode(v)
        }.toMap()

    // ------------------------------------------------------------------ helpers

    // java.time, not SimpleDateFormat: counting and the history run at the same time on two threads,
    // and a shared SimpleDateFormat then gives wrong dates.
    private fun dateKey(t: Long): String = Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).toLocalDate().toString()
    private fun keyDay(key: String): Long? = runCatching {
        LocalDate.parse(key.substring(2)).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrNull()

    private fun encode(m: Map<String, Long>) = m.entries.joinToString(";") { "${it.key}=${it.value}" }
    private fun decode(s: String): Map<String, Long> = s.split(';').mapNotNull {
        val i = it.indexOf('='); if (i <= 0) null else it.substring(0, i) to (it.substring(i + 1).toLongOrNull() ?: 0L)
    }.toMap()

    private fun cal(t: Long) = Calendar.getInstance().apply { timeInMillis = t; firstDayOfWeek = Calendar.MONDAY }
    private fun dayStart(t: Long) = cal(t).apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    private fun addDays(t: Long, n: Int) = cal(t).apply { add(Calendar.DAY_OF_MONTH, n) }.timeInMillis

    companion object {
        private const val HOUR = 3_600_000L
        private const val SNAPSHOT = "snapshot"
        /** Numbers older than this are out of date: hide them until new ones are counted. */
        const val FRESH = 60_000L
        /** Raise when the way days are counted changes, so saved days are recounted. */
        private const val FORMAT = 5

        /** "6h 10m", "0h 50m"; from 10 hours on, whole hours only: 43h 35m shows as "44h". */
        fun format(ms: Long): String {
            val totalMin = ms / 60_000
            if (totalMin >= 10 * 60) return "${(totalMin + 30) / 60}h"
            return "${totalMin / 60}h ${(totalMin % 60).toString().padStart(2, '0')}m"
        }
    }
}
