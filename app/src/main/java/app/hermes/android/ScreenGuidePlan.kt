package app.hermes.android

import java.text.Normalizer
import java.time.DateTimeException
import java.time.LocalDate
import java.util.Locale

internal const val MAX_PROTECTED_PAGE_LABEL_LENGTH = 120

/** NFKC-normalizes, maps Unicode dashes/line-separators to ASCII, and strips invisible FORMAT chars while preserving case. */
internal fun String.normalizeGuideLabelPreserveCase(): String =
    Normalizer
        .normalize(this, Normalizer.Form.NFKC)
        .filterNot { Character.getType(it) == Character.FORMAT.toInt() }
        .map { ch ->
            when (ch) {
                '\u2010', '\u2011', '\u2012', '\u2013', '\u2014', '\u2015', '\u2212' -> '-'
                '\u2028', '\u2029' -> ' '
                else -> ch
            }
        }.joinToString("")

/** NFKC-normalizes, strips Unicode FORMAT characters, and lowercases using [Locale.ROOT] for policy matching. */
internal fun String.normalizeGuideLabel(): String = normalizeGuideLabelPreserveCase().lowercase(Locale.ROOT)

private val knownSecretPrefix =
    Regex("""(?:sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{16}|AIza[0-9A-Za-z_-]{20,})""")

private val cardCandidateRegex = Regex("""(?<!\d)(?:\d[ -]?){12,18}\d(?!\d)""")

internal fun containsLuhnCardNumber(text: String): Boolean {
    for (match in cardCandidateRegex.findAll(text)) {
        val raw = match.value
        val digits = raw.filter(Char::isDigit)
        if (digits.length !in 13..19 || digits.all { it == digits[0] }) continue
        // Skip unbroken 13-digit Unix millisecond timestamps (e.g. 1766671234567).
        if (digits.length == 13 && raw.length == 13 && digits.startsWith('1')) continue
        var sum = 0
        var doubleIt = false
        for (i in digits.length - 1 downTo 0) {
            var d = digits[i] - '0'
            if (doubleIt) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            doubleIt = !doubleIt
        }
        if (sum % 10 == 0) return true
    }
    return false
}

private val sensitiveInputLabel =
    Regex(
        """(?i)密碼|驗證碼|校驗碼|動態碼|支付碼|交易密碼|助記詞|私鑰|密鑰|簡訊碼|安全碼|一次性代碼|雙重認證|銀行卡|銀行帳號|信用卡|""" +
            """身份證|身分證|證件號|護照|""" +
            """密码|口令|验证码|校验码|动态码|支付码|交易密码|助记词|私钥|密钥|短信码|安全码|一次性代码|双重认证|银行卡|银行账号|信用卡|""" +
            """身份证|证件号|护照|""" +
            """password|passcode|\bsecret\b|\bpin\b|\botp\b|\bapi.?key\b|\bprivate.?key\b|\bsecret.?key\b|""" +
            """verification.?code|security.?code|one.?time.?(?:code|pin|password)|\b[2m]fa\b|\bcvv\b|\bcvc\b|""" +
            """recovery.?phrase|seed.?phrase|card.?number|iban|passport|bank.?account|routing.?number|social.?security|\bssn\b""",
    )

private val sensitiveToggleLabel =
    Regex(
        """(?i)自动续费|自動續費|免密|生物识别|生物識別|指纹|指紋|人脸|人臉|面容|后台定位|後台定位|锁屏执行|鎖屏執行|""" +
            """usb\s*调试|usb\s*調試|开发者选项|開發者選項|未知来源|未知來源|\bvpn\b|无障碍|無障礙|诊断|診斷|""" +
            """auto.?renew|passwordless|biometric|fingerprint|face\s*id|usb\s*debugging|background\s+location|diagnostics?|""" +
            """accessibility|developer\s+options|unknown\s+sources""",
    )

