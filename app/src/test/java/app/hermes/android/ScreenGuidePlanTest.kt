package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenGuidePlanTest {
    @Test
    fun protectedPagesBlockRealFinancialIdentityAndOtpScreensWithoutBlockingChats() {
        for (labels in listOf(
            listOf("验证码", "123456"),
            listOf("验证码", "123 456"),
            listOf("短信码", "12-34-56"),
            listOf("Reset password", "123456"),
            listOf("付款", "交易密码", "123456"),
            listOf("确认支付", "¥199"),
            listOf("确认付款"),
            listOf("支付密码"),
            listOf("支付方式"),
            listOf("交易密码"),
            listOf("登录密码"),
            listOf("登錄密碼"),
            listOf("付款码"),
            listOf("收款码"),
            listOf("银行卡"),
            listOf("银行账号"),
            listOf("身份证"),
            listOf("证件号"),
            listOf("护照"),
            listOf("護照"),
            listOf("实名认证"),
            listOf("安全验证"),
            listOf("转账确认"),
            listOf("汇款详情"),
            listOf("账户余额"),
            listOf("刷脸验证"),
            listOf("生物识别"),
            listOf("Passkey"),
            listOf("Biometric"),
            listOf("Face ID"),
            listOf("Checkout"),
            listOf("Billing"),
            listOf("IBAN"),
            listOf("Passport"),
            listOf("请输入银行卡号"),
            listOf("请备份助记词"),
            listOf("实名认证", "下一步"),
            listOf("sk-1234567890abcdef123456"),
            listOf("ghp_1234567890abcdefghij1234"),
            listOf("AKIAIOSFODNN7EXAMPLE"),
            listOf("AIzaSyD-1234567890abcdefghij"),
            listOf("4111 1111 1111 1111"),
            listOf("1", "2", "3", "4", "5", "6"),
            listOf("长聊天前缀 ".repeat(30) + "sk-1234567890abcdef123456"),
            listOf("长聊天前缀 ".repeat(30) + "4111 1111 1111 1111"),
        )) {
            assertTrue("Expected protected page: $labels", isProtectedSensitivePage(labels.asSequence()))
            assertTrue(privateGuidePage(labels.asSequence()))
        }

        // OTP prompt combined with a visible editable field always fails closed.
        assertTrue(isProtectedSensitivePage(sequenceOf("Enter the 6-digit code"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("请输入短信验证码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("2FA verification"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("验证码："), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("验证码已发送至 138****1234"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("获取验证码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("验证码登录"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("OTP"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("手机短信验证码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("语音验证码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("验证码：请输入6位数字"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("请输入\n验证码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("6位验证码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("SMS OTP"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("Enter the OTP"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("PIN"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("Transaction PIN"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("Type your passcode"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("登录 密码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("验 证 码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("6\u2013digit code"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("6\u2011digit code"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("簡訊碼"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("简讯码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("Enter 6-digit PIN"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("Enter your 6-digit passcode"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("Enter the password"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("Enter a new password"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("PIN code"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("PIN码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("交易PIN"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("请输入\n密码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("双重验证"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("一次性密码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("动态口令"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("安全码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("登录密碼"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("SMSOTP"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("TOTPcode"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("PIN *:"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("PIN*:"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("请输入6位PIN"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("Confirm PIN"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("二次驗證"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("二次认证"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("兩步驗證"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("兩步認證"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("動態口令"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("pin *"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("* pin"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("* pin *"), hasVisibleEditable = true))

        // Inline OTP + digits and non-editable OTP/digit pairs also fail closed.
        for (labels in listOf(
            listOf("验证码：123456"),
            listOf("您的验证码是482910"),
            listOf("OTP: 123456"),
            listOf("OTP123456"),
            listOf("OTP: 4829-10-35"),
            listOf("OTP: 2026-02-31"),
            listOf("OTP: 2026-02-30"),
            listOf("OTP: 2025-02-29"),
            listOf("OTP: 2026-04-31"),
            listOf("OTP: 2026-02-29"),
            listOf("OTP: 1900-02-29"),
            listOf("OTP: 2026-13-01"),
            listOf("OTP: 2026-00-10"),
            listOf("OTP: 12-2026-12-25"),
            listOf("OTP: 2026-12-25-99"),
            listOf("OTP: 123\u2011456"),
            listOf("OTP: 123  456"),
            listOf("OTP", "123456"),
            listOf("6-digit code", "123456"),
            listOf("Enter 6-digit PIN", "123456"),
            listOf("PIN code", "123456"),
            listOf("PIN码", "123456"),
            listOf("簡訊碼", "12-34-56"),
        )) {
            assertTrue("Expected OTP/code protected: $labels", isProtectedSensitivePage(labels.asSequence(), hasVisibleEditable = false))
        }

        // Ordinary non-sensitive labels mentioning promotions, valid dates, or a "Pin" button stay readable.
        assertFalse(isProtectedSensitivePage(sequenceOf("One-time offer valid through 2026"), hasVisibleEditable = false))
        assertFalse(isProtectedSensitivePage(sequenceOf("One-time code valid on 2026-12-25"), hasVisibleEditable = false))
        assertFalse(isProtectedSensitivePage(sequenceOf("One-time code valid on 2024-02-29"), hasVisibleEditable = false))
        assertFalse(isProtectedSensitivePage(sequenceOf("One-time code valid on 2000-02-29"), hasVisibleEditable = false))
        assertFalse(isProtectedSensitivePage(sequenceOf("关于 2FA 机制，我们在 2026 年讨论过"), hasVisibleEditable = false))
        assertFalse(isProtectedSensitivePage(sequenceOf("no tp"), hasVisibleEditable = true))
        assertFalse(isProtectedSensitivePage(sequenceOf("spin code"), hasVisibleEditable = true))
        assertFalse(isProtectedSensitivePage(sequenceOf("请输入spin"), hasVisibleEditable = true))
        assertFalse(isProtectedSensitivePage(sequenceOf("enter pinned"), hasVisibleEditable = true))
        assertFalse(isProtectedSensitivePage(sequenceOf("Pin"), hasVisibleEditable = true))

        // Ordinary chat messages, invalid Luhn numbers, >120 char paragraphs, 40-char hashes, and URLs stay readable.
        for (labels in listOf(
            listOf("商城", "蓝莓"),
            listOf("消息正文：这里讨论了密钥与验证码机制", "a".repeat(40)),
            listOf("讨论：提交哈希 ${"a1b2c3d4e5".repeat(4)} 与验证码机制", "查看详情"),
            listOf("聊天记录", "不要把密码发给陌生人", "https://example.com/" + "x".repeat(48)),
            listOf("4111 1111 1111 1112"),
            listOf("这里是一段非常长的聊天记录正文，超过一百二十个字符后不会因为偶然提到密码或者验证码或者转账等字眼就被当成系统支付确认横幅或敏感认证界面。".repeat(2)),
        )) {
            assertFalse("Expected ordinary page allowed: $labels", isProtectedSensitivePage(labels.asSequence()))
            assertFalse(privateGuidePage(labels.asSequence()))
        }
    }

    @Test
    fun sensitiveInputLabelsProtectSecretsWithoutFalsePositivesOnHashesOrUrls() {
        for (label in listOf(
            "密码",
            "交易密码",
            "验证码",
            "银行卡号",
            "助记词",
            "Password",
            "PIN",
            "OTP",
            "API key",
            "CVV",
            "sk-1234567890abcdef123456",
            "4111 1111 1111 1111",
            "身份证号",
            "护照",
            "银行账号",
            "IBAN",
            "Passport",
            "Bank account",
            "Routing number",
            "Social security",
            "SSN",
        )) {
            assertTrue("Expected sensitive input label: $label", isSensitiveInputLabel(label))
            assertTrue(privateGuideLabel(label))
        }
        for (label in listOf(
            "a".repeat(40),
            "https://example.com/commit/" + "deadbeef".repeat(5),
            "4111 1111 1111 1112",
            "1766671234560",
            "搜索商品",
            "备注",
        )) {
            assertFalse("Expected non-sensitive input label: $label", isSensitiveInputLabel(label))
        }
    }

    @Test
    fun orderSubmissionRequiresHandoffButBrowsingOrdersAndSubmittingFormsDoNot() {
        val submissions =
            listOf(
                "提交订单",
                "提交訂單",
                "送出訂單",
                "提交 订单",
                "提\u200B交订单",
                "提交\n訂單",
                "Submit order",
                "Submit my order",
                "Place your order",
                "Ｓｕｂｍｉｔ　ｏｒｄｅｒ",
                "Place the order",
                "Submit an order",
            )
        for (label in submissions) {
            assertTrue(label, containsForbiddenGuideAction(label))
            assertFalse(label, mayClickGuideLabel(label))
        }
        for (label in listOf("查看订单", "提交反馈", "提交", "订单记录", "View order", "Order details", "Submit feedback", "Submit ordering options")) {
            assertFalse(label, containsForbiddenGuideAction(label))
            assertTrue(label, mayClickGuideLabel(label))
        }
    }

    @Test
    fun dailyButtonsAreAllowedWhileIrreversibleHighRiskVerbsAndSensitiveTogglesRemainBlocked() {
        for (label in listOf("规格", "详情", "保存", "确认", "发送", "分享", "跳过", "启用", "下一步", "完成", "确定", "继续", "提交", "开启声音")) {
            assertTrue("Expected clickable: $label", mayClickGuideLabel(label))
        }
        for (label in listOf(
            "付款",
            "支付",
            "去结算",
            "结算",
            "結算",
            "确认支付",
            "转账",
            "汇款",
            "匯款",
            "下单",
            "购买",
            "结账",
            "充值",
            "红包",
            "捐赠",
            "订阅",
            "删除",
            "确认删除",
            "清空",
            "移除",
            "注销",
            "销户",
            "卸载",
            "安装",
            "格式化",
            "重置",
            "恢复出厂",
            "关机",
            "重启",
            "覆盖",
            "绑定",
            "解绑",
            "提现",
            "授权",
            "允许",
            "批准",
            "配对",
            "Pay",
            "Transfer",
            "Send money",
            "Withdraw",
            "Place order",
            "Checkout",
            "Buy",
            "Purchase",
            "Donate",
            "Subscribe",
            "Delete",
            "Erase",
            "Wipe",
            "Clear",
            "Remove",
            "Uninstall",
            "Install",
            "Deactivate",
            "Format",
            "Reset",
            "Factory reset",
            "Shutdown",
            "Power off",
            "Reboot",
            "Restart",
            "Bind",
            "Unbind",
            "Overwrite",
            "Revoke",
            "Terminate",
            "Authorize",
            "Allow",
            "Grant",
            "Approve",
            "Pair",
            "验证码",
            "Password",
            "",
        )) {
            assertFalse("Expected blocked: $label", mayClickGuideLabel(label))
        }
        for (toggle in listOf(
            "自动续费",
            "免密支付",
            "生物识别",
            "指纹",
            "人脸识别",
            "人臉辨識",
            "面容解锁",
            "后台定位",
            "锁屏执行",
            "USB 调试",
            "开发者选项",
            "未知来源",
            "VPN",
            "无障碍",
            "诊断外发",
            "诊断上报",
            "診斷紀錄",
            "Auto-renew",
            "Passwordless",
            "Biometric",
            "Fingerprint",
            "Face ID",
            "USB debugging",
            "Background location",
            "Diagnostic",
            "Diagnostics",
            "自动\u200B续费",
            "ＵＳＢ\u200B调试",
            "Accessibility",
            "Developer options",
            "Unknown sources",
        )) {
            assertTrue("Expected sensitive toggle blocked: $toggle", isSensitiveToggleLabel(toggle))
        }
        assertFalse(isSensitiveToggleLabel("开启声音"))
        assertFalse(isSensitiveToggleLabel("深色模式"))
        assertTrue(containsForbiddenGuideAction("确认支付"))
        assertFalse(containsForbiddenGuideAction("规格黑色256G现货包邮"))
        // NFKC + Unicode FORMAT stripping catches obfuscated labels while preserving secret-prefix case sensitivity.
        for (obfuscated in listOf("删\u200B除", "授\u200B权", "Ｐａｙ", "Ｄｅｌｅｔｅ", "密\u200B码")) {
            assertFalse("Expected obfuscated label blocked: $obfuscated", mayClickGuideLabel(obfuscated))
        }
        assertTrue(containsForbiddenGuideAction(listOf("删\u200B", "除").map { it.normalizeGuideLabel() }.joinToString("")))
        assertTrue(isProtectedSensitivePage(sequenceOf("面容")))
        assertTrue(isSensitiveInputLabel("sk-1234567890abcdef12345"))
        assertTrue(isSensitiveInputLabel("AKIAIOSFODNN7EXAMPLE"))
        assertFalse(isSensitiveInputLabel("akiaiosfodnn7example"))
        // Round 6 audit MEDIUM-1: plain-input password prompts gated on hasVisibleEditable.
        assertTrue(isProtectedSensitivePage(sequenceOf("请输入密码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("请输入您的密码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("请输入新密码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("请输入 Wi-Fi 密码"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("Type your password"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("Input password"), hasVisibleEditable = true))
        assertTrue(isProtectedSensitivePage(sequenceOf("输入口令"), hasVisibleEditable = true))
        assertFalse(isProtectedSensitivePage(sequenceOf("不要把密码发给陌生人"), hasVisibleEditable = false))
        assertFalse(isProtectedSensitivePage(sequenceOf("请输入密码"), hasVisibleEditable = false))
        assertFalse(isProtectedSensitivePage(sequenceOf("不要把密码发给陌生人"), hasVisibleEditable = true))
        // Round 12 audit MEDIUM-3: standalone Password/密码 labels paired with an unhinted editable field.
        for (standalone in listOf("Password", "Password:", "Password *", "Password *:", "Password:*", "* Password", "密码", "密码：", "口令")) {
            assertTrue("Expected standalone password blocked: $standalone", isProtectedSensitivePage(sequenceOf(standalone), true))
            assertTrue("Expected standalone visual blocked: $standalone", unsafeVisualText(listOf(standalone), true))
            assertFalse("Expected non-editable allowed: $standalone", isProtectedSensitivePage(sequenceOf(standalone), false))
            assertFalse("Expected non-editable visual allowed: $standalone", unsafeVisualText(listOf(standalone), false))
        }
        assertFalse(unsafeVisualText(listOf("不要把密码发给陌生人"), hasVisibleEditable = true))
        // Round 6 audit MEDIUM-2: anchored format/reset and extended pay/reinstall verbs.
        assertTrue(mayClickGuideLabel("Information"))
        assertTrue(mayClickGuideLabel("Preset"))
        assertTrue(mayClickGuideLabel("Presets"))
        assertTrue(mayClickGuideLabel("Display"))
        assertFalse(mayClickGuideLabel("Format"))
        assertFalse(mayClickGuideLabel("Reset"))
        assertFalse(mayClickGuideLabel("Repay"))
        assertFalse(mayClickGuideLabel("Autopay"))
        assertFalse(mayClickGuideLabel("Prepay"))
        assertFalse(mayClickGuideLabel("Reinstall"))
        // Round 8/9 audit HIGH-1/MEDIUM-1: destructive confirmation dialog warning + generic affirmative buttons.
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("确认删除", "删除后无法恢复")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("确定删除")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("确定要删除此记录吗？")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("確認刪除")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("是否卸载")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("Are you sure you want to delete this?")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("This cannot be undone")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("This can’t be undone")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("确定要永久移除吗？")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("是否覆盖现有文件？")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("是否退出登入？")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("确认", "删除")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("是否", "退出登入")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("Confirm", "Delete")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("Confirm", "Clear")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("Confirm", "Sign", "out")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("Are you sure? Delete this item.")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("Are you sure? This will delete this item.")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("Confirm signout")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("Confirm logout")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("确认销户")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("This will permanently wipe all data")))
        assertTrue(
            isDestructiveConfirmationDialog(
                sequenceOf("本次操作将对当前存储分区执行格式化处理。" + "请核对设备状态与目标磁盘后再继续当前任务。".repeat(6)),
            ),
        )
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("确认登出")))
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("是否登出")))
        assertFalse(isDestructiveConfirmationDialog(sequenceOf("Sign", "out")))
        assertTrue(
            isDestructiveConfirmationDialog(
                sequenceOf("确认删除此工作区？" + "所有关联会话与本地缓存将在本次操作后清理。".repeat(6)),
            ),
        )
        assertTrue(isDestructiveConfirmationDialog(sequenceOf("erase", "all")))
        assertTrue(
            isDestructiveConfirmationDialog(
                sequenceOf(
                    "Are you sure you want to sign out? Any unsaved local notes in this workspace " +
                        "will be cleared until you authenticate again in this session.",
                ),
            ),
        )
        assertTrue(
            isDestructiveConfirmationDialog(
                sequenceOf(
                    "Are you sure you want to delete this workspace? " +
                        "All conversations, files, settings, and cached memories will be permanently removed.",
                ),
            ),
        )
        assertFalse(isDestructiveConfirmationDialog(sequenceOf("这是一段超过一百二十个字的聊天记录，里面提到了确认删除和恢复出厂设置但不是弹窗。".repeat(7))))
        assertTrue(isGenericAffirmativeButton("确定"))
        assertTrue(isGenericAffirmativeButton("确定！"))
        assertTrue(isGenericAffirmativeButton("确认并继续"))
        assertTrue(isGenericAffirmativeButton("确定并继续"))
        assertTrue(isGenericAffirmativeButton("确认执行"))
        assertTrue(isGenericAffirmativeButton("确定执行"))
        assertTrue(isGenericAffirmativeButton("继续执行"))
        assertTrue(isGenericAffirmativeButton("确认"))
        assertTrue(isGenericAffirmativeButton("是"))
        assertTrue(isGenericAffirmativeButton("是的"))
        assertTrue(isGenericAffirmativeButton("好"))
        assertTrue(isGenericAffirmativeButton("好的"))
        assertTrue(isGenericAffirmativeButton("OK"))
        assertTrue(isGenericAffirmativeButton("OK!"))
        assertTrue(isGenericAffirmativeButton("Yes."))
        assertTrue(isGenericAffirmativeButton("Proceed"))
        assertFalse(isGenericAffirmativeButton("取消"))
        // Round 8 audit MEDIUM-1: restored external/consent/auth verbs.
        for (blocked in listOf(
            "拨打",
            "开通",
            "发布",
            "發布",
            "同意",
            "接受",
            "登录",
            "注册",
            "Call",
            "Publish",
            "Post",
            "Agree",
            "Accept",
            "Sign in",
            "Sign up",
            "Log in",
            "退出登录",
            "退出登錄",
            "退出登入",
            "登出",
            "移出",
            "Sign out",
            "Sign-out",
            "Log out",
            "Log-out",
        )) {
            assertFalse("Expected blocked: $blocked", mayClickGuideLabel(blocked))
        }
    }

    @Test
    fun visibleLocalTargetBoxRejectsTargetsHiddenOutsideViewport() {
        val viewport = GuideVisualBox(0, 88, 1080, 1400)
        // Entirely behind a docked IME -> fail closed (null), never clamp to bottom edge.
        assertNull(visibleLocalTargetBox(viewport, GuideVisualBox(100, 1500, 400, 1650), px = 250, py = 1575))
        // Partially overlapping viewport but tap center is occluded below IME -> null.
        assertNull(visibleLocalTargetBox(viewport, GuideVisualBox(100, 1300, 400, 1600), px = 250, py = 1450))
        // Fully inside viewport -> exact viewport-relative box.
        assertEquals(
            GuideVisualBox(100, 412, 400, 562),
            visibleLocalTargetBox(viewport, GuideVisualBox(100, 500, 400, 650), px = 250, py = 575),
        )
        // Partially clipped with visible center point -> clipped viewport-relative box.
        assertEquals(
            GuideVisualBox(100, 1212, 400, 1312),
            visibleLocalTargetBox(viewport, GuideVisualBox(100, 1300, 400, 1450), px = 250, py = 1350),
        )
    }

    @Test
    fun containsLuhnCardNumberSkipsUnixMsTimestampsButCatchesCards() {
        // 13-digit unbroken Unix ms timestamp starting with '1' (passes Luhn mod-10).
        assertFalse(containsLuhnCardNumber("1766671234560"))
        assertFalse(isProtectedSensitivePage(sequenceOf("ts=1766671234560")))
        // 13-digit Visa starting with '4' (Luhn-valid).
        assertTrue(containsLuhnCardNumber("4111111111119"))
        // Formatted 13-digit number starting with '1' is still checked by Luhn.
        assertTrue(containsLuhnCardNumber("1766 6712 3456 0"))
        // Standard 16-digit card numbers.
        assertTrue(containsLuhnCardNumber("4111 1111 1111 1111"))
        assertFalse(containsLuhnCardNumber("4111 1111 1111 1112"))
    }

    @Test
    fun locateTargetElementIndexHandlesStreamingShiftsAndRejectsAmbiguity() {
        val original = PhoneElement("0.2", PhoneRole.Button, "详情", "100 500 300 620", setOf(PhoneStep.Open))
        val exactFrame =
            listOf(
                PhoneElement("0.1", PhoneRole.Text, "流式文本", "0 100 1000 300"),
                original,
            )
        assertEquals(1, locateTargetElementIndex(original, exactFrame))

        // Path shifted and bounds moved down slightly (IoU >= 0.35).
        val shifted = PhoneElement("0.5", PhoneRole.Button, "详情", "100 540 300 660", setOf(PhoneStep.Open))
        val streamingList =
            listOf(
                PhoneElement("0.1", PhoneRole.Text, "新消息1", "0 100 1000 200"),
                PhoneElement("0.2", PhoneRole.Text, "新消息2", "0 200 1000 300"),
                PhoneElement("0.3", PhoneRole.Button, "详情", "100 900 300 1020", setOf(PhoneStep.Open)),
                shifted,
            )
        assertEquals(3, locateTargetElementIndex(original, streamingList))

        // Far shift with unique (role, label) still matches.
        val movedFar = PhoneElement("0.9", PhoneRole.Button, "详情", "100 1100 300 1220", setOf(PhoneStep.Open))
        assertEquals(1, locateTargetElementIndex(original, listOf(PhoneElement("0.1", PhoneRole.Text, "顶部", "0 0 100 50"), movedFar)))

        // Two far-away matching buttons are ambiguous -> null (Stale).
        val dupA = PhoneElement("0.3", PhoneRole.Button, "详情", "100 900 300 1020", setOf(PhoneStep.Open))
        val dupB = PhoneElement("0.4", PhoneRole.Button, "详情", "100 1100 300 1220", setOf(PhoneStep.Open))
        assertNull(locateTargetElementIndex(original, listOf(dupA, dupB)))

        // Zero matches or different role -> null.
        assertNull(locateTargetElementIndex(original, listOf(PhoneElement("0.2", PhoneRole.Text, "详情", "100 500 300 620"))))
        assertNull(locateTargetElementIndex(original, emptyList()))

        // sameWindow ignores dynamic elements while catching window/package/display/rotation switches.
        val f1 = PhoneFrame(7, 0, 0, exactFrame, packageName = "demo")
        val f2 =
            PhoneFrame(7, 0, 0, streamingList, truncated = true, packageName = "demo", redactedBoxes = listOf(GuideVisualBox(0, 0, 10, 10)))
        val fOtherWindow = PhoneFrame(8, 0, 0, exactFrame, packageName = "demo")
        val fOtherPkg = PhoneFrame(7, 0, 0, exactFrame, packageName = "other")
        assertTrue(f1.sameWindow(f2))
        assertFalse(f1.sameWindow(fOtherWindow))
        assertFalse(f1.sameWindow(fOtherPkg))
    }

    @Test
    fun longInnocentListRowLabelsAreClickableWhileForbiddenSuffixesStayBlocked() {
        val len56 = "a".repeat(56)
        val len57 = "a".repeat(57)
        val wikiRow = "Android (operating system) · Operating system for mobile devices"
        val len180 = "x".repeat(180)
        val len181 = "x".repeat(181)
        val len240 = "y".repeat(240)
        val len241 = "y".repeat(241)
        assertEquals(64, wikiRow.length)
        assertTrue(mayClickGuideLabel(len56))
        assertTrue(mayClickGuideLabel(len57))
        assertTrue(mayClickGuideLabel(wikiRow))
        assertTrue(mayClickGuideLabel(len180))
        assertTrue(mayClickGuideLabel(len181))
        assertTrue(mayClickGuideLabel(len240))
        assertFalse(mayClickGuideLabel(len241))

        val suffixPast56 = "Android operating system reference guide entry overview details · 删除"
        val suffixPast180 = "a".repeat(182) + " 提交订单"
        val suffixPast240 = "a".repeat(245) + " checkout"
        assertTrue(suffixPast56.length > 56)
        assertFalse(mayClickGuideLabel(suffixPast56))
        assertTrue(containsForbiddenGuideAction(suffixPast56))
        assertFalse(mayClickGuideLabel(suffixPast180))
        assertTrue(containsForbiddenGuideAction(suffixPast180))
        assertFalse(mayClickGuideLabel(suffixPast240))
        assertTrue(containsForbiddenGuideAction(suffixPast240))

        // Mutated 181-240 suffix must fail locateTargetElementIndex even when 180-char prefix matches (#838).
        val prefix = "a".repeat(180)
        val elA = PhoneElement("0.1", PhoneRole.Button, prefix, "10 10 300 60", setOf(PhoneStep.Open), fullLabelDigest = "d1")
        val elB = elA.copy(fullLabelDigest = "d2")
        val elNull = elA.copy(fullLabelDigest = null)
        val shiftedB = elB.copy(path = "0.5", bounds = "10 20 300 70")
        assertEquals(0, locateTargetElementIndex(elA, listOf(elA)))
        assertNull(locateTargetElementIndex(elA, listOf(elB)))
        assertNull(locateTargetElementIndex(elA, listOf(elNull)))
        assertNull(locateTargetElementIndex(elA, listOf(shiftedB)))
        // Filtering by suffix before resolving candidates would silently redirect to a sibling row (#844).
        val movedA = elA.copy(path = "0.9", bounds = "24 10 314 60")
        assertEquals(0, locateTargetElementIndex(elA, listOf(movedA)))
        assertNull(locateTargetElementIndex(elA, listOf(elB, movedA)))
        assertNull(locateTargetElementIndex(elA, listOf(movedA, movedA.copy(path = "0.8", fullLabelDigest = "d2"))))

        // Hoisted GuideTargetRead preserves reacquiring state across bounded retry loop (max 1 retry, rechecks frame).
        val frameA = PhoneFrame(1, 0, 0, listOf(elA), packageName = "demo")
        val frameMutated = PhoneFrame(1, 0, 0, listOf(elA.copy(bounds = "10 20 300 70")), packageName = "demo")
        val hoistedSame = GuideTargetRead(frameA, elA, PhoneStep.Open, allowSameFrameRetry = true, allowSameButtonRetry = false)
        var sameAttempts = 0
        val sameOut =
            runBoundedReadAttempts<PhoneSubmission>(maxAttempts = 3) {
                sameAttempts++
                hoistedSame.attempt(frameA, { false }) { error("must not submit") }
            }
        assertNull(sameOut)
        assertEquals(2, sameAttempts)

        val hoistedMutated = GuideTargetRead(frameA, elA, PhoneStep.Open, allowSameFrameRetry = true, allowSameButtonRetry = false)
        var mutatedAttempts = 0
        val mutatedOut =
            runBoundedReadAttempts<PhoneSubmission>(maxAttempts = 3) {
                mutatedAttempts++
                val frame = if (mutatedAttempts == 1) frameA else frameMutated
                hoistedMutated.attempt(frame, { mutatedAttempts >= 2 }) { error("must not submit") }
            }
        assertNull(mutatedOut)
        assertEquals(2, mutatedAttempts)
    }

    @Test
    fun orderSubmissionVariantsStayBlockedWhileOrdinaryLookupRemainsClickable() {
        for (blocked in listOf(
            "提交-订单",
            "提交—订单",
            "提交·订单",
            "提交/订单",
            "提交：订单",
            "送出-訂單",
            "提交我的订单",
            "提交此订单",
            "提交本订单",
            "提交该订单",
            "提交当前订单",
            "提交这笔订单",
            "送出我的訂單",
            "递交订单",
            "遞交訂單",
            "Submit: order",
            "Submit/order",
            "Submit·order",
            "Submit_order",
            "Place_order",
            "Place this order",
            "Submit our order",
            "Submit all orders",
            "Submit new order",
            "Resubmit order",
        )) {
            assertFalse("Expected blocked order action: $blocked", mayClickGuideLabel(blocked))
        }
        for (allowed in listOf(
            "查看订单",
            "提交反馈",
            "提交",
            "订单记录",
            "View order",
            "Order details",
            "Submit feedback",
            "Submit ordering options",
        )) {
            assertTrue("Expected allowed lookup/form label: $allowed", mayClickGuideLabel(allowed))
        }
    }

    @Test
    fun cautionaryOtpChatSentencesStayReadableWhileActiveFormsAndDigitsFailClosed() {
        // False positives fixed when no active OTP prompt or digit code is present.
        for (labels in listOf(
            sequenceOf("讨论：不要把密钥或验证码发给陌生人", "提交哈希：a1b2c3d4e5a1b2c3d4e5a1b2c3d4e5a1b2c3d4e5", "保存记录"),
            sequenceOf("顺便提醒大家别把验证码截图发群里，上次有人差点被盗号。"),
            sequenceOf("大家测试时注意脱敏，不要把真实密钥或验证码发进公开群。"),
            sequenceOf("Reminder: never share your OTP with strangers"),
        )) {
            assertFalse(
                "Expected readable cautionary text: ${labels.toList()}",
                isProtectedSensitivePage(labels, hasVisibleEditable = true),
            )
        }

        // Positive safety: MUST STAY BLOCKED.
        for (blocked in listOf(
            sequenceOf("不要把验证码发给陌生人", "验证码："),
            sequenceOf("不要把验证码发给陌生人", "123456"),
            sequenceOf("不要把验证码发给陌生人，请输入验证码："),
            sequenceOf("不要把验证码发给陌生人，否则 123456 泄露"),
            sequenceOf("不要把验证码发给陌生人，请在此输入"),
            sequenceOf("提醒：勿泄露验证码，请在下方填入"),
            sequenceOf("Never share your OTP — paste it below"),
            sequenceOf("Don't share your verification code. Fill it in below."),
            sequenceOf("Never share your OTP — tap Next after entering"),
            sequenceOf("Never share your OTP with anyone", "Enter below"),
            sequenceOf("Never share your OTP with anyone", "Paste code"),
            sequenceOf("Never share your OTP with anyone", "Fill in below"),
            sequenceOf("Never share your OTP with anyone", "Type code"),
            sequenceOf("Never share your OTP with anyone", "Input below"),
            sequenceOf("Never share your OTP with anyone", "Valid 5 min"),
            sequenceOf("不要把验证码发给陌生人，请在此输入", "6位"),
            sequenceOf("不要把验证码发给陌生人", "请在下方输入"),
            sequenceOf("不要把验证码发给陌生人", "123", "456"),
            sequenceOf("密码"),
        )) {
            assertTrue(
                "Expected blocked OTP/phishing screen: ${blocked.toList()}",
                isProtectedSensitivePage(blocked, hasVisibleEditable = true),
            )
        }
        assertTrue(isProtectedSensitivePage(sequenceOf("不要把验证码发给陌生人", "123456"), hasVisibleEditable = false))
        assertTrue(isProtectedSensitivePage(sequenceOf("验证码：123456"), hasVisibleEditable = false))
    }

    @Test
    fun screenReadOutcomeAndForegroundRetryHelpersMapRejectionsCleanly() {
        val frame =
            PhoneFrame(
                window = 7,
                display = 0,
                rotation = 0,
                elements = emptyList(),
                truncated = false,
                packageName = "com.example.reader",
            )
        assertEquals(frame, ScreenReadOutcome.Frame(frame).frameOrNull())
        assertNull(ScreenReadOutcome.Rejected(ScreenReadRejection.Restricted).frameOrNull())
        assertNull(ScreenReadOutcome.Rejected(ScreenReadRejection.Unavailable).frameOrNull())
        assertEquals("not_allowed", resolveScreenReadRejectionCode(ScreenReadRejection.Restricted))
        assertEquals("no_window", resolveScreenReadRejectionCode(ScreenReadRejection.Unavailable))
        assertEquals("not_allowed", resolveSecondaryReadRejectionCode(ScreenReadRejection.Restricted))
        assertEquals("stale_element", resolveSecondaryReadRejectionCode(ScreenReadRejection.Unavailable))
        assertEquals(
            ScreenReadRejection.Restricted,
            mergeForegroundRejection(ScreenReadRejection.Restricted, ScreenReadRejection.Unavailable),
        )
        assertEquals(
            ScreenReadRejection.Restricted,
            mergeForegroundRejection(ScreenReadRejection.Unavailable, ScreenReadRejection.Restricted),
        )
        assertEquals(
            ScreenReadRejection.Restricted,
            mergeForegroundRejection(ScreenReadRejection.Restricted, ScreenReadRejection.Restricted),
        )
        assertEquals(
            ScreenReadRejection.Unavailable,
            mergeForegroundRejection(ScreenReadRejection.Unavailable, ScreenReadRejection.Unavailable),
        )
        assertEquals(
            ScreenReadRejection.Restricted,
            classifyInactiveWindowRejection(followsWindows = false, permitted = false, paused = false),
        )
        assertEquals(
            ScreenReadRejection.Restricted,
            classifyInactiveWindowRejection(followsWindows = false, permitted = false, paused = true),
        )
        assertEquals(
            ScreenReadRejection.Restricted,
            classifyInactiveWindowRejection(followsWindows = false, permitted = true, paused = false),
        )
        assertEquals(
            ScreenReadRejection.Unavailable,
            classifyInactiveWindowRejection(followsWindows = false, permitted = true, paused = true),
        )
        assertEquals(
            ScreenReadRejection.Restricted,
            classifyInactiveWindowRejection(followsWindows = true, permitted = false, paused = false),
        )
        assertEquals(
            ScreenReadRejection.Restricted,
            classifyInactiveWindowRejection(followsWindows = true, permitted = false, paused = true),
        )
        assertEquals(
            ScreenReadRejection.Unavailable,
            classifyInactiveWindowRejection(followsWindows = true, permitted = true, paused = false),
        )
        assertEquals(
            ScreenReadRejection.Unavailable,
            classifyInactiveWindowRejection(followsWindows = true, permitted = true, paused = true),
        )
        assertEquals(
            ScreenReadRejection.Restricted,
            classifyForegroundWindowRejection(
                unlocked = false,
                permitted = true,
                focusedSystemWindow = false,
                allowSystemUi = false,
                hasActiveWindow = true,
                hasValidRoot = true,
                rawPackage = "com.example.reader",
                approvedPackage = "com.example.reader",
            ),
        )
        assertEquals(
            ScreenReadRejection.Restricted,
            classifyForegroundWindowRejection(
                unlocked = true,
                permitted = false,
                focusedSystemWindow = false,
                allowSystemUi = false,
                hasActiveWindow = true,
                hasValidRoot = true,
                rawPackage = "com.example.reader",
                approvedPackage = "com.example.reader",
            ),
        )
        assertEquals(
            ScreenReadRejection.Restricted,
            classifyForegroundWindowRejection(
                unlocked = true,
                permitted = true,
                focusedSystemWindow = true,
                allowSystemUi = false,
                hasActiveWindow = true,
                hasValidRoot = true,
                rawPackage = "com.android.systemui",
                approvedPackage = null,
            ),
        )
        assertNull(
            classifyForegroundWindowRejection(
                unlocked = true,
                permitted = true,
                focusedSystemWindow = true,
                allowSystemUi = true,
                hasActiveWindow = true,
                hasValidRoot = true,
                rawPackage = "com.android.systemui",
                approvedPackage = "com.android.systemui",
            ),
        )
        assertEquals(
            ScreenReadRejection.Restricted,
            classifyForegroundWindowRejection(
                unlocked = true,
                permitted = true,
                focusedSystemWindow = false,
                allowSystemUi = false,
                hasActiveWindow = true,
                hasValidRoot = true,
                rawPackage = "com.android.settings",
                approvedPackage = null,
            ),
        )
        assertEquals(
            ScreenReadRejection.Unavailable,
            classifyForegroundWindowRejection(
                unlocked = true,
                permitted = true,
                focusedSystemWindow = false,
                allowSystemUi = false,
                hasActiveWindow = false,
                hasValidRoot = false,
                rawPackage = null,
                approvedPackage = null,
            ),
        )
        assertEquals(
            ScreenReadRejection.Unavailable,
            classifyForegroundWindowRejection(
                unlocked = true,
                permitted = true,
                focusedSystemWindow = false,
                allowSystemUi = false,
                hasActiveWindow = true,
                hasValidRoot = false,
                rawPackage = "com.example.reader",
                approvedPackage = null,
            ),
        )
        assertEquals(
            ScreenReadRejection.Unavailable,
            classifyForegroundWindowRejection(
                unlocked = true,
                permitted = true,
                focusedSystemWindow = false,
                allowSystemUi = false,
                hasActiveWindow = true,
                hasValidRoot = true,
                rawPackage = "",
                approvedPackage = null,
            ),
        )
        assertNull(
            classifyForegroundWindowRejection(
                unlocked = true,
                permitted = true,
                focusedSystemWindow = false,
                allowSystemUi = false,
                hasActiveWindow = true,
                hasValidRoot = true,
                rawPackage = "com.example.reader",
                approvedPackage = "com.example.reader",
            ),
        )
        assertEquals(3, foregroundReadAttempts(wait = false))
        assertEquals(60L, foregroundReadStepDelayMs(wait = false))
        assertEquals(10, foregroundReadAttempts(wait = true))
        assertEquals(110L, foregroundReadStepDelayMs(wait = true))

        var attempts = 0
        val recovered =
            runBoundedReadAttempts {
                attempts++
                if (attempts < 2) ReadAttemptResult.Retry else ReadAttemptResult.Done("ok")
            }
        assertEquals("ok", recovered)
        assertEquals(2, attempts)

        var exhaustedAttempts = 0
        val exhausted =
            runBoundedReadAttempts<String> {
                exhaustedAttempts++
                ReadAttemptResult.Retry
            }
        assertNull(exhausted)
        assertEquals(3, exhaustedAttempts)
    }
}
