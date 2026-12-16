package com.kantv.app.epg

import com.kantv.app.util.Hashing
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory

internal class XmlTvFeed(
    private val channels: List<XmlTvChannel>,
    private val programmesByFeedId: Map<String, List<XmlTvProgramme>>,
) {
    fun match(requested: List<EpgChannelRef>): Map<String, EpgChannelSchedule> {
        if (requested.isEmpty() || channels.isEmpty()) return emptyMap()
        val chooseChannel = EpgChannelMatcher.prepare(requested)
        val matchedIds = mutableSetOf<String>()
        val result = linkedMapOf<String, EpgChannelSchedule>()
        for (feedChannel in channels) {
            val rawProgrammes = programmesByFeedId[feedChannel.id]
            if (rawProgrammes.isNullOrEmpty()) continue
            val chosen = chooseChannel(feedChannel)?.takeIf { matchedIds.add(it.channelId) } ?: continue
            val items = rawProgrammes
                .distinctBy { it.startMs to it.endMs }
                .sortedBy { it.startMs }
                .map { item ->
                    EpgProgramme(
                        id = XmlTvParser.stableProgrammeId(chosen.channelId, item.startMs, item.endMs, item.title),
                        startAtMs = item.startMs,
                        endAtMs = item.endMs,
                        title = item.title,
                        subtitle = item.subtitle,
                        description = item.description,
                        categories = item.categories,
                        // XMLTV <url> is informational metadata, not a replay stream.
                        catchUpPlayback = null,
                    )
                }
            if (items.isNotEmpty()) {
                result[chosen.channelId] = EpgChannelSchedule(chosen, feedChannel.id, items)
            }
        }
        return result
    }
}

internal data class XmlTvProgramme(
    val startMs: Long,
    val endMs: Long,
    val title: String,
    val subtitle: String?,
    val description: String?,
    val categories: List<String>,
)

internal object XmlTvParser {
    fun parse(input: InputStream, requested: List<EpgChannelRef>): Map<String, EpgChannelSchedule> =
        parseFeed(input).match(requested)