private val handOver =
    Regex(
        """(?i)付款|支付|轉帳|转账|轉賬|汇款|匯款|下單|下单|購買|购买|買單|买单|結帳|结账|结帐|结算|結算|儲值|充值|紅包|红包|""" +
            """(?:提[\s\-_/:·•,.]*交|送[\s\-_/:·•,.]*出|递[\s\-_/:·•,.]*交|遞[\s\-_/:·•,.]*交)""" +
            """[\s\-_/:·•,.]*(?:(?:我的|你的|您的|此|本|该|該|当前|當前|这笔|這筆|该笔|該筆|全部)[\s\-_/:·•,.]*)?""" +
            """(?:订|訂)[\s\-_/:·•,.]*(?:单|單)|""" +
            """(?<![a-z0-9])(?:re-?)?(?:place|submit)[\s\-_/:·•,.]+""" +
            """(?:(?:an?|the|my|your|our|this|that|all|new)[\s\-_/:·•,.]+)?orders?\b|""" +
            """捐贈|捐赠|捐款|訂閱|订阅|刪除|删除|清空|移除|移出|註銷|注销|銷戶|销户|卸載|卸载|安裝|安装|格式化|重置|""" +
            """恢復出廠|恢复出厂|關機|关机|重啟|重启|覆蓋|覆盖|綁定|绑定|解綁|解绑|提現|提现|""" +
            """授權|授权|允許|允许|批准|配對|配对|撥打|拨打|通話|通话|開通|开通|發佈|發布|发布|同意|接受|""" +
            """退出登录|退出登錄|退出登入|登出|登錄|登入|登录|註冊|注册|""" +
            """\b(?:re|auto|pre)?pay\b|payment|transfer|send\s+money|withdraw|check.?out|\bbuy\b|purchase|donate|""" +
            """subscribe|delete|erase|wipe|\bclear\b|remove|uninstall|\b(?:re)?install\b|deactivate|""" +
            """\bformat\b|\breset\b|factory\s+reset|""" +
            """shutdown|power\s*off|reboot|restart|\bbind\b|unbind|\bcall\b|\bpublish\b|\bpost\b|\bagree\b|\baccept\b|""" +
            """sign.?in|sign.?up|sign[\s-]?out|log.?in|log[\s-]?out|overwrite|revoke|terminate|""" +
            """authori[sz]e|\ballow\b|grant|approve|\bpair\b""",
    )

internal fun isSensitiveInputLabel(text: String): Boolean {
    val preserved = text.normalizeGuideLabelPreserveCase()
    val normalized = preserved.lowercase(Locale.ROOT)
    return sensitiveInputLabel.containsMatchIn(normalized) ||
        knownSecretPrefix.containsMatchIn(preserved) ||
        containsLuhnCardNumber(preserved)
}

internal fun isSensitiveToggleLabel(text: String): Boolean = sensitiveToggleLabel.containsMatchIn(text.normalizeGuideLabel())

internal fun privateGuideLabel(text: String): Boolean = isSensitiveInputLabel(text)

private val protectedPageLabel =
    Regex(
        """(?i)支\s*付\s*密\s*[码碼]|交\s*易\s*密\s*[码碼]|登\s*入\s*密\s*[码碼]|登\s*录\s*密\s*[码碼]|登\s*錄\s*密\s*[码碼]|""" +
            """确\s*认\s*支\s*付|確\s*認\s*支\s*付|确\s*认\s*付\s*款|確\s*認\s*付\s*款|立\s*即\s*支\s*付|""" +
            """收付款|付款碼|付款码|收款碼|收款码|付款方式|支付方式|轉帳|转账|轉賬|汇款|匯款|""" +
            """帳戶餘額|账户余额|銀行卡|银行卡|銀行帳號|银行账号|信用卡|身份證|身份证|身分證|證件號|证件号|护照|護照|""" +
            """人臉驗證|人脸验证|人臉|人脸|面容|刷臉|刷脸|指紋|指纹|生物識別|生物识别|實名認證|实名认证|安全驗證|安全验证|""" +
            """助記詞|助记词|恢復短語|恢复短语|備份短語|备份短语|恢復密鑰|恢复密钥|一次性代碼|一次性代码|""" +
            """payment\s+method|confirm\s+payment|confirm\s+transfer|bank\s+transfer|card\s+number|""" +
            """security\s+check|recovery\s+phrase|seed\s+phrase|reset\s+(?:your\s+)?password|""" +
            """enter\s+(?:(?:the|a|your)\s+)?(?:\d+[-\s]?digit\s+)?(?:pin|otp|password|passcode)\b|""" +
            """two.?factor\s+authentication|\bcvv\b|\bcvc\b|""" +
            """authenticator\s+code|passkey|biometric|face\s*id|private\s*key|secret\s*key|api\s*key|""" +
            """checkout|billing|iban|passport""",
    )

