package com.sleepysoong.logent.google

import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.Instant
import java.util.Base64
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Google API 요청에 쓰는 순수 인코딩·검증 함수들이에요.
 *
 * 네트워크·Android 프레임워크와 분리되어 있어 JVM 테스트에서 그대로 검증할 수 있어요.
 */
internal object GoogleMime {
    private const val HEX = "0123456789ABCDEF"
    private const val MAX_HEADER_LENGTH = 998
    private const val ENCODED_WORD_BYTES = 45

    private val RFC3339 = Regex(
        """^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})$""",
    )
    private val DATE_ONLY = Regex("""^\d{4}-\d{2}-\d{2}$""")
    private val MIME_TYPE = Regex("""^[A-Za-z0-9!#&^_.+-]+/[A-Za-z0-9!#&^_.+-]+$""")

    private val BASE64_ENCODER: Base64.Encoder = Base64.getEncoder()
    private val BASE64_URL_ENCODER: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val BASE64_URL_DECODER: Base64.Decoder = Base64.getUrlDecoder()
    private val BASE64_MIME_ENCODER: Base64.Encoder =
        Base64.getMimeEncoder(76, byteArrayOf('\r'.code.toByte(), '\n'.code.toByte()))

    private val TEXT_APPLICATION_MIMES: Set<String> = hashSetOf(
        "application/json",
        "application/xml",
        "application/xhtml+xml",
        "application/javascript",
        "application/x-javascript",
        "application/x-ndjson",
        "application/yaml",
        "application/x-yaml",
        "application/toml",
        "application/sql",
        "application/graphql",
        "application/csv",
    )

    private val UNRESERVED_ASCII = BooleanArray(128).apply {
        for (c in 'A'..'Z') this[c.code] = true
        for (c in 'a'..'z') this[c.code] = true
        for (c in '0'..'9') this[c.code] = true
        this['-'.code] = true
        this['_'.code] = true
        this['.'.code] = true
        this['~'.code] = true
    }

    /** 헤더에 그대로 넣어도 되는 단순 MIME 타입인지 확인해요. */
    fun isValidMimeType(value: String): Boolean = MIME_TYPE.matches(value.trim())

    /** Drive·Gmail에서 텍스트로 다룰 수 있는 MIME인지 판단해요. */
    fun isTextMime(mimeType: String): Boolean {
        val mime = mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (mime.startsWith("text/")) return true
        if (mime.endsWith("+json") || mime.endsWith("+xml")) return true
        return mime in TEXT_APPLICATION_MIMES
    }

    /** RFC 3986 형식으로 쿼리·폼 값을 인코딩해요. 공백은 `%20`이에요. */
    fun percentEncode(value: String): String {
        var firstEncoded = -1
        for (i in value.indices) {
            if (!isUnreservedAscii(value[i])) {
                firstEncoded = i
                break
            }
        }
        if (firstEncoded < 0) return value
        return buildString(value.length + 16) {
            append(value, 0, firstEncoded)
            appendPercentEncoded(this, value, firstEncoded)
        }
    }

    /** `application/x-www-form-urlencoded` 본문을 만들어요. */
    fun formBody(vararg pairs: Pair<String, String>): String {
        if (pairs.isEmpty()) return ""
        val estimated = pairs.sumOf { it.first.length + it.second.length + 2 }
        return buildString(estimated) {
            pairs.forEachIndexed { index, (key, value) ->
                if (index > 0) append('&')
                appendPercentEncoded(this, key)
                append('=')
                appendPercentEncoded(this, value)
            }
        }
    }

