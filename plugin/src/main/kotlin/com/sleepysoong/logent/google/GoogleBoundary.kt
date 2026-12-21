package com.sleepysoong.logent.google

/**
 * Drive 파일·Gmail 본문처럼 신뢰할 수 없는 텍스트가 프롬프트 경계 태그를 조기 종료하지 못하게 해요.
 *
 * 코어 `UntrustedBoundary`와 같은 규칙으로 대소문자·공백·속성·줄바꿈·미종결 태그까지
 * 경계 태그 모양만 골라 글자로 무력화하고, 일반 텍스트·HTML 본문은 그대로 보존해요.
 */
internal object GoogleBoundary {
    private const val NAMES =
        "untrusted_drive_text|untrusted_email_body|untrusted_tool|untrusted_web|untrusted_skill|" +
            "session_state|available_skills|persistent_memory|self_harness"

    private val TAG = Regex("<\\s*/?\\s*(?:$NAMES)\\b[^<>]{0,4000}>", RegexOption.IGNORE_CASE)
    private val TAG_START = Regex("<\\s*/?\\s*(?:$NAMES)\\b", RegexOption.IGNORE_CASE)

    fun escape(text: String): String {
        if ('<' !in text || !mayContainBoundaryTag(text)) return text
        val whole = TAG.replace(text) { match -> neutralize(match.value) }
        if ('<' !in whole) return whole
        return TAG_START.replace(whole) { match -> "&lt;" + match.value.substring(1) }
    }

    private fun mayContainBoundaryTag(text: String): Boolean =
        text.indexOf("untrusted_", ignoreCase = true) >= 0 ||
            text.indexOf("session_state", ignoreCase = true) >= 0 ||
            text.indexOf("available_skills", ignoreCase = true) >= 0 ||
            text.indexOf("persistent_memory", ignoreCase = true) >= 0 ||
            text.indexOf("self_harness", ignoreCase = true) >= 0

    private fun neutralize(tag: String): String = tag
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}