private val otpPromptLabel =
    Regex(
        """(?i)验\s*证\s*码|驗\s*證\s*碼|动\s*态\s*码|動\s*態\s*碼|校\s*验\s*码|校\s*驗\s*碼|""" +
            """短\s*信\s*码|短\s*訊\s*碼|简\s*讯\s*码|簡\s*訊\s*碼|""" +
            """双\s*重\s*认\s*证|雙\s*重\s*認\s*證|双\s*重\s*验\s*证|雙\s*重\s*驗\s*證|二\s*次\s*验\s*证|二\s*次\s*驗\s*證|""" +
            """二\s*次\s*认\s*证|二\s*次\s*認\s*證|两\s*步\s*认\s*证|兩\s*步\s*認\s*證|""" +
            """两\s*步\s*验\s*证|兩\s*步\s*驗\s*證|一\s*次\s*性\s*密\s*[码碼]|动\s*态\s*口\s*令|動\s*態\s*口\s*令|安\s*全\s*[码碼]|""" +
            """(?<![a-z])p\s*i\s*n\s*(?:code|[码碼])|\b(?:atm|card|payment|wallet|security|transaction)\s*pin\b|(?:交易|支付)\s*pin|""" +
            """(?<![a-z])(?:(?:sms|login|email|auth)\s*)?o\s*t\s*p(?=$|[^a-z]|code)|""" +
            """(?<![a-z])[th]\s*o\s*t\s*p(?=$|[^a-z]|code)|\b[2m]\s*f\s*a(?=$|[^a-z])|""" +
            """two[-\s]?step|2[-\s]?step|""" +
            """one[-\s]?time\s*(?:code|pass(?:word|code)?|pin|token|key|link|verif)|""" +
            """verification\s*code|\d+[-\s]?digit\s*(?:code|pin|passcode)""",
    )

private val editablePasswordPromptLabel =
    Regex(
        """(?i)(?:请?\s*输\s*入|請?\s*輸\s*入|填\s*写|填\s*寫)[^。！？!?;；]{0,8}(?:密\s*[码碼]|口\s*令|(?<![a-z])(?:\d+\s*位\s*)?p\s*i\s*n\b)|""" +
            """(?:enter|type|input)\s+(?:(?:the|a|your)\s+)?(?:\d+[-\s]?digit\s+)?""" +
            """(?:(?:current|new|old|account|app|master|bank|wi-?fi|login|transaction)\s+)?""" +
            """(?:password|passcode|pin)\b|""" +
            """\b(?:new|current|old|confirm|login|account|app|reset)\s+pin\b""",
    )

private val standaloneEditablePasswordLabel =
    Regex(
        """(?i)^(?:\*\s*)?(?:password|passcode|transaction\s+pin|pin\s*code|密\s*[码碼]|口\s*令)(?:\s*[*])?\s*(?:[:：]\s*\*?|\*[:：]?)?$""" +
            """|^(?:\*\s*)?pin(?:\s*[*])?\s*(?:[:：]\s*\*?|\*[:：])$|^(?:\*\s*pin(?:\s*\*)?|pin\s*\*)$""",
    )

private val uppercaseStandalonePin = Regex("""^(?:\*\s*)?PIN(?:\s*[*])?$""")

private val destructiveDialogLabel =
    Regex(
        """(?i)(?:确认|确定|確認|確定)(?:要)?(?:永久)?""" +
            """(?:删除|刪除|卸载|卸載|注销|註銷|销户|銷戶|解绑|解綁|重置|清空|清除|格式化|覆盖|覆蓋|退出登录|退出登錄|退出登入|登出|移出|移除)|""" +
            """是否(?:要)?(?:永久)?""" +
            """(?:删除|刪除|卸载|卸載|注销|註銷|销户|銷戶|解绑|解綁|清空|清除|重置|格式化|覆盖|覆蓋|退出登录|退出登錄|退出登入|登出|移出|移除)|""" +
            """删除后|刪除後|无法恢复|無法恢復|不可恢复|不可恢復|永久删除|永久刪除|清空所有|清除全部|恢复出厂|恢復出廠|格式化|""" +
            """confirm\s+(?:delet|remov|uninstall|reset|clear|wipe|eras|format|sign[\s-]?out|log[\s-]?out|deactivate|revoke|unbind)|""" +
            """are\s+you\s+sure(?:[^\n.?!]{0,48}|[,.?!]\s*""" +
            """(?:you\s+want\s+to\s+|permanently\s+|this\s+will\s+|all\s+data\s+will\s+be\s+)?)""" +
            """\b(?:delet|remov|eras|wip|reset|uninstall|clear|format|sign[\s-]?out|log[\s-]?out|deactivate|revoke|unbind)|""" +
            """cannot\s+be\s+undone|can['’]t\s+be\s+undone|irreversible|permanently\s+(?:delete|remove|erase|wipe)|""" +
            """factory\s+reset|erase\s+all|wipe\s+all""",
    )

