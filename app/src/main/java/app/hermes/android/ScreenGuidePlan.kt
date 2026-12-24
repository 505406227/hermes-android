package app.hermes.android

private val privateLabel =
    Regex(
        """(?i)密碼|驗證碼|校驗碼|動態碼|支付碼|助記詞|私鑰|密鑰|簡訊碼|安全碼|一次性代碼|雙重認證|銀行卡|""" +
            """密码|口令|验证码|校验码|动态码|支付码|助记词|私钥|密钥|短信码|安全码|一次性代码|双重认证|银行卡|信用卡|""" +
            """password|passcode|secret|\bpin\b|\botp\b|api.?key|verification.?code|security.?code|""" +
            """one.?time.?(?:code|pin|password)|\b[2m]fa\b|cvv\b|(?:\d[ -]?){11,}|[a-z0-9_-]{32,}""",
    )

private val handOver =
    Regex(
        """(?i)發送|送出|傳送|發佈|發布|上傳|轉帳|轉賬|下單|買|購|訂閱|刪除|移除|註銷|登錄|登入|註冊|安裝|確認|授權|允許|""" +
            """撥打|儲存|綁定|開通|紅包|配對|共享|接收|恢復|拒絕|啟用|跳過|""" +
            """发送|发布|上传|分享|付款|支付|转账|下单|买|购|捐|订阅|删除|清空|移除|注销|登录|注册|同意|提交|安装|确认|""" +
            """授权|允许|接受|批准|拨打|通话|保存|绑定|开通|充值|红包|配对|共享|接收|恢复|拒绝|启用|跳过|""" +
            """send|post\b|publish|upload|share|pay|transfer|order|check.?out|buy|donate|subscribe|""" +
            """delete|clear|remove|sign.?in|log.?in|agree|submit|install|confirm|authori[sz]e|allow|accept|approve|call\b|save\b""",
    )

internal fun privateGuideLabel(text: String): Boolean = privateLabel.containsMatchIn(text)

private val protectedPage =
    Regex(
        """(?i)支付密碼|確認支付|確認付款|收付款|付款碼|轉帳|轉賬|收款碼|立即支付|付款方式|帳戶餘額|身份證|身分證|""" +
            """人臉驗證|實名認證|安全驗證|登入密碼|銀行帳號|""" +
            """支付密码|确认支付|确认付款|收付款|付款码|转账|收款码|立即支付|付款方式|账户余额|身份证|人脸验证|证件号|""" +
            """实名认证|信用卡|安全验证|登录密码|恢复短语|备份短语|恢复密钥|银行账号|""" +
            """payment method|confirm payment|bank transfer|card number|security check|""" +
            """recovery phrase|seed phrase|sign in with|authenticate|authenticator""",
    )

/** A code and its caption can be different siblings. Never send a partial sensitive page. */
internal fun privateGuidePage(labels: Sequence<String>): Boolean {
    var digits = 0
    for (label in labels) {
        if (privateGuideLabel(label) || protectedPage.containsMatchIn(label)) return true
        val value = label.trim()
        digits = if (value.length == 1 && value.first().isDigit()) digits + 1 else 0
        if (digits >= 4) return true
    }
    return false
}

internal fun mayClickGuideLabel(text: String): Boolean =
    text.isNotBlank() && !privateGuideLabel(text) && !handOver.containsMatchIn(text) && text.length <= 56
