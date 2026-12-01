package com.codeplant.portal.wechat

enum class CallChannel {
    CELLULAR,
    WECHAT_VOICE,
    WECHAT_VIDEO,
    WECHAT_UNSPECIFIED,
    ASK_USER,
}

sealed interface ParsedWeChatCommand {
    data class SendText(val target: String, val message: String) : ParsedWeChatCommand
    data class Call(val target: String, val channel: CallChannel) : ParsedWeChatCommand
    data class DisabledFeature(val feature: String, val reason: String) : ParsedWeChatCommand
}

/**
 * Strict WeChat command parser (C11).
 *
 * Rules:
 * - Only parses unambiguous, well-formed commands; natural/ambiguous phrasings return null
 *   so the LLM handles intent extraction (still gated by WeChatEngine confirmation!).
 * - Send requires an explicit colon (':' or '：') separating recipient and message body.
 *   "给张三发微信说晚上见" -> null (handed to LLM, never splits as "说晚上见").
 * - Strips optional "微信好友"/"好友"/"联系人" prefix cleanly so "给微信好友张三发消息：好" -> target="张三".
 * - "给张三打电话" without "微信"/"语音"/"视频" or phone number -> [CallChannel.ASK_USER].
 * - Broadcast ("群发") and Voice-send ("发语音") return [ParsedWeChatCommand.DisabledFeature].
 */
object WeChatCommand {

    private val broadcastRegex = Regex("^(?:请)?(?:帮我)?(?:微信)?群发(?:给)?\\s*.+$")
    private val voiceSendRegex = Regex("^(?:请)?(?:帮我)?(?:用.{1,6})?.*?(?:给|向)\\s*.+?\\s*发(?:送)?(?:一条)?(?:微信)?语音.*$")

    private val sendRegex = Regex(
        "^(?:请)?(?:帮我)?(?:用|通过)?(?:微信)?(?:给|向)\\s*(?:(?:我的)?(?:微信)?(?:好友|联系人|群聊|群))?\\s*[「\"']?(.+?)[」\"']?\\s*发(?:送)?(?:一条)?(?:微信)?(?:消息|信息)?\\s*[：:]\\s*(.+)$",
    )

    private val callRegex = Regex(
        "^(?:请)?(?:帮我)?(?:用)?(微信)?(?:给|向)\\s*(?:(?:我的)?(?:微信)?(?:好友|联系人))?\\s*[「\"']?(.+?)[」\"']?\\s*打(?:个|一个)?(微信)?(视频|语音)?(?:电话|通话)?$",
    )

    private val directDialRegex = Regex("^(?:请)?(?:帮我)?(?:拨打|打)(?:蜂窝|系统)?(?:电话)?\\s*(\\+?\\d[\\d\\-\\s]{5,18})$")

    fun parse(rawInput: String): ParsedWeChatCommand? {
        val input = rawInput.trim()
        if (input.isEmpty()) return null

        // C02: Explicitly disabled features (Broadcast & Voice Send)
        if (broadcastRegex.matches(input)) {
            return ParsedWeChatCommand.DisabledFeature(
                feature = "微信群发",
                reason = "为防止发错人与账号风控，当前版本已停用批量群发功能，请逐条发送。",
            )
        }
        if (voiceSendRegex.matches(input)) {
            return ParsedWeChatCommand.DisabledFeature(
                feature = "微信发语音",
                reason = "为保证沟通准确与安全，当前版本已停用语音/变声自动发送功能，请改用文字发送。",
            )
        }

        // Direct phone number dial
        directDialRegex.find(input)?.let { m ->
            val digits = m.groupValues[1].replace(Regex("[^\\d+]"), "")
            if (digits.length in 3..16) {
                return ParsedWeChatCommand.Call(digits, CallChannel.CELLULAR)
            }
        }

        // Strict colon-separated send
        sendRegex.find(input)?.let { m ->
            val target = m.groupValues[1].trim()
            val body = m.groupValues[2].trim()
            if (target.isNotEmpty() && body.isNotEmpty()) {
                return ParsedWeChatCommand.SendText(target, body)
            }
        }

        // Call command (distinguishes WeChat voice/video, cellular number, and unspecified ASK_USER)
        callRegex.find(input)?.let { m ->
            val wxPrefix = m.groupValues[1]
            val rawTarget = m.groupValues[2].trim()
            val wxMid = m.groupValues[3]
            val mediaKind = m.groupValues[4]
            if (rawTarget.isEmpty()) return null

            val isWeChatExplicit = wxPrefix.isNotEmpty() || wxMid.isNotEmpty()
            val digits = rawTarget.replace(Regex("[^\\d+]"), "")
            val isPhoneNumber = digits.length in 7..15 && rawTarget.all { it.isDigit() || it in "+- " }

            val channel = when {
                isPhoneNumber && !isWeChatExplicit && mediaKind.isEmpty() -> CallChannel.CELLULAR
                mediaKind == "视频" -> CallChannel.WECHAT_VIDEO
                mediaKind == "语音" -> CallChannel.WECHAT_VOICE
                isWeChatExplicit -> CallChannel.WECHAT_UNSPECIFIED
                else -> CallChannel.ASK_USER
            }
            return ParsedWeChatCommand.Call(if (channel == CallChannel.CELLULAR) digits else rawTarget, channel)
        }

        return null
    }
}