private val destructiveModalSentenceLabel =
    Regex(
        """(?i)(?:确认|确定|確認|確定)(?:要)?(?:永久)?""" +
            """(?:删除|刪除|卸载|卸載|注销|註銷|销户|銷戶|解绑|解綁|重置|清空|清除|格式化|覆盖|覆蓋|退出登录|退出登錄|退出登入|登出|移出|移除)|""" +
            """是否(?:要)?(?:永久)?""" +
            """(?:删除|刪除|卸载|卸載|注销|註銷|销户|銷戶|解绑|解綁|清空|清除|重置|格式化|覆盖|覆蓋|退出登录|退出登錄|退出登入|登出|移出|移除)|""" +
            """confirm\s+(?:delet|remov|uninstall|reset|clear|wipe|eras|format|sign[\s-]?out|log[\s-]?out|deactivate|revoke|unbind)|""" +
            """are\s+you\s+sure(?:[^\n.?!]{0,48}|[,.?!]\s*""" +
            """(?:you\s+want\s+to\s+|permanently\s+|this\s+will\s+|all\s+data\s+will\s+be\s+)?)""" +
            """\b(?:delet|remov|eras|wip|reset|uninstall|clear|format|sign[\s-]?out|log[\s-]?out|deactivate|revoke|unbind)|""" +
            """cannot\s+be\s+undone|can['’]t\s+be\s+undone|irreversible|permanently\s+(?:delete|remove|erase|wipe)|""" +
            """factory\s+reset|erase\s+all|wipe\s+all|""" +
            """删除后|刪除後|清空所有|清除全部|恢复出厂|恢復出廠|永久删除|永久刪除|格式化|无法恢复|無法恢復|不可恢复|不可恢復""",
    )

private val destructiveSplitLabel =
    Regex(
        """(?i)(?:确认|确定|確認|確定|是否)(?:要)?(?:永久)?(?:删除|刪除|卸载|卸載|注销|註銷|销户|銷戶|解绑|解綁|重置|清空|清除|格式化|覆盖|覆蓋|""" +
            """退出登录|退出登錄|退出登入|登出|移出|移除)|""" +
            """无法恢复|無法恢復|不可恢复|不可恢復|删除后|刪除後|清空所有|清除全部|恢复出厂|恢復出廠|永久删除|永久刪除|格式化|""" +
            """confirmdelete|confirmremove|confirmreset|confirmuninstall|confirmclear|confirmwipe|confirmerase|""" +
            """confirmformat|confirmdeactivate|confirmrevoke|confirmunbind|confirmsignout|confirmlogout|""" +
            """permanentlydelete|permanentlyremove|permanentlyerase|permanentlywipe|irreversible|""" +
            """eraseall|wipeall|factoryreset|cannotbeundone|can['’]?tbeundone""",
    )

private val trailingPunctuationRegex = Regex("""[!！.。?？,，、\s]+$""")

private val genericAffirmativeButton =
    Regex(
        """^(?:确定|確定|确认|確認|确认并继续|確認並繼續|确定并继续|確定並繼續|确认执行|確認執行|确定执行|確定執行|""" +
            """提交|继续|繼續|继续执行|繼續執行|是|是的|好|好的|ok|yes|confirm|submit|continue|proceed)$""",
    )

internal fun isDestructiveConfirmationDialog(labels: Sequence<String>): Boolean {
    val shortFragments = mutableListOf<String>()
    for (raw in labels) {
        val norm = raw.normalizeGuideLabel().trim()
        if (norm.isEmpty()) continue
        if (norm.length <= MAX_PROTECTED_PAGE_LABEL_LENGTH && destructiveDialogLabel.containsMatchIn(norm)) {
            return true
        }
        if (norm.length <= 240 && destructiveModalSentenceLabel.containsMatchIn(norm)) {
            return true
        }
        if (norm.length <= 8) shortFragments.add(norm)
    }
    if (shortFragments.size >= 2) {
        val joined = shortFragments.joinToString("").filterNot(Char::isWhitespace)
        if (destructiveSplitLabel.containsMatchIn(joined)) return true
    }
    return false
}

