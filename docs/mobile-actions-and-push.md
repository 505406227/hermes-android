# 手机连接器的操作与通知验收

## U17　逐次确认日程与提醒

在已登录账号的当前 Bot 设置中，打开「自动化」下的「日历、位置与提醒」。这里先读取连接器能力，并与当前账号能访问的 Bot 目录交叉核对。没有连接器、无共享权限、暂时离线分别说明。Hermes 1.0.0 目录里的连接器 2.0.2 保留原有忙闲、定位与撤销，新增操作可见但禁用。原版协议 2 且已确认的 2.0.3、2.0.4 才开放新操作。

### 范围与回执

- 「选择可写日历」经用户主动申请系统日历读写权限后列出可写日历。只向连接器临时登记 `calendar.write` 和一个随机别名。真实日历名和账号仅留在手机。每条 `calendar.create` 预览标题、备注、目标日历、起止时间与时区。确认后再次核实日历归属、系统权限、前台状态、服务器任务和 Bot，写入单条日程并回读核对。只报告创建结果与请求的时间、时区。日历本身可由系统同步。若不予授权，聊天中的日程卡仍可打开系统编辑器，由用户自行保存。
- 「接收应用提醒与倒计时请求」只登记 `alarms.manage`。支持 `timers.start` 的 1 至 86400 整数秒、`alarms.create` 的单次带时区时间或本机下一个 HH:mm、`alarms.list` 和 `alarms.cancel`。时钟跳时或重复时刻要求改用带偏移时间。没有周重复、系统时钟查询、健康、联系人或常驻授权。拒绝系统权限时可自行打开系统时钟。
- 仅管理本账号本 Bot 经本应用创建的提醒。查询逐次预览并确认编号、标签和时间，需注意结果会进入当前 Bot 的会话。取消也要确认，断网仍可在列表中手动取消。通知只显示通用文案。回执中的 `scheduled` 表示已向本机系统安排应用通知。静音、重启、权限撤销、关机和系统节电策略可能影响送达。没有重启后自动恢复。
- 一次登记只选一种范围，替换原有范围会使原有请求与结果失效。临时登记需单独确认，最多前台接收 5 分钟，每条申请的确认窗口最多 25 秒。该 Bot 的不同会话均可能申请。锁屏、离开页面、停止或超时后拒绝继续操作，尝试以空权限撤销登记。原插件撤销时清除旧请求结果，已写入手机的日程或提醒保留。撤销回执丢失时明确提示重试。不会在后台恢复临时登记。
- 对同一请求，即使租约更新也不重复执行。写入前提交本机不含正文的请求标记。进程中断、权限变化、回读或回执未确认时，先检查手机日历或应用提醒。点击「已自行核对，关闭提示」只清除待核对提示，保留防重复记录。

### 系统授权与外部依赖

日历写入采用 [Android 日历提供程序](https://developer.android.com/identity/providers/calendar-provider) 和 [可写级别判断](https://developer.android.com/reference/android/provider/CalendarContract.Calendars)，需 `READ_CALENDAR`、`WRITE_CALENDAR`。应用提醒复用通知授权流程，单独由用户进入系统「闹钟和提醒」授权页并检查 [定时提醒特殊权限](https://developer.android.com/develop/background-work/services/alarms)。只声明 `SCHEDULE_EXACT_ALARM`，不请求 `USE_EXACT_ALARM`。无障碍授权、系统日历授权或打开通知均不会自动登记 Bot。

原版接口来自 [2.0.4 连接器说明](https://github.com/NousResearch/hermes-official-plugins/blob/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector/README.md) 和 [原版请求队列](https://github.com/NousResearch/hermes-official-plugins/blob/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector/device/bridge.py)。前台轮询无需外部推送服务。

### 验收路径

1. 本地 JVM 运行 `MobileConnectorClientTest`、`MobileActionFlowTest` 和 `MobileReadingGuideTest`。覆盖只读探测、最小登记、版本限制、变更或已撤销请求、失权、回执未知、时区切换、重复执行和设置预览与首轮文本一致。
2. 干净 Android 14 及以上模拟器上安装同构建的应用与测试 APK，运行 `app.hermes.android.MobileActionDeviceTest`。无需接入真实账号、设置系统日历或授予系统权限。检查旧版禁用、逐条拒绝与中断、临时登记和防重复记录重开后生效。
3. 集成时使用隔离 HTTPS Dashboard、合成账号和测试 Bot。保持本页前台，独立测试会话提交请求。先以另一个 Bot 或修改后的请求核对不会写入，再以本 Bot 拒绝、锁屏、重新登记后批准。日历测试使用可丢弃的本机测试日历，需检查系统中确有一条匹配记录。倒计时需检查真实通知、静音、取消、撤权及重启。断开网络后核对撤销状态和结果待核对提示。不要用生产账号、真人日历或现有共享权限执行这些检查。
4. 记录构建号、系统版本、连接器版本、授权前后、脱敏后的请求类型、设备侧观测、回执、撤销结果及未验证项。原插件 SQLite 合成请求验证、JVM 测试、模拟器行为与真机送达分开报告。
