package dev.dataradar.radar

import org.xml.sax.InputSource
import java.io.StringReader
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory

/** 一条 EPG 节目。start/end 是 epoch 毫秒。 */
data class RadarEpgProgram(
    val channelId: String,
    val title: String,
    val startMs: Long,
    val endMs: Long,
)

/**
 * 插件内自带的 XMLTV 解析（分叉 1 甲：不引用运行环境 `parseXmltv`）。
 *
 * 对齐归档 / 原生口径：只取 `programme` 的 channel/start/stop 与第一个 title；
 * 解析失败返回空表，绝不抛给编排层。
 */
object RadarXmltv {

    fun parse(xml: String): Map<String, List<RadarEpgProgram>> {
        if (xml.isBlank()) return emptyMap()
        return runCatching {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
            val nodes = doc.getElementsByTagName("programme")
            val result = mutableMapOf<String, MutableList<RadarEpgProgram>>()
            for (i in 0 until nodes.length) {
                val element = nodes.item(i) as? org.w3c.dom.Element ?: continue
                val attrs = element.attributes ?: continue
                val channelId = attrs.getNamedItem("channel")?.nodeValue?.trim().orEmpty()
                val start = parseTime(attrs.getNamedItem("start")?.nodeValue)
                val stop = parseTime(attrs.getNamedItem("stop")?.nodeValue)
                if (channelId.isBlank() || start == null || stop == null || stop <= start) continue
                val title = runCatching {
                    element.getElementsByTagName("title").item(0)?.textContent?.trim()
                }.getOrNull().orEmpty().ifBlank { "未命名节目" }
                result.getOrPut(channelId) { mutableListOf() } +=
                    RadarEpgProgram(channelId, title, start, stop)
            }
            result.mapValues { (_, list) -> list.sortedBy { it.startMs } }
        }.getOrDefault(emptyMap())
    }

    /**
     * XMLTV 时间：`20261210193000 +0800`（时区可缺省，缺省按本地）。
     * 用 Calendar 而不是 java.time，minSdk 24 上不依赖 desugaring。
     */
    fun parseTime(raw: String?): Long? {
        val value = raw?.trim().orEmpty()
        if (value.length < 14) return null
        val digits = value.take(14)
        if (!digits.all { it.isDigit() }) return null
        val year = digits.substring(0, 4).toInt()
        val month = digits.substring(4, 6).toInt()
        val day = digits.substring(6, 8).toInt()
        val hour = digits.substring(8, 10).toInt()
        val minute = digits.substring(10, 12).toInt()
        val second = digits.substring(12, 14).toInt()
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..60) {
            return null
        }

        val zoneRaw = value.drop(14).trim()
        val zone = when {
            zoneRaw.isEmpty() -> TimeZone.getDefault()
            zoneRaw.length >= 5 && (zoneRaw[0] == '+' || zoneRaw[0] == '-') -> {
                val sign = if (zoneRaw[0] == '-') -1 else 1
                val hh = zoneRaw.substring(1, 3).toIntOrNull() ?: 0
                val mm = zoneRaw.substring(3, 5).toIntOrNull() ?: 0
                TimeZone.getTimeZone(String.format("GMT%s%02d:%02d", if (sign < 0) "-" else "+", hh, mm))
            }
            else -> TimeZone.getDefault()
        }

        val calendar: Calendar = GregorianCalendar(zone).apply {
            clear()
            set(year, month - 1, day, hour, minute, second)
        }
        return calendar.timeInMillis
    }

    /**
     * 命中计数：我们的频道在这份节目单里能对上几台。
     * 先按 tvgId 对，再按台名对（部分节目单 channel id 直接是台名）。
     */
    fun matchCount(guide: Map<String, List<RadarEpgProgram>>, ours: List<RadarChannel>): Int {
        if (guide.isEmpty()) return 0
        var n = 0
        for (ch in ours) {
            val hit = guide.containsKey(ch.tvgId) || guide.containsKey(ch.name)
            if (hit) n++
        }
        return n
    }
}