internal fun isGenericAffirmativeButton(label: String): Boolean {
    val cleaned =
        label
            .normalizeGuideLabel()
            .trim()
            .replace(trailingPunctuationRegex, "")
    return genericAffirmativeButton.matches(cleaned)
}

private val otpDigitsLabel = Regex("""^\d(?:[\s-]{0,3}\d){3,7}$""")
private val inlineOtpDigitsLabel = Regex("""(?<!\d)\d(?:[\s-]{0,3}\d){3,7}(?!\d|年)""")
private val isoDateLabel = Regex("""(?<![\d-])((?:19|20)\d{2})-(\d{1,2})-(\d{1,2})(?![\d-])""")
private val standaloneYearPhrase = Regex("""(?<!\d)(?:19|20)\d{2}\s*年""")

private fun stripValidIsoDates(text: String): String =
    isoDateLabel.replace(text) { m ->
        val year = m.groupValues[1].toIntOrNull() ?: return@replace m.value
        val month = m.groupValues[2].toIntOrNull() ?: return@replace m.value
        val day = m.groupValues[3].toIntOrNull() ?: return@replace m.value
        try {
            LocalDate.of(year, month, day)
            " "
        } catch (_: DateTimeException) {
            m.value
        }
    }

/**
 * Recognizes genuinely protected payment, banking, identity-verification, biometric, seed-phrase,
 * known secret prefixes, Luhn-valid card numbers, or active OTP/PIN entry screens.
 * Secret prefixes and Luhn-valid card numbers are checked unconditionally regardless of text length;
 * keyword/OTP/digit-box heuristics inspect labels up to 120 characters.
 */
private val activeOtpActionLabel =
    Regex(
        """(?i)请输入|請輸入|(?<![a-z])输入|(?<![a-z])輸入|填入|填好|填写|填寫|键入|鍵入|粘贴|粘貼|黏貼|""" +
            """提交|确认|確認|核验|核驗|获取|獲取|发送至|發送至|已发送|已發送|登录|登錄|登入|验证失败|驗證失敗|""" +
            """重新发送|重新發送|有效期|失效|过期|過期|收到|""" +
            """\b(?:enter(?:ing|ed)?|type|input|paste|fill|put|provide|submit|confirm|verify(?:ing)?|""" +
            """resend|sent\s+(?:to|via)|valid\s+for|expir\w*|minutes?|key\s+it|below|here|box|field)\b|""" +
            """\d+\s*位|\d+[-\s]?digit|[:：]\s*$""",
    )

private val cautionaryShareVerb =
    Regex(
        """(?i)不要|切勿|请勿|請勿|别把|別把|勿将|勿將|谨防|謹防|提醒|""" +
            """\b(?:never\s+share|do\s+not\s+share|don['’]t\s+share)\b""",
    )

private val cautionaryShareTarget =
    Regex(
        """(?i)发给|發給|告诉|告訴|泄露|洩漏|透露|截图发|截圖發|发进|發進|陌生人|公开群|公開群|他人|别人|別人|""" +
            """\b(?:strangers?|anyone|others?|friends?|family|public|group|chat|disclose|leak|forward|send|tell|give|screen\s*shot)\b""",
    )

private val siblingOtpCueRegex =
    Regex(
        """(?i)\d+\s*位|\d+[-\s]?digit|""" +
            """(?<![a-z])输入(?!消息|内容|文字|评论|回复|草稿)|(?<![a-z])輸入(?!訊息|消息|內容|文字|評論|回覆|草稿)|""" +
            """填入|填好|键入|鍵入|粘贴|粘貼|黏貼|有效期|失效|过期|過期|请在下方|請在下方|在此输入|在此輸入|""" +
            """\b(?:(?:paste|fill|put|enter(?:ing|ed)?|type|input)\s+(?:it|in|the|your|this|code|below|here)|""" +
            """key\s+it\s+in|valid\s+(?:for\s+)?\d*\s*min\w*|expir\w*)\b""",
    )