    fun parseFeed(input: InputStream): XmlTvFeed {
        val buffered = if (input is BufferedInputStream) input else BufferedInputStream(input)
        buffered.mark(2)
        val gzip = buffered.read() == 0x1f && buffered.read() == 0x8b
        buffered.reset()
        val decoded = DoctypeRejectingInputStream(
            BoundedInputStream(if (gzip) GZIPInputStream(buffered) else buffered, MAX_EXPANDED_BYTES),
        )

        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = false
            isValidating = false
            setFeatureSafely(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeatureSafely("http://xml.org/sax/features/external-general-entities", false)
            setFeatureSafely("http://xml.org/sax/features/external-parameter-entities", false)
            setFeatureSafely("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            setFeatureSafely("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val handler = FeedHandler()
        factory.newSAXParser().parse(InputSource(decoded), handler)
        return handler.result()
    }

    private const val MAX_EXPANDED_BYTES = 64L * 1024 * 1024

    private fun SAXParserFactory.setFeatureSafely(name: String, value: Boolean) {
        runCatching { setFeature(name, value) }
    }

    private class FeedHandler : DefaultHandler() {
        private val channels = mutableListOf<XmlTvChannel>()
        private val programmesByFeedId = linkedMapOf<String, MutableList<XmlTvProgramme>>()
        private var channelId: String? = null
        private var channelNames = linkedSetOf<String>()
        private var programmeChannelId: String? = null
        private var programmeStartMs: Long? = null
        private var programmeEndMs: Long? = null
        private var title: String? = null
        private var subtitle: String? = null
        private var description: String? = null
        private val categories = mutableListOf<String>()
        private var captureProgrammeText = false
        private var textElement: String? = null
        private val text = StringBuilder()

        override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
            when (qName.lowercase(Locale.ROOT)) {
                "channel" -> {
                    channelId = attributes.getValue("id")?.trim()
                    channelNames = linkedSetOf()
                }
                "programme" -> {
                    val feedId = attributes.getValue("channel")?.trim()?.takeIf { it.isNotEmpty() }
                    programmeChannelId = feedId
                    captureProgrammeText = feedId != null
                    textElement = null
                    programmeStartMs = if (captureProgrammeText) parseXmlTvTime(attributes.getValue("start")) else null
                    programmeEndMs = if (captureProgrammeText) parseXmlTvTime(attributes.getValue("stop")) else null
                    title = null
                    subtitle = null
                    description = null
                    categories.clear()
                }
                "display-name" -> {
                    textElement = "display-name"
                    text.setLength(0)
                }
                "title", "sub-title", "desc", "category" -> if (captureProgrammeText) {
                    textElement = qName.lowercase(Locale.ROOT)
                    text.setLength(0)
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (textElement != null && text.length < MAX_TEXT_CHARS) {
                text.append(ch, start, minOf(length, MAX_TEXT_CHARS - text.length))
            }
        }

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
            InputSource(StringReader(""))

        override fun endElement(uri: String?, localName: String?, qName: String) {
            val value = text.toString().trim()
            when (qName.lowercase(Locale.ROOT)) {
                "display-name" -> if (channelId != null && value.isNotEmpty()) channelNames += value
                "channel" -> channelId?.let { id ->
                    channels += XmlTvChannel(id, channelNames.toSet())
                    channelId = null
                }
                "title" -> if (value.isNotEmpty() && title == null) title = value
                "sub-title" -> if (value.isNotEmpty() && subtitle == null) subtitle = value
                "desc" -> if (value.isNotEmpty() && description == null) description = value
                "category" -> if (value.isNotEmpty()) categories += value
                "programme" -> appendProgramme()
            }
            if (qName.equals(textElement, ignoreCase = true)) textElement = null
        }

        private fun appendProgramme() {
            val feedId = programmeChannelId ?: return
            val start = programmeStartMs ?: return
            val end = programmeEndMs ?: return
            val programmeTitle = title?.takeIf { it.isNotBlank() } ?: return
            if (end <= start) return
            programmesByFeedId.getOrPut(feedId) { mutableListOf() } += XmlTvProgramme(
                startMs = start,
                endMs = end,
                title = programmeTitle,
                subtitle = subtitle,
                description = description,
                categories = categories.distinct(),
            )
        }

        fun result(): XmlTvFeed = XmlTvFeed(channels, programmesByFeedId)
    }

    private const val MAX_TEXT_CHARS = 32 * 1024

    /**
     * [setFeatureSafely] swallows a parser that rejects `disallow-doctype-decl`.
     * Android's SAX factory does not implement that feature, and internal entity
     * expansion never calls [Handler.resolveEntity], so a DOCTYPE that gets
     * through can still expand. XMLTV has no DTD; reject the declaration itself
     * while the bytes are read.
     *
     * UTF-16 and UTF-32 store each ASCII character as a NUL-padded code unit.
     * A scan that only looks at contiguous UTF-8 bytes misses `<!DOCTYPE` in
     * those encodings, and the JDK feature that still rejects them is absent
     * on device. NUL bytes are ignored by the matcher and are not part of a
     * UTF-8 XMLTV document.
     */
    private class DoctypeRejectingInputStream(
        private val delegate: InputStream,
    ) : InputStream() {
        private var matched = 0

        override fun read(): Int {
            val value = delegate.read()
            if (value >= 0) observe(value)
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = delegate.read(buffer, offset, length)
            if (count > 0) {
                for (index in offset until offset + count) observe(buffer[index].toInt() and 0xFF)
            }
            return count
        }

        override fun close() = delegate.close()

        private fun observe(value: Int) {
            if (value == 0) return
            if (matched == 0) {
                if (value == '<'.code) matched = 1
                return
            }
            if (matched == 1) {
                matched = when (value) {
                    '!'.code -> 2
                    '<'.code -> 1
                    else -> 0
                }
                return
            }
            val expected = DOCTYPE[matched - 2]
            val folded = if (value in 'A'.code..'Z'.code) value + 32 else value
            if (folded == expected.code) {
                matched++
                if (matched == 2 + DOCTYPE.length) throw IOException("XMLTV doctype is not allowed")
                return
            }
            matched = if (value == '<'.code) 1 else 0
        }
    }

    private const val DOCTYPE = "doctype"

    private class BoundedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {
        private var total = 0L

        override fun read(): Int {
            val value = delegate.read()
            if (value >= 0) account(1)
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = delegate.read(buffer, offset, length)
            if (count > 0) account(count)
            return count
        }

        override fun close() = delegate.close()

        private fun account(count: Int) {
            total += count
            if (total > maxBytes) throw IOException("expanded XMLTV exceeds limit")
        }
    }

    private val dateFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("GMT+08:00")
        }
    }

    private val timestampPattern = Regex(
        """^(\d{14})(?:\s*([+-]\d{2}:?\d{2}|Z|UTC))?$""",
        RegexOption.IGNORE_CASE,
    )

    private fun parseXmlTvTime(value: String?): Long? {
        val match = timestampPattern.matchEntire(value?.trim() ?: return null) ?: return null
        val datePart = match.groupValues[1]
        val zonePart = when (val zone = match.groupValues[2].uppercase(Locale.ROOT)) {
            "" -> "+0800"
            "Z", "UTC" -> "+0000"
            else -> zone.replace(":", "")
        }
        return dateFormat.get()!!.parse("$datePart $zonePart", ParsePosition(0))?.time
    }

    internal fun stableProgrammeId(channelId: String, startMs: Long, endMs: Long, title: String): String =
        "epg_" + Hashing.sha256Hex("$channelId\u001F$startMs\u001F$endMs\u001F$title".toByteArray(Charsets.UTF_8)).take(24)
}