    /** 문자열을 바이트 배열로 복사하지 않고 UTF-8 바이트 수가 [maxBytes]를 넘는지 확인해요. */
    fun exceedsUtf8Bytes(value: String, maxBytes: Int): Boolean {
        if (value.length > maxBytes) return true
        if (value.length <= maxBytes / 3) return false
        var bytes = 0
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            val charBytes = when {
                ch.code < 0x80 -> 1
                ch.code < 0x800 -> 2
                ch.isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate() -> {
                    i += 1
                    4
                }
                ch.isSurrogate() -> 1
                else -> 3
            }
            bytes += charBytes
            if (bytes > maxBytes) return true
            i += 1
        }
        return false
    }

    /** 줄바꿈을 공백으로 바꾸며 최대 [maxChars]자까지만 [target]에 이어 붙여요. */
    fun appendSingleLine(target: StringBuilder, text: String, maxChars: Int) {
        val end = minOf(text.length, maxChars)
        for (i in 0 until end) {
            val ch = text[i]
            target.append(if (ch == '\n' || ch == '\r') ' ' else ch)
        }
    }

    fun base64UrlEncode(text: String): String = base64UrlEncode(text.toByteArray(Charsets.UTF_8))

    fun base64UrlEncode(bytes: ByteArray): String = BASE64_URL_ENCODER.encodeToString(bytes)

    fun base64UrlDecode(text: String): ByteArray {
        var hasWhitespace = false
        for (i in text.indices) {
            if (text[i].isWhitespace()) {
                hasWhitespace = true
                break
            }
        }
        val cleaned = if (!hasWhitespace) {
            text
        } else {
            buildString(text.length) {
                for (i in text.indices) {
                    val ch = text[i]
                    if (!ch.isWhitespace()) append(ch)
                }
            }
        }
        return BASE64_URL_DECODER.decode(cleaned)
    }

    fun base64UrlDecodeToString(text: String): String =
        String(base64UrlDecode(text), Charsets.UTF_8)

    /** Drive 쿼리 문법에서 작은따옴표와 역슬래시를 이스케이프해요. */
    fun escapeDriveQueryValue(value: String): String {
        var firstSpecial = -1
        for (i in value.indices) {
            val ch = value[i]
            if (ch == '\\' || ch == '\'') {
                firstSpecial = i
                break
            }
        }
        if (firstSpecial < 0) return value
        return buildString(value.length + 4) {
            append(value, 0, firstSpecial)
            for (i in firstSpecial until value.length) {
                when (val ch = value[i]) {
                    '\\' -> append("\\\\")
                    '\'' -> append("\\'")
                    else -> append(ch)
                }
            }
        }
    }

    /**
     * Drive `uploadType=multipart` 본문을 만들어요.
     *
     * 호스트 HTTP가 PATCH를 허용하지 않으므로 파일 생성은 multipart POST 한 번으로 끝내요.
     */
    fun buildDriveMultipart(
        boundary: String,
        metadataJson: String,
        content: String,
        mimeType: String,
    ): String {
        require(boundary.isNotBlank() && boundary.none { it == '\r' || it == '\n' || it == '"' }) {
            "multipart 경계 값이 올바르지 않아요."
        }
        require(isValidMimeType(mimeType)) { "multipart 본문 MIME 타입이 올바르지 않아요." }
        return buildString(metadataJson.length + content.length + boundary.length * 3 + mimeType.length + 96) {
            append("--").append(boundary).append("\r\n")
            append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
            append(metadataJson).append("\r\n")
            append("--").append(boundary).append("\r\n")
            append("Content-Type: ").append(mimeType).append("\r\n\r\n")
            append(content).append("\r\n")
            append("--").append(boundary).append("--")
        }
    }

    /** 사용자가 준 검색어를 Drive `fullText` 쿼리로 감싸요. */
    fun driveSearchQuery(term: String): String =
        "fullText contains '${escapeDriveQueryValue(term)}'"

    /** RFC 3339 날짜·시간을 Instant로 파싱해요. 형식이 틀리면 null이에요. */
    fun rfc3339Instant(value: String): Instant? {
        val trimmed = value.trim()
        if (!RFC3339.matches(trimmed)) return null
        return runCatching { OffsetDateTime.parse(trimmed).toInstant() }.getOrNull()
    }

    fun isValidRfc3339(value: String): Boolean = rfc3339Instant(value) != null

    /** Photos API 날짜 필터에 쓰는 `yyyy-MM-dd`를 구성 요소로 나눠요. */
    fun photoDate(value: String): JsonObject? {
        val trimmed = value.trim()
        if (!DATE_ONLY.matches(trimmed)) return null
        val date = runCatching { LocalDate.parse(trimmed) }.getOrNull() ?: return null
        return buildJsonObject {
            put("year", date.year)
            put("month", date.monthValue)
            put("day", date.dayOfMonth)
        }
    }

    /** 캘린더 일정 생성 본문을 만들어요. 시간대는 기기 기본 시간대를 그대로 써요. */
    fun calendarEventBody(
        summary: String,
        start: String,
        end: String,
        timeZone: String,
        description: String? = null,
        location: String? = null,
    ): JsonObject = buildJsonObject {
        put("summary", summary)
        putJsonObject("start") {
            put("dateTime", start)
            put("timeZone", timeZone)
        }
        putJsonObject("end") {
            put("dateTime", end)
            put("timeZone", timeZone)
        }
        if (!description.isNullOrBlank()) put("description", description)
        if (!location.isNullOrBlank()) put("location", location)
    }

    /**
     * RFC 2822 MIME 본문을 만들어요. 본문은 UTF-8 base64로 인코딩해요.
     * 헤더에 줄바꿈을 넣으려는 입력은 거부해요.
     */
    fun buildMimeMessage(to: String, subject: String, body: String): String {
        val toHeader = formatAddressHeader(to)
        val subjectHeader = encodeHeaderValue(subject)
        val encodedBody = BASE64_MIME_ENCODER.encodeToString(body.toByteArray(Charsets.UTF_8))
        return buildString(toHeader.length + subjectHeader.length + encodedBody.length + 140) {
            append("To: ").append(toHeader).append("\r\n")
            append("Subject: ").append(subjectHeader).append("\r\n")
            append("MIME-Version: 1.0\r\n")
            append("Content-Type: text/plain; charset=UTF-8\r\n")
            append("Content-Transfer-Encoding: base64\r\n")
            append("\r\n")
            append(encodedBody)
            append("\r\n")
        }
    }

    /** Gmail `messages.send`·`drafts.create`에 넣는 base64url `raw` 값을 만들어요. */
    fun buildGmailRaw(to: String, subject: String, body: String): String =
        base64UrlEncode(buildMimeMessage(to, subject, body))

    /** 비ASCII 제목을 RFC 2047 encoded-word로 바꿔요. */
    fun encodeHeaderValue(value: String): String {
        val sanitized = sanitizeHeader(value, "제목")
        if (sanitized.all { it.code in 32..126 }) return sanitized
        val chunks = splitUtf8(sanitized, ENCODED_WORD_BYTES)
        return chunks.joinToString(" ") { chunk ->
            "=?UTF-8?B?${BASE64_ENCODER.encodeToString(chunk.toByteArray(Charsets.UTF_8))}?="
        }
    }

    /**
     * Gmail payload에서 text/plain을 우선하고, 없으면 text/html을 디코드해요.
     * [maxChars]를 넘으면 잘라내고 `truncated`를 표시해요.
     */
    fun decodeGmailBody(payload: JsonObject, maxChars: Int = 20_000): DecodedBody {
        val limit = maxChars.coerceAtLeast(0)
        val plain = StringBuilder()
        var hasPlainContent = false
        var plainTruncated = false
        // text/plain이 있으면 text/html은 디코드하지 않도록 원시 데이터 참조만 미뤄 둬요.
        var htmlParts: MutableList<String>? = null

        fun walk(part: JsonObject) {
            if (hasPlainContent && plainTruncated) return
            val mime = part.str("mimeType").orEmpty()
            val isPlain = mime.startsWith("text/plain", ignoreCase = true)
            val isHtml = !isPlain && mime.startsWith("text/html", ignoreCase = true)
            if (isPlain || (isHtml && !hasPlainContent)) {
                val body = part.obj("body")
                val isAttachment = !part.str("filename").isNullOrBlank() || body?.str("attachmentId") != null
                val data = if (!isAttachment) body?.str("data") else null
                if (!data.isNullOrBlank()) {
                    if (isPlain) {
                        val decoded = runCatching { base64UrlDecodeToString(data) }.getOrNull()
                        if (!decoded.isNullOrEmpty()) {
                            if (!hasPlainContent && decoded.isNotBlank()) hasPlainContent = true
                            val remaining = limit - plain.length
                            if (decoded.length > remaining) {
                                if (remaining > 0) plain.append(decoded, 0, remaining)
                                plainTruncated = true
                            } else {
                                plain.append(decoded)
                            }
                        }
                    } else {
                        val list = htmlParts ?: ArrayList<String>(2).also { htmlParts = it }
                        list.add(data)
                    }
                }
            }
            if (hasPlainContent && plainTruncated) return
            val parts = part.arr("parts") ?: return
            for (i in parts.indices) {
                val child = parts[i] as? JsonObject ?: continue
                walk(child)
                if (hasPlainContent && plainTruncated) return
            }
        }

        walk(payload)
        if (hasPlainContent) {
            return DecodedBody(
                text = plain.toString(),
                isHtml = false,
                truncated = plainTruncated,
            )
        }
        val pendingHtml = htmlParts
        if (!pendingHtml.isNullOrEmpty()) {
            val html = StringBuilder()
            var hasHtmlContent = false
            var htmlTruncated = false
            for (i in pendingHtml.indices) {
                if (hasHtmlContent && htmlTruncated) break
                val decoded = runCatching { base64UrlDecodeToString(pendingHtml[i]) }.getOrNull()
                if (!decoded.isNullOrEmpty()) {
                    if (!hasHtmlContent && decoded.isNotBlank()) hasHtmlContent = true
                    val remaining = limit - html.length
                    if (decoded.length > remaining) {
                        if (remaining > 0) html.append(decoded, 0, remaining)
                        htmlTruncated = true
                    } else {
                        html.append(decoded)
                    }
                }
            }
            if (hasHtmlContent) {
                return DecodedBody(
                    text = html.toString(),
                    isHtml = true,
                    truncated = htmlTruncated,
                )
            }
        }
        return DecodedBody(
            text = plain.toString(),
            isHtml = false,
            truncated = plainTruncated,
        )
    }

    /** 메일 payload에서 첨부파일 이름을 모아요. */
    fun collectAttachmentNames(payload: JsonObject): List<String> {
        val names = LinkedHashSet<String>()
        fun walk(part: JsonObject) {
            part.str("filename")?.takeIf { it.isNotBlank() }?.let { names.add(it) }
            val parts = part.arr("parts") ?: return
            for (i in parts.indices) {
                val child = parts[i] as? JsonObject ?: continue
                walk(child)
            }
        }
        walk(payload)
        return if (names.isEmpty()) emptyList() else names.toList()
    }

    private fun isUnreservedAscii(ch: Char): Boolean {
        val code = ch.code
        return code < 128 && UNRESERVED_ASCII[code]
    }

    private fun appendPercentEncoded(target: StringBuilder, value: String, startIndex: Int = 0) {
        var i = startIndex
        while (i < value.length) {
            val ch = value[i]
            val code = ch.code
            when {
                code < 0x80 -> {
                    if (UNRESERVED_ASCII[code]) {
                        target.append(ch)
                    } else {
                        appendPercentByte(target, code)
                    }
                }
                code < 0x800 -> {
                    appendPercentByte(target, 0xC0 or (code shr 6))
                    appendPercentByte(target, 0x80 or (code and 0x3F))
                }
                ch.isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate() -> {
                    val cp = Character.toCodePoint(ch, value[i + 1])
                    i += 1
                    appendPercentByte(target, 0xF0 or (cp shr 18))
                    appendPercentByte(target, 0x80 or ((cp shr 12) and 0x3F))
                    appendPercentByte(target, 0x80 or ((cp shr 6) and 0x3F))
                    appendPercentByte(target, 0x80 or (cp and 0x3F))
                }
                ch.isSurrogate() -> {
                    appendPercentByte(target, 0x3F)
                }
                else -> {
                    appendPercentByte(target, 0xE0 or (code shr 12))
                    appendPercentByte(target, 0x80 or ((code shr 6) and 0x3F))
                    appendPercentByte(target, 0x80 or (code and 0x3F))
                }
            }
            i += 1
        }
    }

    private fun appendPercentByte(target: StringBuilder, byteValue: Int) {
        target.append('%')
            .append(HEX[(byteValue shr 4) and 0x0F])
            .append(HEX[byteValue and 0x0F])
    }

    private fun formatAddressHeader(value: String): String {
        val sanitized = sanitizeHeader(value, "받는사람")
        require(sanitized.isNotEmpty()) { "받는사람을 입력해 주세요." }
        val open = sanitized.lastIndexOf('<')
        val close = sanitized.lastIndexOf('>')
        if (open >= 0 && close > open) {
            val display = sanitized.substring(0, open).trim().removeSurrounding("\"")
            val address = sanitized.substring(open + 1, close).trim()
            validateAddress(address)
            if (display.isEmpty()) return address
            val encodedDisplay = if (display.all { it.code in 32..126 }) {
                "\"${display.replace("\\", "\\\\").replace("\"", "\\\"")}\""
            } else {
                encodeHeaderValue(display)
            }
            return "$encodedDisplay <$address>"
        }
        validateAddress(sanitized)
        return sanitized
    }

    private fun validateAddress(address: String) {
        val valid = address.length in 3..320 &&
            address.count { it == '@' } == 1 &&
            address.none { it.isWhitespace() || it == '<' || it == '>' }
        require(valid) { "받는사람 이메일 주소가 올바르지 않아요." }
    }

    private fun sanitizeHeader(value: String, field: String): String {
        require(value.none { it == '\r' || it == '\n' }) { "${field} 헤더에 줄바꿈을 넣을 수 없어요." }
        val trimmed = value.trim()
        require(trimmed.length <= MAX_HEADER_LENGTH) { "${field} 헤더가 너무 길어요." }
        return trimmed
    }

    private fun splitUtf8(value: String, maxBytes: Int): List<String> {
        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        var currentBytes = 0
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            val charCount: Int
            val charBytes: Int
            when {
                ch.code < 0x80 -> {
                    charCount = 1
                    charBytes = 1
                }
                ch.code < 0x800 -> {
                    charCount = 1
                    charBytes = 2
                }
                ch.isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate() -> {
                    charCount = 2
                    charBytes = 4
                }
                ch.isSurrogate() -> {
                    charCount = 1
                    charBytes = 1
                }
                else -> {
                    charCount = 1
                    charBytes = 3
                }
            }
            if (currentBytes + charBytes > maxBytes && current.isNotEmpty()) {
                chunks += current.toString()
                current.setLength(0)
                currentBytes = 0
            }
            current.append(value, i, i + charCount)
            currentBytes += charBytes
            i += charCount
        }
        if (current.isNotEmpty()) chunks += current.toString()
        return chunks
    }
}

internal data class DecodedBody(
    val text: String,
    val isHtml: Boolean,
    val truncated: Boolean,
)

/** 응답 JSON에서 문자열을 안전하게 읽어요. */
internal fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