private val threeDigitOnlyRegex = Regex("""^\d{3}$""")

private fun isCautionaryOtpDiscussion(value: String): Boolean =
    !activeOtpActionLabel.containsMatchIn(value) &&
        cautionaryShareVerb.containsMatchIn(value) &&
        cautionaryShareTarget.containsMatchIn(value)

internal fun isProtectedSensitivePage(
    shortLabels: Sequence<String>,
    hasVisibleEditable: Boolean = false,
): Boolean {
    var digits = 0
    var threeDigitCount = 0
    var hasOtpPrompt = false
    var hasCautionaryOtpLabel = false
    var hasSiblingOtpCue = false
    var hasOtpDigits = false
    for (raw in shortLabels) {
        val preserved = raw.normalizeGuideLabelPreserveCase().trim()
        if (preserved.isEmpty()) {
            digits = 0
            continue
        }
        if (knownSecretPrefix.containsMatchIn(preserved) || containsLuhnCardNumber(preserved)) {
            return true
        }
        val value = preserved.lowercase(Locale.ROOT)
        if (value.length > MAX_PROTECTED_PAGE_LABEL_LENGTH) {
            digits = 0
            continue
        }
        if (protectedPageLabel.containsMatchIn(value)) {
            return true
        }
        if (hasVisibleEditable &&
            (
                editablePasswordPromptLabel.containsMatchIn(value) ||
                    standaloneEditablePasswordLabel.matches(value) ||
                    uppercaseStandalonePin.matches(preserved)
            )
        ) {
            return true
        }
        val matchesOtp = otpPromptLabel.containsMatchIn(value)
        if (matchesOtp) {
            val strippedDates = stripValidIsoDates(value).replace(standaloneYearPhrase, " ")
            if (inlineOtpDigitsLabel.containsMatchIn(strippedDates)) return true
            if (hasVisibleEditable && !hasOtpDigits && isCautionaryOtpDiscussion(value)) {
                hasCautionaryOtpLabel = true
            } else {
                hasOtpPrompt = true
            }
        } else if (siblingOtpCueRegex.containsMatchIn(value)) {
            hasSiblingOtpCue = true
        }
        if (otpDigitsLabel.matches(value)) hasOtpDigits = true
        if (threeDigitOnlyRegex.matches(value)) {
            threeDigitCount++
            if (threeDigitCount >= 2) hasOtpDigits = true
        }
        if ((hasOtpPrompt && (hasOtpDigits || hasVisibleEditable)) ||
            (hasCautionaryOtpLabel && (hasOtpDigits || hasSiblingOtpCue))
        ) {
            return true
        }
        digits = if (value.length == 1 && value.first().isDigit()) digits + 1 else 0
        if (digits >= 4) return true
    }
    return false
}

internal fun privateGuidePage(labels: Sequence<String>): Boolean = isProtectedSensitivePage(labels)

internal fun containsForbiddenGuideAction(text: String): Boolean {
    val preserved = text.normalizeGuideLabelPreserveCase()
    val normalized = preserved.lowercase(Locale.ROOT)
    return sensitiveInputLabel.containsMatchIn(normalized) ||
        knownSecretPrefix.containsMatchIn(preserved) ||
        containsLuhnCardNumber(preserved) ||
        handOver.containsMatchIn(normalized)
}

internal const val MAX_CLICKABLE_GUIDE_LABEL_LENGTH = 240

internal fun mayClickGuideLabel(text: String): Boolean {
    val normalized = text.normalizeGuideLabel()
    return normalized.isNotBlank() && !containsForbiddenGuideAction(text) && normalized.length <= MAX_CLICKABLE_GUIDE_LABEL_LENGTH
}

/**
 * Projects a screen-space target [area] containing tap point ([px], [py]) into [viewport]-relative
 * coordinates. Fails closed (`null`) if the center point or target box lies outside [viewport]
 * (e.g., hidden behind a docked IME), instead of clamping to an unrelated viewport edge strip.
 */
internal fun visibleLocalTargetBox(
    viewport: GuideVisualBox,
    area: GuideVisualBox,
    px: Int,
    py: Int,
): GuideVisualBox? {
    if (!viewport.valid || !viewport.contains(px, py)) return null
    return area.intersection(viewport).takeIf { it.valid }?.relativeTo(viewport)
}
