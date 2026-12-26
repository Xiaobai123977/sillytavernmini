package com.stmini.core.engine.macro

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Date/time formatting, Moment.js pattern support, relative humanization (`timeDiff`, `idle_duration`),
 * and UTC offset resolution backed by an injectable [Clock].
 */
internal object MacroTime {
    private val TIME_LT_FORMAT = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
    private val TIME_LTS_FORMAT = DateTimeFormatter.ofPattern("h:mm:ss a", Locale.US)
    private val DATE_LL_FORMAT = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US)
    private val WEEKDAY_FORMAT = DateTimeFormatter.ofPattern("EEEE", Locale.US)
    private val ISO_TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    private val ISO_DATE_FORMAT = DateTimeFormatter.ISO_LOCAL_DATE
    private val UTC_OFFSET_REGEX = Regex("""^UTC([+-])(\d{1,2})(?::?(\d{2}))?$""", RegexOption.IGNORE_CASE)

    private val PARSE_DATE_TIME_FORMATTERS: List<DateTimeFormatter> = listOf(
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US),
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US),
        DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss", Locale.US),
        DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm", Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMMM d, yyyy h:mm:ss a").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMMM d, yyyy h:mm a").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMM d, yyyy h:mm a").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MM/dd/yyyy h:mm a").toFormatter(Locale.US),
        DateTimeFormatter.ofPattern("MM/dd/yyyy HH:mm:ss", Locale.US),
        DateTimeFormatter.ofPattern("MM/dd/yyyy HH:mm", Locale.US),
    )

    private val PARSE_DATE_FORMATTERS: List<DateTimeFormatter> = listOf(
        DateTimeFormatter.ISO_LOCAL_DATE,
        DateTimeFormatter.ofPattern("yyyy/MM/dd", Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMMM d, yyyy").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMM d, yyyy").toFormatter(Locale.US),
        DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US),
    )

    private val PARSE_TIME_FORMATTERS: List<DateTimeFormatter> = listOf(
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("h:mm:ss a").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("h:mm a").toFormatter(Locale.US),
        DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US),
        DateTimeFormatter.ofPattern("HH:mm", Locale.US),
    )

    fun formatTime(clock: Clock, utcOffsetSpec: String? = null): String {
        val now = clock.instant()
        val zoned = if (!utcOffsetSpec.isNullOrBlank()) {
            val offset = parseUtcOffset(utcOffsetSpec.trim())
            if (offset != null) now.atOffset(offset).toZonedDateTime() else now.atZone(clock.zone)
        } else {
            now.atZone(clock.zone)
        }
        return TIME_LT_FORMAT.format(zoned)
    }

    fun formatDate(clock: Clock): String = DATE_LL_FORMAT.format(clock.instant().atZone(clock.zone))

    fun formatWeekday(clock: Clock): String = WEEKDAY_FORMAT.format(clock.instant().atZone(clock.zone))

    fun formatIsoTime(clock: Clock): String = ISO_TIME_FORMAT.format(clock.instant().atZone(clock.zone))

    fun formatIsoDate(clock: Clock): String = ISO_DATE_FORMAT.format(clock.instant().atZone(clock.zone))

    /**
     * Formats current clock instant using Moment.js format tokens (`YYYY`, `MM`, `DD`, `HH`, `mm`, `ss`, `LT`, `LLLL`, etc.).
     */
    fun formatMoment(clock: Clock, pattern: String): String {
        val zdt = clock.instant().atZone(clock.zone)
        return formatMomentZoned(zdt, pattern)
    }

    private fun formatMomentZoned(zdt: ZonedDateTime, pattern: String): String {
        val out = StringBuilder(pattern.length + 16)
        var i = 0
        while (i < pattern.length) {
            if (pattern[i] == '[') {
                val close = pattern.indexOf(']', i + 1)
                if (close > i) {
                    out.append(pattern, i + 1, close)
                    i = close + 1
                    continue
                }
            }
            val matched = matchMomentToken(pattern, i)
            if (matched != null) {
                out.append(renderMomentToken(zdt, matched))
                i += matched.length
            } else {
                out.append(pattern[i])
                i++
            }
        }
        return out.toString()
    }

    private fun matchMomentToken(pattern: String, index: Int): String? {
        for (token in MOMENT_TOKENS) {
            if (pattern.startsWith(token, index)) return token
        }
        return null
    }

    private fun renderMomentToken(zdt: ZonedDateTime, token: String): String = when (token) {
        "LLLL" -> "${WEEKDAY_FORMAT.format(zdt)}, ${DATE_LL_FORMAT.format(zdt)} ${TIME_LT_FORMAT.format(zdt)}"
        "LLL" -> "${DATE_LL_FORMAT.format(zdt)} ${TIME_LT_FORMAT.format(zdt)}"
        "LL" -> DATE_LL_FORMAT.format(zdt)
        "L" -> "%02d/%02d/%04d".format(Locale.US, zdt.monthValue, zdt.dayOfMonth, zdt.year)
        "LTS" -> TIME_LTS_FORMAT.format(zdt)
        "LT" -> TIME_LT_FORMAT.format(zdt)
        "YYYY" -> "%04d".format(Locale.US, zdt.year)
        "YY" -> "%02d".format(Locale.US, zdt.year % 100)
        "MMMM" -> zdt.month.getDisplayName(TextStyle.FULL, Locale.US)
        "MMM" -> zdt.month.getDisplayName(TextStyle.SHORT, Locale.US)
        "MM" -> "%02d".format(Locale.US, zdt.monthValue)
        "M" -> zdt.monthValue.toString()
        "Do" -> ordinal(zdt.dayOfMonth)
        "DD" -> "%02d".format(Locale.US, zdt.dayOfMonth)
        "D" -> zdt.dayOfMonth.toString()
        "dddd" -> zdt.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.US)
        "ddd" -> zdt.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.US)
        "dd" -> zdt.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.US).take(2)
        "d" -> (zdt.dayOfWeek.value % 7).toString()
        "HH" -> "%02d".format(Locale.US, zdt.hour)
        "H" -> zdt.hour.toString()
        "hh" -> "%02d".format(Locale.US, hour12(zdt.hour))
        "h" -> hour12(zdt.hour).toString()
        "mm" -> "%02d".format(Locale.US, zdt.minute)
        "m" -> zdt.minute.toString()
        "ss" -> "%02d".format(Locale.US, zdt.second)
        "s" -> zdt.second.toString()
        "SSS" -> "%03d".format(Locale.US, zdt.nano / 1_000_000)
        "A" -> if (zdt.hour < 12) "AM" else "PM"
        "a" -> if (zdt.hour < 12) "am" else "pm"
        "ZZ" -> formatOffset(zdt.offset, colon = false)
        "Z" -> formatOffset(zdt.offset, colon = true)
        "X" -> zdt.toEpochSecond().toString()
        "x" -> zdt.toInstant().toEpochMilli().toString()
        else -> token
    }

    private fun hour12(hour24: Int): Int {
        val h = hour24 % 12
        return if (h == 0) 12 else h
    }

    private fun ordinal(day: Int): String {
        val suffix = when {
            day % 100 in 11..13 -> "th"
            day % 10 == 1 -> "st"
            day % 10 == 2 -> "nd"
            day % 10 == 3 -> "rd"
            else -> "th"
        }
        return "$day$suffix"
    }

    private fun formatOffset(offset: ZoneOffset, colon: Boolean): String {
        val totalSeconds = offset.totalSeconds
        val sign = if (totalSeconds >= 0) "+" else "-"
        val absSeconds = abs(totalSeconds)
        val hours = absSeconds / 3600
        val minutes = (absSeconds % 3600) / 60
        return if (colon) "%s%02d:%02d".format(Locale.US, sign, hours, minutes)
        else "%s%02d%02d".format(Locale.US, sign, hours, minutes)
    }

    fun parseUtcOffset(spec: String): ZoneOffset? {
        val match = UTC_OFFSET_REGEX.matchEntire(spec.trim()) ?: return null
        val sign = if (match.groupValues[1] == "-") -1 else 1
        val hours = match.groupValues[2].toIntOrNull() ?: return null
        val minutes = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
        val totalSeconds = sign * (hours * 3600 + minutes * 60)
        if (totalSeconds < -18 * 3600 || totalSeconds > 18 * 3600) return null
        return ZoneOffset.ofTotalSeconds(totalSeconds)
    }

    fun idleDuration(messages: List<MacroMessage>, clock: Clock): String {
        if (messages.isEmpty()) return "just now"
        var lastUserBeforeLatest: MacroMessage? = null
        var takeNext = false
        for (i in messages.lastIndex downTo 0) {
            val message = messages[i]
            if (message.isSystem) continue
            if (message.isUser && takeNext) {
                lastUserBeforeLatest = message
                break
            }
            takeNext = true
        }
        val timestampMs = lastUserBeforeLatest?.sendDateEpochMs ?: return "just now"
        val duration = Duration.between(Instant.ofEpochMilli(timestampMs), clock.instant())
        return humanizeDuration(duration, withSuffix = false)
    }

    fun timeDiff(left: String, right: String, clock: Clock): String {
        val leftInstant = parseTimestamp(left.trim(), clock) ?: return ""
        val rightInstant = parseTimestamp(right.trim(), clock) ?: return ""
        // Matches SillyTavern: moment.duration(moment(left).diff(moment(right))).humanize(true)
        val duration = Duration.between(rightInstant, leftInstant)
        return humanizeDuration(duration, withSuffix = true)
    }

    fun parseTimestamp(raw: String, clock: Clock): Instant? {
        if (raw.isEmpty()) return null
        val numeric = raw.toLongOrNull()
        if (numeric != null) {
            return if (abs(numeric) >= 100_000_000_000L) Instant.ofEpochMilli(numeric)
            else Instant.ofEpochSecond(numeric)
        }
        runCatching { return Instant.parse(raw) }
        runCatching { return OffsetDateTime.parse(raw).toInstant() }
        runCatching { return ZonedDateTime.parse(raw).toInstant() }
        runCatching { return LocalDateTime.parse(raw).atZone(clock.zone).toInstant() }

        for (formatter in PARSE_DATE_TIME_FORMATTERS) {
            runCatching { return LocalDateTime.parse(raw, formatter).atZone(clock.zone).toInstant() }
        }
        for (formatter in PARSE_DATE_FORMATTERS) {
            runCatching { return LocalDate.parse(raw, formatter).atStartOfDay(clock.zone).toInstant() }
        }
        val today = clock.instant().atZone(clock.zone).toLocalDate()
        for (formatter in PARSE_TIME_FORMATTERS) {
            runCatching { return LocalTime.parse(raw, formatter).atDate(today).atZone(clock.zone).toInstant() }
        }
        return null
    }

    /**
     * Moment.js-compatible relative duration humanization.
     */
    fun humanizeDuration(duration: Duration, withSuffix: Boolean): String {
        val millis = duration.toMillis()
        val isPast = millis < 0
        val seconds = abs(millis) / 1000.0
        val minutes = seconds / 60.0
        val hours = minutes / 60.0
        val days = hours / 24.0
        val months = days / 30.0
        val years = days / 365.0

        val base = when {
            seconds < 45 -> "a few seconds"
            seconds < 90 -> "a minute"
            minutes < 45 -> "${minutes.roundToLong()} minutes"
            minutes < 90 -> "an hour"
            hours < 22 -> "${hours.roundToLong()} hours"
            hours < 36 -> "a day"
            days < 26 -> "${days.roundToLong()} days"
            days < 46 -> "a month"
            days < 320 -> "${months.roundToLong()} months"
            days < 548 -> "a year"
            else -> "${years.roundToLong()} years"
        }

        if (!withSuffix) return base
        return if (isPast) "$base ago" else "in $base"
    }

    private val MOMENT_TOKENS = listOf(
        "LLLL", "LLL", "LTS", "YYYY", "MMMM", "dddd",
        "SSS", "MMM", "ddd", "LL", "LT", "YY", "MM", "Do", "DD", "dd", "HH", "hh", "mm", "ss", "ZZ",
        "L", "M", "D", "d", "H", "h", "m", "s", "A", "a", "Z", "X", "x",
    )
}
