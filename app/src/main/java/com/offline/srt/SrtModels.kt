package com.offline.srt

import java.util.Locale

data class SrtSegment(val id: Int, val startMs: Long, val endMs: Long, val text: String)

data class WhisperModelInfo(
    val id: String, val displayName: String, val fileName: String,
    val sizeLabel: String, val description: String, val downloadUrl: String
)

object SrtFormatter {
    fun formatSrtTime(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        return String.format(
            Locale.US, "%02d:%02d:%02d,%03d",
            safe / 3_600_000, (safe % 3_600_000) / 60_000, (safe % 60_000) / 1000, safe % 1000
        )
    }

    fun formatVttTime(ms: Long): String = formatSrtTime(ms).replace(',', '.')

    fun parseSrtTime(input: String): Long? = try {
        val parts = input.trim().replace('.', ',').split(":", ",")
        if (parts.size != 4) null
        else parts[0].toLong() * 3_600_000 + parts[1].toLong() * 60_000 + parts[2].toLong() * 1000 + parts[3].toLong()
    } catch (_: Exception) { null }

    fun parseSrt(raw: String): List<SrtSegment> {
        val blocks = raw.replace("\r\n", "\n").trim().split(Regex("\n\\s*\n"))
        val out = mutableListOf<SrtSegment>()
        var idx = 1
        for (block in blocks) {
            val lines = block.lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
            val timeIdx = lines.indexOfFirst { it.contains("-->") }
            if (timeIdx < 0) continue
            val tp = lines[timeIdx].split("-->")
            if (tp.size < 2) continue
            val start = parseSrtTime(tp[0]) ?: continue
            val end = parseSrtTime(tp[1].trim().split(" ")[0]) ?: continue
            val text = lines.drop(timeIdx + 1).joinToString("\n").trim()
            if (text.isNotEmpty()) out.add(SrtSegment(idx++, start, end, text))
        }
        return out
    }

    fun toSrt(segments: List<SrtSegment>): String = buildString {
        segments.forEachIndexed { index, seg ->
            append(index + 1).append('\n')
            append(formatSrtTime(seg.startMs)).append(" --> ").append(formatSrtTime(seg.endMs)).append('\n')
            append(seg.text.trim()).append("\n\n")
        }
    }

    fun toVtt(segments: List<SrtSegment>): String = buildString {
        append("WEBVTT\n\n")
        segments.forEach { seg ->
            append(formatVttTime(seg.startMs)).append(" --> ").append(formatVttTime(seg.endMs)).append('\n')
            append(seg.text.trim()).append("\n\n")
        }
    }

    fun toTxt(segments: List<SrtSegment>): String = segments.joinToString("\n") { it.text.trim() }
}
