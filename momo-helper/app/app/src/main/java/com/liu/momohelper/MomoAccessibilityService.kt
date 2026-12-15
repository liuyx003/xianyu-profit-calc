package com.liu.momohelper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.text.InputType
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * 无障碍服务：只针对陌陌（com.immomo.momo）。
 *  - 读聊天界面消息：按真实界面结构解析（依据 2026-11-06 用户真机 Dump，和果果的聊天，
 *    package com.immomo.momo，存档 ~/workspace/momo-helper/docs/momo-chat-tree-guoguo.json；
 *    旧启发式只作兜底）；
 *  - 自动学界面（1.0.3）：看到陌陌新界面结构就自动 Dump 一棵树发回服务器（每个结构签名只抓一次，
 *    每天最多 10 次），用户正常用陌陌时消息列表、附近、个人主页的结构就自动到手，不用再约时间手动抓；
 *  - 执行命令：open_chat / send_text / dump_tree / status / open_profile（打开他自己的个人主页并 Dump）。
 *  - 1.0.5：启动先消开屏广告、退出非目标聊天回列表再找人；只读陌陌窗口（别的 App 不读）；
 *    发送校验改按条数/时间戳（正文节点在无障碍树里永远是空的，靠文字校验永远验不到）。
 *  - 1.0.6：拉起陌陌时先处理系统“打开应用”确认弹窗（勾“总是允许”再点“打开”）——
 *    1.0.5 里 settleMomo 的返回键会把这个弹窗关掉，陌陌一直没打开，openChat 报
 *    settle_failed:settle_timeout（真机 Dump seq 127，包名 android，不是陌陌）。
 *  - 1.0.7：sendText 快捷路径（已在目标聊天里跳过 openChat）、打字前停顿 1~3 秒、
 *    setText 校验重试 4 次、草稿复用。
 *  - 1.0.8：附近的人（list_nearby / open_nearby_chat）、消息列表（list_conversations）；
 *    sendText 发完按一次返回键回消息列表（liu 要求，发完立刻找下一个人）。
 *  - 1.0.9：openChat 找人前先把消息列表滚回顶部（真机 Dump seq 270：列表停在底部、
 *    全是 7 月旧会话，要找的人在顶部；1.0.8 只会往下滚，滚到底后后面的人永远找不到）；
 *    openChat 的 waitForChat 超时 8 秒放宽到 12 秒；enter_chat_timeout 时先按一次返回
 *    再复查是否已在目标聊天里，在就返回成功。
 *  - 1.0.10：sendText 发完、按返回回列表之后，再按一次 Home 回主屏幕（liu 要求，不用他
 *    手动退）。陌陌留在前台时对方回消息不弹通知，服务器看不见回复；回主屏幕后通知正常走，
 *    收件箱监视才能及时接上。Home 不受输入法键盘影响。
 *  - 1.0.11：附近的人改导航——这版陌陌底部根本没有“附近”tab（只有 首页/直播/消息/
 *    小宇宙/更多，真机 Dump seq 336 证实），1.0.8 的 clickBottomTab("附近") 永远匹配不到，
 *    list_nearby 三次实测全报 no_nearby_tab。改走：点底部“首页”→ 在首页顶部找“附近”
 *    子 tab（推荐/附近/关注），兜底去“更多”tab 里找；tab 匹配文本从精确放宽到包含
 *    （“附近的人”也不能漏）。1.0.9/1.0.10 的改动全部保留。
 *  - 1.0.12：息屏按需唤醒——命令到达时先把屏幕点亮、把非安全锁解开，再走原来的
 *    命令逻辑。屏幕关着时 rootInActiveWindow 是 null，openChat 直接报 no_window；
 *    屏幕亮但锁着时前台窗口是锁屏不是陌陌。用 SCREEN_DIM_WAKE_LOCK |
 *    ACQUIRE_CAUSES_WAKEUP 点亮（DIM 档半夜不刺眼），acquire(120 秒) 设上限，出
 *    异常系统也会自动释放；锁不安全（滑动/无）时用无障碍上滑手势解开；锁安全
 *    （PIN/图案/密码/指纹）时不硬解，回 secure_lock_cannot_wake。发完回执后
 *    放掉唤醒锁，屏幕按系统超时自动灭。liu 的锁是指纹，他同意改成滑动后再用这版。
 *  - 1.0.13：修 1.0.12 息屏唤醒实测失败——屏幕点亮了、锁是非安全锁（滑动），
 *    但上滑手势两次都没把三星锁屏解开，回 keyguard_dismiss_failed（2026-11-07
 *    真机 dump_tree id 60）。改动：点亮后等 800ms 再动手；主力解开方式改成
 *    官方 API KeyguardManager.requestDismissKeyguard，用一个最小透明 Activity
 *    （DismissKeyguardActivity）去调，调完就 finish，Service 轮询
 *    isKeyguardLocked 确认；上滑手势当兜底，加强（底部边缘 y≈96% 一口气滑到
 *    y≈12.5%，500ms，最多 3 次，起点 x 微调）。每一步都写日志。
 *  - 1.0.28：修 2026-11-09 晚两处误读（真机 events.jsonl 核实，不是猜的）。
 *    (a) 打招呼界面 recycler 是空的（高为 0），下面只有聊天助手 AI 卡片；
 *    兜底启发式把卡片上的“聊天助手”、建议回复（傻女人“晚上好，你名字挺
 *    特别的”、丽人“晚上好呀，还没休息呢”）全当成对方发来的消息上报，助手
 *    误以为她俩回了。改动：extractMessages 在打招呼界面直接返回空，不走
 *    兜底启发式。(b) liu 自己在手机上发的消息服务器看不见——extractAndReport
 *    只上报 in 方向，out 全丢了，所以恩米回“马上”时助手不知道她是在回 liu
 *    问的“怎么还不睡”，误当成答应按摩。改动：extractAndReport 也上报 out
 *    消息；sendText 发完把自己的 out 写进 seenMessages 去重，避免重复上报。
 *  - 1.0.30：修 1.0.29 的 openChat 前置“列表已加载”门（countConversationNameRows）
 *    假报 list_empty（2026-11-12 晚，cmd 496/497/498/501：心若玫瑰、极欲腰王明明
 *    在列表里，openChat 却报 list_empty；紧接着 listConversations 列出 35 人、
 *    send_text 也发成功了——同一部手机、同一联系人，时好时坏）。根因：那道门只数
 *    3 次、约 6 秒，严格认 chatlist_item_tv_name；陌陌刚恢复/还在加载、或 ViewPager
 *    停在“马上聊”页时，数到 0 就直接判死刑，而 listConversations 不设这道门、采样
 *    可达 25 秒，所以它能找到人。改动：先点顶部“消息”子 tab 再数；轮询等 15 秒
 *    （严格行数或宽松行数任一 > 0 即算加载好）；前台不是陌陌时报 not_in_momo 而不是
 *    list_empty；找行时严格认不出再用宽松找行（行内像人名的文本）兜底。
 *  - 1.0.34：修 1.0.30 的门在错 tab 上放行（2026-11-13 13:20 真机核实：好运气
 *    13:16 发来“哈喽～～”，openChat cmd 523/525 却报 scroll_end:scrolled_2；
 *    紧接着 listConversations cmd 524 只列出 9 人——小玉儿、长发姑娘、美味哭
 *    咖啡、山楂丸子、为梦想而努力、蓝桉、过客、友好板栗、英勇喵，真消息列表
 *    （2026-11-12 22:50 seq 5781，35 人，含好运气、心若玫瑰、极欲腰王）里
 *    一个都没有）。根因：那 9 个是“马上聊”推荐行，行内文本满足宽松计数，
 *    门（严格或宽松任一 > 0）就在错 tab 上放行了，openChat 滚到底也找不到
 *    人；listConversations 根本不设门，直接把推荐名当会话发回。改动：门只认
 *    严格行（chatlist_item_tv_name）> 0，宽松数只记日志；切页前先由
 *    ensureMessageTab 验证真在消息列表上（点顶部“消息”子 tab → 重切一次 →
 *    横滑 ViewPager 各一向，每步查严格行），切不对报新错 wrong_tab（不是
 *    list_empty：列表可能根本没在消息页上）；listConversations 同样先过这道
 *    验证再读行，错 tab 时报 wrong_tab、不发错误名单。
 *  - 1.0.37：亮屏保活（liu 2026-11-16 把手机锁改成指纹，助手闲下来屏幕一灭
 *    就锁上，再发消息报 secure_lock_cannot_wake；他观察到一直聊着就不息屏，
 *    让助手加亮屏保活）。改动：陌陌有活动时持一个独立的 SCREEN_DIM_WAKE_LOCK
 *    让屏幕亮着——命令执行完（除 status 轻查询）和新消息通知到达时各 poke
 *    一次；每次 poke 把 5 分钟闲置释放定时器往后推，5 分钟无活动自动放掉，
 *    acquire(10 分钟) 是双保险，绝不会亮一整夜。保活只“维持亮着”不“唤醒”：
 *    屏幕关着或还锁着时 poke 直接返回，不点亮、不解安全锁。另顺带修 1.0.36
 *    的 wrong_tab 遗留：打招呼发完按返回常落在资料页（没有底部消息 tab），
 *    后续 open_chat/list_conversations 报 wrong_tab；现发完返回后验是不是
 *    已在附近列表上，不是、且仍在聊天里或在资料页（只认资料页专属 viewId），
 *    就再按一次返回，最多补按 2 次，每次都重验，验不出就停手不盲按。
 *  - 1.0.38：修 1.0.37 没修到的连发打招呼失败（2026-11-17 真机核实，见
 *    docs/parse-1.0.38.md）。根因：(a) open_nearby_chat 根本不发文字、也不
 *    按返回——dispatch 只调 openNearbyChat，text 参数被忽略，文字要靠随后一条
 *    send_text；2026-11-17 只发 open_nearby_chat 没跟 send_text，助手停在
 *    打招呼界面，下一次 open_nearby_chat 被迫 gotoNearbyPage 重进、名单洗牌、
 *    目标不在屏上（606 成功后 607 报 nearby_peer_not_found，610 成功后 611
 *    同样；且三人根本没收到文字）。现 open_nearby_chat 带文字时一条命令完成
 *    整个打招呼（打开 + 打字发送 + 按返回回附近列表），不带文字时保持老行为。
 *    (b) 1.0.37 的回退循环在“不在聊天也不在资料页”时直接停手、从不验证，
 *    资料页检测一旦漏认就会停在资料页上；且循环结束不做最终确认。现补按上限
 *    2 次改 3 次、每次按完等 1200ms（原 800ms）让页面沉淀；循环结束仍未确认
 *    在列表上时只等列表加载（最多 2.4 秒轮询），不再按返回（在列表上再按会
 *    退到首页）。
 *  - 1.0.40：修助手卡死在“异常用户过滤”子页（2026-11-18 真机核实，见
 *    docs/parse-1.0.40.md）。根因：1.0.34（马上聊）/1.0.36（已折叠）都
 *    是“只认一个错页名”的打法，陌陌子页不止那两个——消息列表里还有
 *    一个“异常账号消息过滤”入口行，点进去是标题“异常用户过滤”的子页，
 *    行也带 chatlist_item_tv_name、没有底部 tab 栏，导航代码认不出它、
 *    退不出来，send_text / list_conversations / list_nearby 全报
 *    wrong_tab / no_nearby_tab。改动：(a) 认过滤页（标题/副标题文本）
 *    并退出来（页内左上返回键，点不动按系统返回，最多 2 次），接进
 *    settleMomo / ensureMessageTab / waitForRealMessageList / backToHome
 *    全部导航入口；(b) 打法换成“肯定式验证 + 通用逃生”：验证只认真列
 *    表的肯定特征（骨架 + 严格行 + 子 tab 选中态），验证不过时最后按
 *    系统返回最多 3 次兜底，而不是一页一页打补丁；(c) 系统入口行
 *    （异常账号消息过滤 / 已折叠消息）不再当成会话行——打开聊天时不匹
 *    配、listConversations 不上报，免得哪天又点进子页。
 *  - 1.0.39：修 list_nearby 只刷出 6 个人（2026-11-17 23:20 liu 亲口问“你怎么
 *    就能刷六个人呢？有的是人”）。根因：listNearby 只读当前屏可见的卡片，从不
 *    滚动——RecyclerView 只渲染屏上那几项，屏上 6 个就只报 6 个，底下还有
 *    的人永远看不到。现 listNearby 改成边滚边收：每屏提取后往下滚一屏再提，
 *    按名字去重（有距离的优先），最多滚 4 屏、最多收 20 人；滚不动或连续
 *    两屏没新人就停。另 selectPeopleNearbyTab 一直报 null（“附近的人”页签
 *    点不到），本次不动它——名单本身已在人列表上，滚就能看到人。
 *  - 1.0.42：安全锁自动解锁（2026-11-19 liu 点的：“助手锁屏用不了就改”）。
 *    根因：ensureAwakeAndUnlocked 见安全锁直接回 secure_lock_cannot_wake，
 *    从没试过——但系统并不允许无障碍服务静默绕过安全锁（AutoInput 的 PIN
 *    解锁只到 KitKat；2026 年的指南也说锁着时点按根本到不了锁屏；本机 1.0.12
 *    的上滑在三星锁屏上两次都没解开）。走得通的是另一条路：Shizuku 特权进程
 *    （shell uid，和电脑上 adb shell 同权）跑 `input` 命令——`adb shell input
 *    text <PIN>` + keyevent 66 在锁屏上输 PIN 是公开验证过的做法，S21 Ultra
 *    上实测通过。改动：PIN 由 liu 在 App 里输、AndroidKeyStore AES/GCM 加密存
 *    本机（Mika 同款模型，失败累计 3 次停用）；安全锁时先试 keyevent 82 叫出
 *    PIN 盘 → input text 输 PIN → keyevent 66 确认，不行再试上滑兜底；新增
 *    `unlock` 命令（测试用），普通命令锁着时也会先自动解锁再执行。Shizuku
 *    需另装、无线调试配对一次（见 docs/parse-1.0.42.md）。
 * 安全红线：不碰密码框、不点支付/购买类节点。例外：1.0.42 的自动解锁只输
 * 系统锁屏自己的 PIN 盘（liu 事先在 App 里输好的 PIN），不碰任何 App 内的
 * 密码框、不碰支付。
 */
class MomoAccessibilityService : AccessibilityService() {

    companion object {
        const val MOMO_PKG = "com.immomo.momo"
        private val PAY_KEYWORDS = listOf("支付", "购买", "充值", "下单", "付款", "确认支付", "陌陌币", "送礼") // 1.0.16：打招呼界面的礼物卡（39/168 陌陌币）是付费的，绝不能点
        private val TIME_RE = Regex("^\\d{1,2}:\\d{2}$")
        private val DATE_WORDS = setOf("昨天", "今天", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日")
        // 陌陌聊天界面的时间戳形如 "11-06 14:26  10.10km"（日期+时间+距离），绝不是消息正文
        private val TIMESTAMP_RE = Regex("^\\d{2}-\\d{2} \\d{1,2}:\\d{2}")
        // ---- 真机 Dump（2026-11-06，和果果的聊天）确认的 viewId ----
        private const val ID_CHAT_USER_NAME = "com.immomo.momo:id/chat_user_name" // 标题，文本如“与果果对话”
        // 打招呼界面（1.0.16，seq 601 实测）：点资料卡“打招呼”后开的不是正规聊天，
        // 而是打招呼专用界面。顶部 chat_greet_head_container 里 chat_greet_name
        // 就是裸名（如“傲雪”），没有“与…对话”；中间 message_chat_recycler_view
        // 是空的（高为 0），下面是聊天助手 AI 卡片和“她的动态”；底部输入框还是
        // message_ed_msgeditor（提示“礼貌地打个招呼...”），左边是礼物按钮
        // input_greet_gift_btn，另有两张礼物卡（39/168 陌陌币，付费，绝不能点）。
        private const val ID_CHAT_GREET_HEAD = "com.immomo.momo:id/chat_greet_head_container"
        private const val ID_CHAT_GREET_NAME = "com.immomo.momo:id/chat_greet_name"
        private const val ID_TIME_DISTANCE = "com.immomo.momo:id/tv_time_distance" // “15分钟前 · 11.58km”，时间和距离
        private const val ID_MSG_RECYCLER = "com.immomo.momo:id/message_chat_recycler_view"
        private const val ID_MSG_TIMESTAMP = "com.immomo.momo:id/message_tv_timestamp" // “11-06 14:26  10.10km”
        private const val ID_MSG_TEXTVIEW = "com.immomo.momo:id/message_tv_layouttextview" // 正文节点（注意：它是 android.view.View，不是 TextView）
        private const val ID_MSG_CONTAINER = "com.immomo.momo:id/message_layout_messagecontainer"
        private const val ID_MSG_AVATAR = "com.immomo.momo:id/message_iv_userphoto"
        private const val ID_MSG_EDITOR = "com.immomo.momo:id/message_ed_msgeditor" // 输入框，提示“请输入消息...”
        private const val ID_BTN_GOTO_AUDIO = "com.immomo.momo:id/message_btn_gotoaudio" // 输入框左侧语音按钮，输入文字后变成发送按钮
        private const val ID_MSG_ROOT = "com.immomo.momo:id/message_root" // 聊天里每条消息的根节点（发送校验按条数数它）
        // 消息列表（1.0.29，真机 Dump seq 4271 实测）：会话 RecyclerView 及其行名字节点。
        // openChat 之前整树搜人名、滚屏找的也是“第一个可滚动容器”，列表刚重载、
        // 或停在“马上聊”页时都会扑空（cmd 459，2026-11-10 18:48：带刺玫瑰明明回过、
        // 有会话行，滚 10 遍还是 peer_not_found:scrolled_10）。1.0.29 起按行找人：
        // 只在该 RecyclerView 的直接子行里认 chatlist_item_tv_name，和
        // listConversations（extractConversationRows）同一套逻辑，那套已证实能找到她。
        private const val ID_CONV_RECYCLER = "com.immomo.momo:id/recyclerview"
        private const val ID_CHATLIST_NAME = "com.immomo.momo:id/chatlist_item_tv_name"
        // 已折叠消息子页（1.0.36，真机 Dump seq 7113 实测，2026-11-14 11:46）：
        // 消息 tab 里的子页，行用的也是 chatlist_item_tv_name，所以 1.0.34
        // “只认严格行”的门在它上面也会放行（cmd 538-542 对恩米报
        // scroll_end:scrolled_2、listConversations 发回 9 个折叠名）。
        // 区分信号：返回键 fold_session_header_back（真消息列表上没有它；
        // 注意真列表里也有一个“已折叠消息”行，但那行没有这个 viewId，
        // 所以文本“已折叠消息”不能当判断信号），且该页没有底部 tab 栏
        // （maintab_layout_chat）和顶部子 tab 栏（tablayout_id）。
        private const val ID_FOLD_BACK = "com.immomo.momo:id/fold_session_header_back"
        private const val ID_FOLD_LIST = "com.immomo.momo:id/fold_session_session_list"
        // 异常用户过滤子页（1.0.40，真机 Dump seq 10632 实测，2026-11-18 15:35）：
        // 消息 tab 里的子页，标题 TextView“异常用户过滤”，副标题
        // “系统对异常用户进行消息拦截，请谨慎交谈”，列表是 listview（不是
        // 会话列表的 recyclerview），行用的也是 chatlist_item_tv_name，
        // 且该页没有底部 tab 栏。标题节点没有专属 viewId，只能认文本。
        // 注意真消息列表里还有一个同名入口行“异常账号消息过滤”，点进去
        // 就是这页——1.0.34（马上聊）/1.0.36（已折叠）那种“只认一个错页
        // 名”的打法拦不住它，见 isOnFilteredPage / escapeFilteredPage。
        private const val FILTER_TITLE = "异常用户过滤"
        private const val FILTER_SUBTITLE_MARK = "异常用户进行消息拦截"
        // 消息列表里的系统入口行（不是真人会话）：点进去是子页（过滤页/
        // 折叠页），打开聊天时绝不能当成会话行点；listConversations 也不应
        // 把它当会话报回（它会出现在 conversations_list 里，seq 10101 实测）。
        private val SYSTEM_ROW_NAMES = setOf("异常账号消息过滤", "已折叠消息")
        private const val ID_MAIN_TAB_CHAT = "com.immomo.momo:id/maintab_layout_chat"
        private const val ID_TAB_LAYOUT = "com.immomo.momo:id/tablayout_id"
        private const val ID_TAB_TITLE = "com.immomo.momo:id/tab_title"
        private const val ID_SPLASH_ROOT = "com.immomo.momo:id/splash_layout_root" // 开屏广告根节点（真机 Dump seq 97）
        private const val ID_SPLASH_SKIP = "com.immomo.momo:id/splash_tv_skip" // 开屏广告“跳过广告”按钮（真机 Dump seq 97）
        // 息屏按需唤醒（1.0.12）：唤醒锁最长持有时间。acquire(timeout) 设上限，
        // 就算出异常、漏放，系统也会自动释放，不会亮一整夜。
        private const val WAKE_TIMEOUT_MS = 120_000L
        // 1.0.37：亮屏保活——liu 2026-11-16 把手机锁改成指纹，助手闲下来屏幕一灭
        // 就锁上，再发消息报 secure_lock_cannot_wake；他观察到一直聊着就不息屏。
        // 做法：陌陌有活动（命令执行 / 新消息通知）时持一个 SCREEN_DIM_WAKE_LOCK
        // 让屏幕亮着，KEEP_ALIVE_IDLE_MS 无活动自动放掉；acquire 上限
        // KEEP_ALIVE_MAX_MS 是双保险，就算释放定时器丢了也不会亮超过 10 分钟。
        private const val KEEP_ALIVE_IDLE_MS = 300_000L
        private const val KEEP_ALIVE_MAX_MS = 600_000L
        // 1.0.35：readChat 整体超时（毫秒）。本体在独立线程跑，调用方最多等这么久；
        // 超时回 read_timeout 并写明卡在哪一步，body 线程抛弃，不堵串行 worker。
        private const val READ_CHAT_TIMEOUT_MS = 90_000L
    }

    private lateinit var worker: Handler
    private lateinit var prefs: Prefs
    private var screenW = 1080
    private var screenH = 2400

    /** 已上报过的消息去重：peer|方向|文本 */
    private val seenMessages = LinkedHashSet<String>()
    private var currentPeer: String? = null

    /** 1.0.35：readChat 步骤追踪（body 线程写、调用方读）：当前卡在哪一步 +
     *  各步已花毫秒（-1 = 还没到/没完成）。超时回执 read_timeout 时把这些写进去，
     *  服务器能直接看到卡在 open/sleep/shot/ocr/parse 哪一步。 */
    @Volatile
    private var readStep = "idle"
    @Volatile
    private var readOpenMs = -1L
    @Volatile
    private var readShotMs = -1L
    @Volatile
    private var readOcrMs = -1L
    @Volatile
    private var readParseMs = -1L

    /** 按需唤醒持有的锁（1.0.12）：只在命令执行期间亮着，发完回执后放掉（见 executeCommand 的 finally）。 */
    private var wakeLock: PowerManager.WakeLock? = null

    /** 亮屏保活持有的锁（1.0.37）：与按需唤醒的 wakeLock 分开——executeCommand 的
     *  finally 会放掉 wakeLock，保活锁必须独立存在，否则命令一完就灭屏。 */
    private var keepAliveLock: PowerManager.WakeLock? = null
    private val keepAliveReleaseRunnable = Runnable { releaseKeepAlive() }

    /** 最近一次窗口状态变化时的 Activity 类名（用于自动学界面的结构签名；主线程写、工作线程读）。 */
    @Volatile
    private var lastActivity: String = ""

    private val extractRunnable = Runnable { extractAndReport() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = Prefs(this)
        val t = HandlerThread("momo-a11y-worker").apply { start() }
        worker = Handler(t.looper)
        val dm = resources.displayMetrics
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        MomoBridge.a11y = this
        MomoBridge.log("无障碍服务已连接")
        MomoBridge.executeCommand = { id, action, params, ack ->
            worker.post { executeCommand(id, action, params, ack) }
        }
    }

    override fun onDestroy() {
        // 1.0.37：服务销毁时放掉保活锁、撤掉释放定时器，别留亮屏。
        if (this::worker.isInitialized) worker.removeCallbacks(keepAliveReleaseRunnable)
        releaseKeepAlive()
        MomoBridge.a11y = null
        MomoBridge.executeCommand = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (event.packageName?.toString() != MOMO_PKG) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                // 记下当前 Activity 类名，供自动学界面的结构签名用
                event.className?.toString()?.let { lastActivity = it }
                // 防抖：1.2 秒内多次变化只处理一次
                worker.removeCallbacks(extractRunnable)
                worker.postDelayed(extractRunnable, 1200)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                // 防抖：1.2 秒内多次变化只处理一次
                worker.removeCallbacks(extractRunnable)
                worker.postDelayed(extractRunnable, 1200)
            }
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                // 兜底：通知监听没开时，从无障碍通知事件里捞一条
                val texts = event.text.joinToString(" ") { it.toString() }
                if (texts.isNotBlank()) {
                    postEvent(JSONObject().apply {
                        put("type", "notification")
                        put("peer", "unknown")
                        put("direction", "in")
                        put("text", texts)
                    })
                }
            }
        }
    }

    // ---------------- 消息读取 ----------------

    private fun extractAndReport() {
        val root = rootInActiveWindow ?: return
        try {
            // 只读陌陌窗口（1.0.5）：防抖 1.2 秒后执行时用户可能已切到别的 App（比如 Muse），
            // 之前没判断包名，把 Muse 聊天文字当成陌陌消息上报过（服务器 inbox seq 100/101
            // 出现过 peer 叫“APK”的假消息，内容其实是发给用户的聊天文字）。
            if (root.packageName?.toString() != MOMO_PKG) return
            // 自动学界面（1.0.3）：不管是不是聊天界面，只要是陌陌的新结构就抓一次发回；
            // 消息列表、附近、个人主页就是这样在用户正常使用时自动到手的。
            maybeAutoDump(root)
            val peer = peerName(root)
            if (peer != null) currentPeer = peer
            val input = findInput(root)
            if (input == null) return // 不在聊天界面
            input.recycle()
            val messages = extractMessages(root, peer)
            for (m in messages) {
                val key = "${peer ?: "?"}|${m.direction}|${m.text}"
                if (seenMessages.add(key)) {
                    if (seenMessages.size > 300) seenMessages.remove(seenMessages.first())
                    // 1.0.28：in 和 out 都上报。之前只报 in，liu 自己在手机上发的
                    // 消息服务器看不见，回话就对不上号（恩米“马上”的教训）。
                    postEvent(JSONObject().apply {
                        put("type", "message")
                        put("peer", peer ?: "unknown")
                        put("direction", m.direction)
                        put("text", m.text)
                    })
                }
            }
        } catch (e: Exception) {
            MomoBridge.log("extract error: ${e.message}")
        } finally {
            root.recycle()
        }
    }

    // ---------------- 自动学界面（1.0.3） ----------------

    /** 陌陌新界面结构只抓一次发回服务器（每个结构签名只抓一次，每天最多 10 次）。
     *  只读不点，用户无感。签名 = 包名 + Activity + 顶层（0~2 层）节点的类名/viewId 集合，
     *  不含任何文本（人名、时间、消息内容天天变，不能进签名，否则同一界面会反复抓）。 */
    private fun maybeAutoDump(root: AccessibilityNodeInfo) {
        if (root.packageName?.toString() != MOMO_PKG) return // 只学陌陌的界面，不抓别的 App
        if (!prefs.autoDumpAllowed()) return
        val sig = screenSignature(root) ?: return
        if (!prefs.markAutoDumpSeen(sig)) return // 这个结构抓过了
        prefs.recordAutoDump()
        val tree = NodeDumper.dump(root, screenW, screenH)
        postEvent(JSONObject().apply {
            put("type", "tree_dump")
            put("peer", currentPeer)
            put("auto", true)
            put("screen_sig", sig)
            put("tree", tree)
        })
        MomoBridge.log("auto-dump $sig nodes=${tree.optInt("node_count")}")
    }

    /** 界面结构签名：SHA-256 前 16 位十六进制。只用类名和 viewId，不用文本。 */
    private fun screenSignature(root: AccessibilityNodeInfo): String? {
        val parts = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 2) return
            val cls = n.className?.toString()?.substringAfterLast('.') ?: ""
            val vid = viewIdOf(n)
            if (cls.isNotEmpty() || vid.isNotEmpty()) parts.add("$cls|$vid")
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c, depth + 1)
                c.recycle()
            }
        }
        walk(root, 0)
        if (parts.isEmpty()) return null
        val raw = "${root.packageName}|$lastActivity|" + parts.sorted().joinToString(",")
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val hash = md.digest(raw.toByteArray(Charsets.UTF_8))
        return hash.take(8).joinToString("") { "%02x".format(it) }
    }

    private data class Msg(val direction: String, val text: String)

    private fun extractMessages(root: AccessibilityNodeInfo, peer: String?): List<Msg> {
        // 首选：按 viewId 在 message_chat_recycler_view 里逐条解析（依据 2026-11-06 真机 Dump）。
        val recycler = findFirst(root) { viewIdOf(it) == ID_MSG_RECYCLER }
        if (recycler != null) {
            try {
                val out = extractFromRecycler(recycler)
                if (out.isNotEmpty()) return out
                // recycler 里一条文本都没解析出来：可能全是图片/语音，或结构变了；
                // 落到兜底启发式再试一次。
            } finally {
                recycler.recycle()
            }
        }
        // 1.0.28：打招呼界面 recycler 是空的（高为 0），下面只有聊天助手 AI 卡片
        // 和“她的动态”——兜底启发式会把卡片上的“聊天助手”、建议回复全当成对方
        // 发来的消息上报（傻女人、丽人就是这么被误认成回了）。该界面根本没有聊
        // 天记录，直接返回空，不上报、不走兜底。
        val greetHead = findFirst(root) { viewIdOf(it) == ID_CHAT_GREET_HEAD }
        if (greetHead != null) {
            greetHead.recycle()
            return emptyList()
        }
        return extractHeuristic(root)
    }

    /** 逐条解析 message_root：时间戳节点只跳过、正文节点取 text/contentDescription、方向看头像/气泡在哪边。 */
    private fun extractFromRecycler(recycler: AccessibilityNodeInfo): List<Msg> {
        val out = mutableListOf<Msg>()
        for (i in 0 until recycler.childCount) {
            val item = recycler.getChild(i) ?: continue
            try {
                parseMessageItem(item)?.let { out.add(it) }
            } finally {
                item.recycle()
            }
        }
        return out
    }

    private fun parseMessageItem(item: AccessibilityNodeInfo): Msg? {
        var text: String? = null
        var avatarCenterX: Int? = null
        var containerCenterX: Int? = null
        fun walk(n: AccessibilityNodeInfo) {
            val vid = viewIdOf(n)
            when (vid) {
                ID_MSG_TEXTVIEW -> {
                    // 正文节点：注意它在 Dump 里是 android.view.View，不是 TextView，
                    // 且 text 为空时看 contentDescription；仍为空则是图片/语音/表情消息。
                    if (text == null) {
                        val t = n.text?.toString()?.trim().orEmpty()
                        val d = n.contentDescription?.toString()?.trim().orEmpty()
                        text = (t.ifEmpty { d }).ifEmpty { null }
                    }
                }
                ID_MSG_AVATAR -> {
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    avatarCenterX = (r.left + r.right) / 2
                }
                ID_MSG_CONTAINER -> {
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    containerCenterX = (r.left + r.right) / 2
                }
                // ID_MSG_TIMESTAMP（“11-06 14:26  10.10km”）：时间戳，直接忽略，绝不当正文。
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c)
                c.recycle()
            }
        }
        walk(item)
        val t = text?.trim().orEmpty()
        // 正文为空（图片/语音/表情消息）：无障碍树里没有文本正文，不编造上报。
        // 对方发来的这类消息由通知监听上报（通知里一般带“[图片]”/语音提示）。
        if (t.isEmpty()) return null
        // 方向：头像在右半边是自己发的，在左半边是对方发的；没头像时看气泡位置。
        val centerX = avatarCenterX ?: containerCenterX ?: return null
        val dir = if (centerX > screenW / 2) "out" else "in"
        return Msg(dir, t)
    }

    /** 兜底启发式：找不到 message_chat_recycler_view 时用（旧逻辑 + 加强的时间戳过滤）。 */
    private fun extractHeuristic(root: AccessibilityNodeInfo): List<Msg> {
        val out = mutableListOf<Msg>()
        // 先找可滚动的消息容器，找不到就用整棵树
        val container = findFirst(root) { it.isScrollable } ?: root
        collectTexts(container, out)
        if (container !== root) container.recycle()
        return out
    }

    private fun collectTexts(node: AccessibilityNodeInfo, out: MutableList<Msg>) {
        val text = node.text?.toString()?.trim() ?: ""
        if (text.isNotEmpty() && node.className?.toString()?.contains("TextView") == true) {
            // 跳过时间戳、日期、标题栏、发送按钮字样；时间戳节点也按 viewId 跳过
            val vid = viewIdOf(node)
            if (vid == ID_MSG_TIMESTAMP || vid == ID_TIME_DISTANCE) {
                // 时间戳/时间距离节点，不当消息
            } else {
                val r = Rect()
                node.getBoundsInScreen(r)
                val looksLikeTime = TIME_RE.matches(text) || DATE_WORDS.contains(text) ||
                    TIMESTAMP_RE.containsMatchIn(text) || text.contains("km") ||
                    text.contains("分钟前") || text.contains("小时前") || text.contains("天前")
                val inTitleBar = r.top < screenH * 0.12
                if (!looksLikeTime && !inTitleBar && text != "发送") {
                    val centerX = (r.left + r.right) / 2
                    val dir = if (centerX > screenW / 2) "out" else "in"
                    out.add(Msg(dir, text))
                }
            }
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            collectTexts(c, out)
            c.recycle()
        }
    }

    /** 取 viewId，个别节点会抛异常，统一吞掉返回空串。 */
    private fun viewIdOf(node: AccessibilityNodeInfo): String {
        return try { node.viewIdResourceName ?: "" } catch (e: Exception) { "" }
    }

    /** 聊天对象名。依据 2026-11-06 真机 Dump：标题栏 chat_user_name 的文本是“与果果对话”，
     *  人名是去掉前后“与”“对话”中间的部分（“果果”）；tv_time_distance（“15分钟前 · 11.58km”）
     *  是时间和距离，不是人名。通知监听上报的 peer 也是裸名，两边一致 openChat 的比对才对得上。 */
    private fun peerName(root: AccessibilityNodeInfo): String? {
        findFirst(root) { viewIdOf(it) == ID_CHAT_USER_NAME }?.let { n ->
            val raw = n.text?.toString()?.trim() ?: ""
            n.recycle()
            return cleanPeerName(raw)
        }
        // 打招呼界面（1.0.16，seq 601）：标题是 chat_greet_name 的裸名“傲雪”，
        // 没有“与…对话”。不认它的话兜底会误把屏幕上飘着的“来自敲敲”推荐卡
        // （知夏）当人名，waitForChat / isInChatNow 永远对不上目标，15 秒一到
        // 就报 nearby_enter_chat_timeout。cleanPeerName 对裸名直接返回原名。
        // 注意：正规聊天一定有 chat_user_name，上面已先认，不会串。
        findFirst(root) { viewIdOf(it) == ID_CHAT_GREET_NAME }?.let { n ->
            val raw = n.text?.toString()?.trim() ?: ""
            n.recycle()
            return cleanPeerName(raw)
        }
        return peerNameHeuristic(root)
    }

    private fun cleanPeerName(raw: String): String? {
        var name = raw.trim()
        if (name.startsWith("与")) name = name.substring(1)
        if (name.endsWith("对话")) name = name.dropLast(2)
        name = name.trim()
        if (name.isEmpty()) return null
        if (name == "陌陌" || name.contains("消息")) return null
        // 排除时间和距离（tv_time_distance 形如“15分钟前 · 11.58km”）
        if (name.contains("km") || name.contains("分钟前") || name.contains("小时前") || name.contains("天前")) return null
        return name
    }

    /** 兜底：顶部 12% 区域内最靠上的非空 TextView，再按同样规则清洗。 */
    private fun peerNameHeuristic(root: AccessibilityNodeInfo): String? {
        var best: String? = null
        var bestTop = Int.MAX_VALUE
        fun walk(n: AccessibilityNodeInfo) {
            val t = n.text?.toString()?.trim() ?: ""
            if (t.isNotEmpty() && n.className?.toString()?.contains("TextView") == true) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.top < screenH * 0.12 && r.top < bestTop && t.length in 1..20) {
                    bestTop = r.top
                    best = t
                }
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c)
                c.recycle()
            }
        }
        walk(root)
        return best?.let { cleanPeerName(it) }
    }

    // ---------------- 节点查找（带回收） ----------------

    /** DFS（只搜子节点，不含 root 本身，避免调用方重复回收 root）。
     *  返回的节点由调用方负责 recycle，沿途其他节点内部回收。 */
    private fun findFirst(root: AccessibilityNodeInfo, pred: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            if (pred(child)) return child
            val found = findFirst(child, pred)
            if (found != null) return found
            child.recycle()
        }
        return null
    }

    private fun isPassword(node: AccessibilityNodeInfo): Boolean {
        val v = node.inputType and InputType.TYPE_MASK_VARIATION
        return v == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            v == InputType.TYPE_NUMBER_VARIATION_PASSWORD
    }

    private fun isPaymentNode(node: AccessibilityNodeInfo): Boolean {
        val t = (node.text?.toString() ?: "") + (node.contentDescription?.toString() ?: "")
        return PAY_KEYWORDS.any { t.contains(it) }
    }

    private fun findInput(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        // 首选：陌陌聊天输入框 message_ed_msgeditor（依据 2026-11-06 真机 Dump）
        findFirst(root) { viewIdOf(it) == ID_MSG_EDITOR }?.let { return it }
        // 兜底：第一个可编辑、非密码框
        return findFirst(root) { it.isEditable && !isPassword(it) }
    }

    // ---------------- 命令执行 ----------------

    // ---------------- 息屏按需唤醒（1.0.12） ----------------

    /**
     * 息屏按需唤醒：命令到达时先把屏幕点亮、把非安全锁解开，再走原来的命令逻辑。
     * 两道门：
     *  1. 屏幕关着 → 没有前台窗口，rootInActiveWindow 是 null，openChat 直接报
     *     no_window。用 SCREEN_DIM_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP 点亮（DIM
     *     档半夜不刺眼，无障碍树跟亮度无关，照样能操作）；acquire(120 秒) 设上限，
     *     出异常系统也会自动释放，不会亮一整夜。点亮后等 800ms，让屏幕和锁屏
     *     界面完全起来再动手，别抢跑（1.0.13）。
     *  2. 屏幕亮但锁着 → 前台窗口是锁屏不是陌陌。锁不安全（滑动/无）时：
     *     主力是透明 Activity 调 requestDismissKeyguard（官方 API，对非安全锁
     *     不用人操作直接解开，1.0.13）；兜底是加强版上滑手势。锁安全（PIN/图案/
     *     密码/指纹）时系统不允许任何 App 静默绕过，回 secure_lock_cannot_wake，
     *     不硬解。
     *     注意：requestDismissKeyguard 的第一个参数是 Activity，Service 里调不了，
     *     所以 1.0.13 加了个最小透明 Activity（DismissKeyguardActivity）专门调它。
     *     1.0.12 只用上滑手势，真机实测两次都没解开三星锁屏（2026-11-07，
     *     keyguard_dismiss_failed），所以手势只留作兜底。
     * 返回 null 表示已就绪；返回错误字符串表示走不通，调用方直接回执失败。
     * 屏幕本来就亮着、没锁时是纯空操作（两次系统调用就返回），不影响原来的流程。
     */
    private fun ensureAwakeAndUnlocked(): String? {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wasOff = !pm.isInteractive
        if (wasOff) {
            val lock = pm.newWakeLock(
                PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "momo-helper:wake"
            )
            lock.acquire(WAKE_TIMEOUT_MS)
            wakeLock = lock
            MomoBridge.log("wake: screen was off, wake lock acquired (dim, 120s)")
            // 1.0.13：点亮后等 800ms，让屏幕和锁屏界面完全起来再动手，别抢跑
            Thread.sleep(800)
        }
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!km.isKeyguardLocked) {
            if (wasOff) MomoBridge.log("wake: screen on, no keyguard")
            return null
        }
        if (km.isKeyguardSecure) {
            // 1.0.42：安全锁不再直接认输——有 PIN + Shizuku 就试自动解锁。
            return tryUnlockSecure(km)
        }
        MomoBridge.log("wake: non-secure keyguard locked (screen was ${if (wasOff) "off" else "on"}), dismissing")
        // 主力：透明 Activity 调 requestDismissKeyguard（1.0.13）
        if (dismissKeyguardViaActivity(km)) return null
        // 兜底：加强版上滑手势（1.0.13），最多 3 次
        repeat(3) { attempt ->
            swipeUpToUnlock(attempt)
            Thread.sleep(800)
            if (!km.isKeyguardLocked) {
                MomoBridge.log("wake: keyguard dismissed by swipe (attempt ${attempt + 1}/3)")
                return null
            }
            MomoBridge.log("wake: swipe attempt ${attempt + 1}/3 did not unlock")
        }
        MomoBridge.log("wake: keyguard dismiss failed (activity + 3 swipes)")
        return "keyguard_dismiss_failed"
    }

    /**
     * 安全锁自动解锁（1.0.42）。前提：liu 已在 App 里输好 PIN（加密存本机），
     * 且 Shizuku 在跑、已授权。解锁走 Shizuku 特权进程的 `input` 命令（shell
     * uid，和电脑上 adb shell input 一样，锁屏上也能输）：
     *  尝试 1：keyevent 82 叫出 PIN 盘 → input text 输 PIN → keyevent 66 确认；
     *  尝试 2（兜底）：上滑 → 输 PIN → 确认（三星有的机型要先上滑才出 PIN 盘）。
     * 成功返回 null（调用方继续走原来的命令）；失败返回错误码。累计 3 次失败
     * 停用自动解锁，等 liu 重新保存 PIN 再开——三星 5 次输错才 30 秒锁定，
     * 3 次留有余量。全程不记 PIN 明文。
     */
    private fun tryUnlockSecure(km: KeyguardManager): String? {
        val pin = PinStore.loadPin(prefs)
        if (pin == null) {
            MomoBridge.log("unlock: secure lock, no PIN saved")
            return "secure_lock_cannot_wake"
        }
        if (prefs.unlockDisabled) {
            MomoBridge.log("unlock: disabled after ${prefs.unlockFailCount} failures")
            return "unlock_disabled_after_failures"
        }
        val problem = ShizukuUnlock.readinessProblem()
        if (problem != null) {
            MomoBridge.log("unlock: shizuku not ready: $problem")
            return problem
        }
        val unlocked = ShizukuUnlock.withService(this) { svc ->
            unlockAttempt(svc, km, pin, useSwipe = false) ||
                unlockAttempt(svc, km, pin, useSwipe = true)
        } ?: false
        if (unlocked) {
            prefs.resetUnlockFails()
            MomoBridge.log("unlock: success")
            return null
        }
        prefs.recordUnlockFail()
        MomoBridge.log("unlock: failed (failCount=${prefs.unlockFailCount})")
        return "unlock_failed"
    }

    /** 一次解锁尝试：叫出 PIN 盘（keyevent 82 或上滑）→ 输 PIN → 确认 → 轮询确认。 */
    private fun unlockAttempt(svc: IUnlockService, km: KeyguardManager, pin: String, useSwipe: Boolean): Boolean {
        try {
            if (useSwipe) {
                val x = (screenW * 0.5f).toInt()
                val y1 = (screenH * 0.85f).toInt()
                val y2 = (screenH * 0.25f).toInt()
                MomoBridge.log("unlock: swipe $x,$y1 -> $x,$y2")
                svc.runInput(arrayOf("swipe", "$x", "$y1", "$x", "$y2"))
                Thread.sleep(1200)
            } else {
                MomoBridge.log("unlock: keyevent 82 (dismiss keyguard)")
                svc.runInput(arrayOf("keyevent", "82"))
                Thread.sleep(1200)
            }
            if (!km.isKeyguardLocked) return true
            val r1 = svc.runInput(arrayOf("text", pin))
            MomoBridge.log("unlock: input text -> $r1")
            Thread.sleep(800)
            val r2 = svc.runInput(arrayOf("keyevent", "66"))
            MomoBridge.log("unlock: keyevent 66 -> $r2")
            repeat(14) {
                Thread.sleep(300)
                if (!km.isKeyguardLocked) return true
            }
            return false
        } catch (e: Exception) {
            MomoBridge.log("unlock: attempt error ${e.message}")
            return false
        }
    }

    /**
     * 主力解开方式（1.0.13）：拉起透明 DismissKeyguardActivity 调
     * requestDismissKeyguard，对非安全锁不用人操作直接解开。Service 里调不了
     * 这个 API（第一个参数必须是 Activity），所以走 Activity。
     * 以 isKeyguardLocked 为 ground truth 轮询确认（回调结果只作诊断）：
     * 每 200ms 查一次，最多等 4 秒；解开了返回 true，否则返回 false 走手势兜底。
     */
    private fun dismissKeyguardViaActivity(km: KeyguardManager): Boolean {
        DismissKeyguardActivity.lastResult = null
        try {
            val intent = Intent(this, DismissKeyguardActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            MomoBridge.log("wake: dismiss activity started")
        } catch (e: Exception) {
            MomoBridge.log("wake: failed to start dismiss activity: ${e.message}")
            return false
        }
        repeat(20) {
            Thread.sleep(200)
            if (!km.isKeyguardLocked) {
                MomoBridge.log("wake: keyguard dismissed by activity (callback=${DismissKeyguardActivity.lastResult})")
                return true
            }
        }
        MomoBridge.log("wake: dismiss activity did not unlock (callback=${DismissKeyguardActivity.lastResult})")
        return false
    }

    /**
     * 锁屏上滑手势（1.0.13 加强，兜底）：从屏幕底部边缘（y≈96% 高，1080x2400
     * 的屏上约 2300）一口气滑到 y≈12.5% 高（约 300），500ms；每次起点 x 微调
     * （中、左 60、右 60），避免同一轨迹反复撞到锁屏的某个死区。
     * 1.0.12 的手势（85%→30%，300ms，2 次）真机两次都没解开三星锁屏。
     */
    private fun swipeUpToUnlock(attempt: Int) {
        val startX = screenW / 2f + (attempt - 1) * 60f
        val path = Path().apply {
            moveTo(startX, screenH * 0.96f)
            lineTo(startX, screenH * 0.125f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 500)
        val dispatched = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(), null, null
        )
        MomoBridge.log("wake: swipe dispatched (attempt ${attempt + 1}/3, x=$startX, dispatched=$dispatched)")
    }

    /** 发完回执后放掉唤醒锁，屏幕按系统超时自动灭。 */
    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
            wakeLock = null
        }
    }

    /**
     * 亮屏保活 poke（1.0.37）：有陌陌活动时调用（命令执行完、或新消息通知到达）。
     * 只“维持亮着”，不“唤醒”：屏幕已关、或还锁着（安全锁/非安全锁都算）时
     * 直接返回，什么都不做——锁屏上亮着屏既发不出去消息又白耗电；点亮和解
     * 锁只走 ensureAwakeAndUnlocked 那条路。屏幕亮着且没锁时，持 DIM 锁让
     * 屏幕不灭，并把 5 分钟闲置释放定时器往后推；5 分钟再无活动就放掉，
     * 屏幕按系统超时正常灭、正常锁。acquire(10 分钟) 是双保险：就算释放
     * 定时器丢了，系统也会在 10 分钟后自动放掉，绝不会亮一整夜。
     * 锁设成非引用计数（setReferenceCounted(false)），重复 acquire 是空操作，
     * 一次 release 即放掉，不会因多次 poke 攒计数放不掉。
     */
    @Synchronized
    fun pokeKeepAlive() {
        if (!this::worker.isInitialized) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isInteractive) return
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (km.isKeyguardLocked) return
        if (keepAliveLock == null) {
            val lock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "momo-helper:keepalive")
            lock.setReferenceCounted(false)
            lock.acquire(KEEP_ALIVE_MAX_MS)
            keepAliveLock = lock
            MomoBridge.log("keepalive: acquired (dim, idle release in 5m)")
        }
        worker.removeCallbacks(keepAliveReleaseRunnable)
        worker.postDelayed(keepAliveReleaseRunnable, KEEP_ALIVE_IDLE_MS)
    }

    /** 亮屏保活释放（1.0.37）：5 分钟无活动后由定时器调；服务销毁时也调。 */
    @Synchronized
    private fun releaseKeepAlive() {
        keepAliveLock?.let {
            if (it.isHeld) it.release()
            keepAliveLock = null
            MomoBridge.log("keepalive: released after 5m idle")
        }
    }

    /** 1.0.55：读本地诊断日志 service_diag.log（F4 续），只取最近 100 行、
     *  再截到 8KB——文件本身上限 64KB，全文塞进 MQTT 回执/事件太重，
     *  分清被杀还是被冻住看最后几十行就够了。空文件回 "no_diag_log"。 */
    private fun readDiagText(): String {
        val text = DiagLog.readAll(this)
        if (text.isBlank()) return "no_diag_log"
        val tail = text.lines().takeLast(100).joinToString("\n")
        return if (tail.length > 8192) tail.takeLast(8192) else tail
    }

    fun executeCommand(id: Int, action: String, params: JSONObject, ack: (Boolean, String) -> Unit) {
        // 1.0.37：唤醒成功才续保活——唤醒失败（比如安全锁）时屏幕关着或锁着，
        // pokeKeepAlive 自己也会因 isInteractive/isKeyguardLocked 返回，但这里
        // 用 wokeOk 再守一道，意图明确。
        var wokeOk = false
        try {
            // 1.0.12：息屏按需唤醒——屏幕关着/锁着时先点亮、解开非安全锁，再走原来的命令。
            // “status”只发事件不读界面，不用点亮屏幕（省得每次状态查询都亮一下屏）。
            // “unlock”自己就是解锁，里面会调 ensureAwakeAndUnlocked，不能在这里先调一遍。
            // 1.0.43：“open_settings”只拉起设置页，锁着也能拉（落在锁屏后，解锁即见），
            // 诊断 MainActivity 用，也豁免——否则锁着时连试都试不了。
            // 唤醒失败直接回执明确错误，不挂起；唤醒锁在 finally 里放掉（见下）。
            if (action != "status" && action != "logs" && action != "read_diag" && action != "unlock" && action != "open_settings") {
                val wakeError = ensureAwakeAndUnlocked()
                if (wakeError != null) {
                    ack(false, wakeError)
                    return
                }
                wokeOk = true
            }
            when (action) {
                "open_chat" -> {
                    val (ok, detail) = openChat(params.optString("peer", ""))
                    ack(ok, detail)
                }
                "open_profile" -> {
                    val (ok, detail) = openProfile()
                    ack(ok, detail)
                }
                // 1.0.8：附近的人 + 消息列表
                "list_nearby" -> {
                    val (ok, detail) = listNearby()
                    ack(ok, detail)
                }
                "open_nearby_chat" -> {
                    val peer = params.optString("peer", "")
                    val text = params.optString("text", "")
                    val (ok, detail) = openNearbyChat(peer)
                    if (!ok) {
                        ack(false, detail)
                    } else if (text.isBlank()) {
                        // 不带文字：保持老行为，只打开打招呼界面。
                        ack(true, detail)
                    } else {
                        // 1.0.38：带文字时一条命令完成整个打招呼（打开 + 打字发送 +
                        // 按返回回附近列表）。此前只打开不发，文字要靠随后一条
                        // send_text；2026-11-17 只发 open_nearby_chat 没跟
                        // send_text，助手停在打招呼界面（1.0.37 的返回逻辑在
                        // sendText 里，根本没跑），下一次 open_nearby_chat 被迫
                        // gotoNearbyPage 重进、名单洗牌、目标不在屏上（606 成功后
                        // 607 报 nearby_peer_not_found）。sendText 发完的返回
                        // 循环会把界面带回附近列表，下一次 open_nearby_chat 就
                        // 不用重进、名单不刷。发失败时回 open_ok_send_failed，
                        // 调用方可用普通 send_text 重试（已在聊天里，走快捷路径）。
                        val (sent, sendDetail) = sendText(peer, text, true)
                        if (sent) ack(true, "$detail:$sendDetail")
                        else ack(false, "open_ok_send_failed:$sendDetail")
                    }
                }
                "list_conversations" -> {
                    val (ok, detail) = listConversations()
                    ack(ok, detail)
                }
                "send_text" -> {
                    val peer = params.optString("peer", "")
                    val text = params.optString("text", "")
                    val (ok, detail) = sendText(peer, text, false)
                    ack(ok, detail)
                }
                "dump_tree" -> {
                    val root = rootInActiveWindow
                    val tree = NodeDumper.dump(root, screenW, screenH)
                    root?.recycle()
                    postEvent(JSONObject().apply {
                        put("type", "tree_dump")
                        put("peer", currentPeer)
                        put("tree", tree)
                    })
                    ack(true, "dumped ${tree.optInt("node_count")} nodes")
                }
                // 1.0.31：读屏——打开指定人的聊天，截屏 + OCR 读出消息文字。
                // 陌陌聊天文字不在无障碍树里，liu 自己打字发的消息只能靠这条路看到。
                "read_chat" -> {
                    val (ok, detail) = readChat(params.optString("peer", ""))
                    ack(ok, detail)
                }
                "status" -> {
                    // 1.0.42：status 里带上自动解锁的就绪状态，服务器上不用发命令就能看。
                    // 1.0.55：再带上 service_diag.log 最近内容（diag 字段）——
                    // status 本来就在中继白名单里，装上就能从服务器读诊断日志，
                    // 不用等中继改白名单。
                    val unlockState = when {
                        !prefs.lockPinSet -> "pin_not_set"
                        prefs.unlockDisabled -> "unlock_disabled"
                        else -> ShizukuUnlock.readinessProblem() ?: "unlock_ready"
                    }
                    postEvent(JSONObject().apply {
                        put("type", "status")
                        put("detail", "a11y_on=true current_peer=$currentPeer unlock=$unlockState")
                        put("diag", readDiagText())
                    })
                    ack(true, "ok")
                }
                // 1.0.47：远程拉最近日志（诊断用——MomoBridge.log 只写手机本地，
                // 服务器看不见；出了问题不用等新版就能在服务器上看到最近 15 行）。
                // 不走唤醒/解锁（上面已排除），锁着也能拉。
                "logs" -> {
                    val lines = MomoBridge.recentLogs().takeLast(15).joinToString("\n")
                    ack(true, lines.ifEmpty { "no_logs" })
                }
                // 1.0.55：读本地诊断日志 service_diag.log（F4 续）。logs 读的是
                // 内存里的 MomoBridge.log（200 条，进程一死就没了）；service_diag.log
                // 是写在文件里的，记 onCreate/onDestroy/onTaskRemoved/自检闹钟，
                // 进程死了也能事后取证，分清被杀还是被冻住。
                // 注意：中继 /api/muse/command 的白名单目前没有 read_diag
                // （logs 也不在），要当中继加了白名单才能直接发这个动作；
                // 在此之前走 status 回执里的 diag 字段读（status 已在白名单里）。
                // 不走唤醒/解锁（上面已排除），锁着也能拉；只读文件不动界面。
                "read_diag" -> {
                    ack(true, readDiagText())
                }
                // 1.0.43：远程拉起设置页（诊断 MainActivity 用——1.0.42 上线后
                // 点图标闪退，远程拉一次就知道打不打得开）。从 Service 拉
                // Activity 必须带 FLAG_ACTIVITY_NEW_TASK；锁着时也能拉
                // （落在锁屏后，解锁即见）。拉起本身不读界面、不动陌陌。
                "open_settings" -> {
                    try {
                        val intent = Intent(this, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(intent)
                        ack(true, "settings_opened")
                    } catch (t: Throwable) {
                        MomoBridge.log("open_settings failed: ${t.message}")
                        ack(false, "open_settings_failed: ${t.message}")
                    }
                }
                // 1.0.41：收起陌陌——不聊的时候把陌陌送回桌面，别让它一直占着
                // 前台耗电（liu 2026-11-18 晚点的：“你不聊了，你就把默默收回去啊，
                // 你放在那儿，它也会吸电啊”）。锁检查在上面已经做了：锁着直接回
                // secure_lock_cannot_wake，不挂起；陌陌已在后台时按 Home 也是无害
                // 的（就是回桌面）。退出前先放掉亮屏保活，否则保活锁还会把屏幕
                // 撑亮 5 分钟；finally 里也不再给 home 续保活（见下）。不加自动
                // 闲置回桌面的逻辑——父代理聊完显式调 home。
                "home" -> {
                    releaseKeepAlive()
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    Thread.sleep(800)
                    ack(true, "home")
                }
                // 1.0.42：单独解锁（测试用）。ensureAwakeAndUnlocked 里安全锁会走
                // 自动解锁；已经解锁时它直接返回 null。失败回具体原因（见
                // tryUnlockSecure）：secure_lock_cannot_wake（没存 PIN）、
                // shizuku_not_running / shizuku_no_permission、
                // unlock_disabled_after_failures、unlock_failed。
                "unlock" -> {
                    val err = ensureAwakeAndUnlocked()
                    if (err == null) {
                        wokeOk = true
                        ack(true, "unlocked")
                    } else {
                        ack(false, err)
                    }
                }
                else -> ack(false, "unknown_action")
            }
        } catch (t: Throwable) {
            // 1.0.15：接 Throwable，不只接 Exception——StackOverflowError 等
            // Error 也会杀掉工作线程，必须回错误码而不是让线程死掉。
            MomoBridge.log("execute $action error: ${t.message}")
            ack(false, "error: ${t.message}")
        } finally {
            // 1.0.12：发完回执后放掉唤醒锁，屏幕按系统超时自动灭。1.0.10 的发完按
            // Home 配合得很好（回到主屏幕再灭屏）。acquire(120 秒) 是双保险，就算
            // 这里漏放也不会亮一整夜。
            releaseWakeLock()
            // 1.0.37：亮屏保活——命令走完后若屏还亮着、没锁，续 5 分钟亮屏，
            // 让接下来几分钟的回话/再发不用重新点亮；5 分钟无活动自动放掉。
            // “status”是轻查询、不算陌陌活动，不续（省得状态查询也续亮屏）。
            // 1.0.41：“home”也不续——刚把陌陌送回桌面，续了保活等于白送，
            // 屏幕还得再亮 5 分钟。
            if (wokeOk && action != "status" && action != "home") pokeKeepAlive()
        }
    }

    /** 是否已经在与某人的聊天里（1.0.7 快捷路径）：当前前台窗口是陌陌，且标题栏
     *  chat_user_name 是“与<peer>对话”。命中时 sendText 直接跳过 openChat 去打字，
     *  省掉拉起/安顿/滚动的几秒到十几秒。注意：只读标题，不走“只读陌陌窗口”的
     *  事件上报逻辑，这里本来就是在判断当前窗口。
     *  1.0.16：只认标题不够——资料页也可能带人名；必须同时有输入框才算“在聊
     *  天里”（打招呼界面：chat_greet_name + message_ed_msgeditor，见 peerName）。
     *  没输入框时宁可走 openChat（它会自己找人），也别误判已在聊天里然后报 no_input。 */
    private fun isInChat(peer: String): Boolean {
        val root = rootInActiveWindow ?: return false
        try {
            if (root.packageName?.toString() != MOMO_PKG) return false
            return findInput(root) != null && peerName(root) == peer
        } finally {
            root.recycle()
        }
    }

    /** 打开与某人的聊天。返回 (是否确认进入, 步骤明细)，明细供服务器端判断哪一步出问题。
     *  注意：手头没有真实的消息列表树，下面的匹配/滚动/轮询都是按常规 Android 界面做的推断，
     *  没在真机列表上验证过（见 docs/parse-1.0.3.md）。 */
    private fun openChat(peer: String): Pair<Boolean, String> {
        if (peer.isBlank()) return false to "empty_peer"
        // 已经在目标聊天里？（只认陌陌窗口，别把别的 App 的输入框当成聊天）
        rootInActiveWindow?.let { root ->
            val isChat = root.packageName?.toString() == MOMO_PKG &&
                findInput(root) != null && peerName(root) == peer
            root.recycle()
            if (isChat) return true to "already_in_chat"
        }
        // 1.0.29：陌陌已在前台就别再 startActivity——每次拉起都会重载消息列表，
        // 列表还在加载时找行、滚屏都会扑空（cmd 458/459，2026-11-10 18:46-18:48：
        // 手机刚重连，458 直接报 no_window，459 滚 10 遍没找着人；1.0.26 在
        // launchAndSettle 里已有同样教训：已在前台就跳过拉起）。只有不在陌陌里才拉起。
        var alreadyInMomo = false
        rootInActiveWindow?.let { r ->
            alreadyInMomo = r.packageName?.toString() == MOMO_PKG
            r.recycle()
        }
        var launchDialog = "no_launch_dialog"
        if (!alreadyInMomo) {
            // 拉起陌陌
            val intent = packageManager.getLaunchIntentForPackage(MOMO_PKG) ?: return false to "no_momo_intent"
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            Thread.sleep(1500)
            // 1.0.6：先处理系统“打开应用”确认弹窗（勾“总是允许”再点“打开”），再安顿界面——
            // 1.0.5 里 settleMomo 的返回键会把弹窗关掉，陌陌打不开（真机 Dump seq 127）。
            // 后面所有 detail 都带上弹窗处理结果（launch_dialog_handled / no_launch_dialog / 失败原因），
            // 服务器端一眼能看到这一步是否走了。
            launchDialog = handleLaunchDialog()
        }
        fun ret(ok: Boolean, d: String): Pair<Boolean, String> = ok to "$launchDialog:$d"
        // 安顿界面（1.0.5）：消开屏广告、退出非目标聊天，落到消息列表再开始找人。
        // 依据 2026-11-06 真机 Dump：seq 97 陌陌启动先出开屏广告（跳过广告按钮）；
        // seq 98 启动后直接回到上次的果果聊天，不是消息列表——在聊天界面里找人名、
        // 找“消息”标签、滚动都找不到，之前 Lisa 就是这么报 scroll_end:peer_not_found 的。
        val (settled, settleDetail) = settleMomo(peer)
        if (!settled) return ret(false, "settle_failed:$settleDetail")
        if (settleDetail == "already_in_chat") return ret(true, "already_in_chat")
        // 1.0.34：先确保真停在“消息”列表上，再轮询等加载。1.0.30 的门（严格或
        // 宽松任一 > 0）在错 tab 上也放行——马上聊推荐行满足宽松计数，openChat
        // 就在错列表上滚到底（2026-11-13 13:20，cmd 523/525 对好运气报
        // scroll_end:scrolled_2）。ensureMessageTab 只认严格行
        // （chatlist_item_tv_name），切不对报 wrong_tab；门也只认严格行 > 0，
        // 宽松数只记日志。等满 15 秒严格仍为 0 也不往下找——要么还在加载、要么
        // 不在消息页上，报 wrong_tab，别把“不在消息页上”说成 list_empty；
        // 前台不是陌陌时报 not_in_momo。
        // 1.0.36：只认严格行还不够——折叠页的行也带 chatlist_item_tv_name
        // （seq 7113 实测，cmd 538-542 对恩米又报 scroll_end:scrolled_2）。
        // ensureMessageTab 现先退折叠页，再验骨架（底部 tab + 顶部 tablayout）
        // 和子 tab 选中态；countConversationNameRows 在折叠页/无骨架时直接记 0，
        // 门在这里也认不出错页上的行。
        val tab = ensureMessageTab()
        if (tab != "ok") return ret(false, tab)
        val gate = waitForConversationList(15000)
        if (gate.strictRows == 0) {
            if (!gate.inMomo) return ret(false, "not_in_momo")
            return ret(false, "wrong_tab")
        }
        MomoBridge.log("openChat gate: strict=${gate.strictRows} lenient=${gate.lenientRows} inMomo=${gate.inMomo}")
        // 1.0.9：先把消息列表滚回顶部再找人。真机 Dump seq 270 证实：发完消息按返回回到的
        // 列表停在底部（全是 7 月旧会话），要找的人都在顶部；1.0.8 只会往下滚，列表一旦
        // 被滚到底，后面的人就永远找不到了（peer_not_found:scrolled_3 级联）。
        scrollListToTop()
        var detail = "peer_not_found"
        // 1.0.27：最多 11 轮：第 0 轮先找人、找不到就点“消息”标签；之后每轮滚一屏再找，最多滚 10 次。
        // liu 2026-11-09 23:28 纠正：傻女人、丽人回了消息却回不出去，openChat 只滚 3 次就报
        // peer_not_found:scrolled_3，消息列表人一多、要找的人在下面就永远找不着。改成滚 10 次。
        // 1.0.29：每轮先按行找（findConversationRow：只在会话 RecyclerView 的直接子行里
        // 认 chatlist_item_tv_name）；只有列表本身找不到时才回退到整树搜（findPeerRow）。
        // 滚屏后校验进度：滚完第一行名字没变，说明滚的不是会话列表（或列表没动），
        // 直接报 scroll_no_progress，别再白滚 9 轮。
        var prevFirstRow: String? = null
        var prevScrolled = false
        fun tryOpenRow(row: AccessibilityNodeInfo, hitDetailBase: String): Pair<Boolean, String> {
            val target = if (row.isClickable) row else findClickableParent(row)
            if (target == null) {
                row.recycle()
                return ret(false, "${hitDetailBase}_no_clickable_parent")
            }
            val hitDetail = hitDetailBase + if (target === row) "" else "_parent"
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (target !== row) target.recycle()
            row.recycle()
            // 点进去后轮询确认，最长 12 秒（1.0.9：8 秒放宽到 12 秒，不用固定 1.5 秒死等）
            if (waitForChat(peer, 12000)) return ret(true, hitDetail)
            // 1.0.9：超时不要立刻失败——可能只是界面切换慢/有遮挡层：先按一次返回
            // （关掉可能盖在聊天上的中间层），再复查一次是否已在目标聊天里；
            // 在就返回成功，否则再报 enter_chat_timeout。
            performGlobalAction(GLOBAL_ACTION_BACK)
            Thread.sleep(800)
            if (isInChat(peer)) return ret(true, "$hitDetail:back_recheck_in_chat")
            return ret(false, "enter_chat_timeout:$hitDetail")
        }
        for (round in 0..10) {
            val root = rootInActiveWindow ?: return ret(false, "no_window")
            try {
                if (findInput(root) != null && peerName(root) == peer) return ret(true, "already_in_chat")
                val search = findConversationRow(root, peer)
                if (search.row != null) {
                    return tryOpenRow(search.row, search.how)
                }
                // 1.0.30：严格找行没找着、但列表在（how 不是 no_list）时，用宽松找行
                // 再试一次——行名字 viewId 可能对不上（布局变了/名字节点还没绑定），
                // 但行内像人名的文本还在；找着就直接打开，别白滚 10 轮。
                if (search.how != "no_list") {
                    val (lenientRow, lenientHow) = findConversationRowLenient(root, peer)
                    if (lenientRow != null) {
                        return tryOpenRow(lenientRow, lenientHow)
                    }
                }
                if (search.how == "no_list") {
                    // 列表本身找不到（非常规布局）：回退到整树搜（老办法）
                    val (row2, how2) = findPeerRow(root, peer)
                    if (row2 != null) {
                        return tryOpenRow(row2, "tree_row_$how2")
                    }
                }
                // 滚屏进度校验：上一轮滚过、但本屏第一行名字没变 → 滚的不是会话列表
                if (prevScrolled && search.firstRow != null && search.firstRow == prevFirstRow) {
                    return ret(false, "scroll_no_progress:$detail")
                }
                if (round == 0) {
                    // 没找到人：先点底部“消息”标签再找（可能正停在“附近”等别的 tab 上）
                    val tabDetail = clickMessageTab()
                    if (tabDetail != null) {
                        detail = tabDetail
                        Thread.sleep(1200)
                        continue
                    }
                    // 没找到“消息”标签：可能已经在消息列表上，直接往下滚
                }
                if (round < 10) {
                    if (scrollListForward(root)) {
                        detail = "scrolled_${round + 1}"
                        prevFirstRow = search.firstRow
                        prevScrolled = true
                        Thread.sleep(1200)
                        continue
                    }
                    return ret(false, "scroll_end:$detail")
                }
            } finally {
                root.recycle()
            }
        }
        return ret(false, "peer_not_found:$detail")
    }

    /** 读屏（1.0.31 新能力）：打开指定人的聊天，截屏 + OCR 读出消息文字。
     *  陌陌聊天文字不在无障碍树里，liu 自己打字发的消息只能靠这条路看到。
     *  流程：openChat（复用 1.0.30）→ 等聊天页安顿 → takeScreenshot → 转软件位图
     *  → ML Kit OCR → ChatOcr.parseMessages 解析成消息 → 发 chat_read 事件。
     *  截屏或 OCR 不可用时返回明确的失败原因，不假装成功。
     *  1.0.33：OCR 改走 recognizeWithTimeout（60 秒超时，超时报 ocr_timeout，
     *  不无限期挂起；认之前先把图缩到最宽 900px）。各步耗时记进日志、chat_read
     *  事件和回执，方便定位慢在哪一步。
     *  1.0.35：本体改名 readChatBody，在独立 daemon 线程上跑；外层 readChat
     *  最多等 90 秒，超时回 read_timeout 并写明卡在哪一步（open/sleep/shot/
     *  ocr/parse），body 线程抛弃、下次起新线程。旧版直接在串行 a11y 工作线程
     *  上跑，takeScreenshot(...) 调用本身一旦堵住，15 秒 latch 和 60 秒 OCR
     *  超时都等不到，整个工作线程 wedged，后面的命令全堵死（cmd 520/521/530
     *  各发 4 次从未回执）。每步另发 diag 事件到服务器（MomoBridge.postDiag，
     *  经 MQTT，断线缓存补发），log() 只到本地界面、服务器看不见。 */
    private fun readChat(peer: String): Pair<Boolean, String> {
        if (peer.isBlank()) return false to "empty_peer"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return false to "screenshot_unsupported:api<30"
        }
        readStep = "start"
        readOpenMs = -1L
        readShotMs = -1L
        readOcrMs = -1L
        readParseMs = -1L
        val t0 = SystemClock.elapsedRealtime()
        val result = java.util.concurrent.atomic.AtomicReference<Pair<Boolean, String>>()
        val done = CountDownLatch(1)
        Thread({
            try {
                result.set(readChatBody(peer))
            } catch (th: Throwable) {
                result.set(false to "read_body_error:${th.message}")
            } finally {
                done.countDown()
            }
        }, "read-chat-body").apply { isDaemon = true; start() }
        val finished = done.await(READ_CHAT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val total = SystemClock.elapsedRealtime() - t0
        if (!finished) {
            val detail = "stuck_at=$readStep open=${readOpenMs}ms shot=${readShotMs}ms " +
                "ocr=${readOcrMs}ms parse=${readParseMs}ms total=${total}ms"
            MomoBridge.postDiag("read_timeout", peer, detail)
            MomoBridge.log("readChat $peer TIMEOUT $detail (body thread abandoned)")
            return false to "read_timeout:$detail"
        }
        val res = result.get() ?: (false to "read_chat_no_result")
        MomoBridge.postDiag("read_done", peer, "ok=${res.first} detail=${res.second} total=${total}ms")
        return res
    }

    /** readChat 本体（见上）：在独立线程上跑。步骤用 readStep/read*Ms 追踪，
     *  关键节点发 diag 事件到服务器。 */
    private fun readChatBody(peer: String): Pair<Boolean, String> {
        val t0 = SystemClock.elapsedRealtime()
        MomoBridge.postDiag("read_start", peer, "")
        readStep = "open"
        val (opened, openDetail) = openChat(peer)
        val tOpen = SystemClock.elapsedRealtime() - t0
        readOpenMs = tOpen
        MomoBridge.postDiag("open_done", peer, "opened=$opened detail=$openDetail open=${tOpen}ms")
        if (!opened) return false to openDetail
        readStep = "sleep"
        Thread.sleep(900)
        val t1 = SystemClock.elapsedRealtime()
        readStep = "shot"
        MomoBridge.postDiag("shot_start", peer, "")
        val (bitmap, shotError) = takeScreenshotBitmap()
        val tShot = SystemClock.elapsedRealtime() - t1
        readShotMs = tShot
        MomoBridge.postDiag("shot_done", peer, "ok=${bitmap != null} error=$shotError shot=${tShot}ms")
        if (bitmap == null) return false to (shotError ?: "screenshot_failed")
        return try {
            val t2 = SystemClock.elapsedRealtime()
            readStep = "ocr"
            MomoBridge.postDiag("ocr_start", peer, "")
            val (words, ocrError) = ChatOcr.recognizeWithTimeout(bitmap, applicationContext)
            val tOcr = SystemClock.elapsedRealtime() - t2
            readOcrMs = tOcr
            MomoBridge.postDiag("ocr_done", peer, "error=$ocrError ocr=${tOcr}ms words=${words.size}")
            if (ocrError != null) {
                val total = SystemClock.elapsedRealtime() - t0
                MomoBridge.log(
                    "readChat $peer timings open=${tOpen}ms shot=${tShot}ms " +
                        "ocr=${tOcr}ms total=${total}ms error=$ocrError"
                )
                false to "$ocrError (open=${tOpen}ms shot=${tShot}ms ocr=${tOcr}ms)"
            } else {
                val t3 = SystemClock.elapsedRealtime()
                readStep = "parse"
                val messages = ChatOcr.parseMessages(words, screenW, screenH, peer)
                val tParse = SystemClock.elapsedRealtime() - t3
                readParseMs = tParse
                MomoBridge.postDiag("parse_done", peer, "messages=${messages.size} parse=${tParse}ms")
                val total = SystemClock.elapsedRealtime() - t0
                MomoBridge.log(
                    "readChat $peer timings open=${tOpen}ms shot=${tShot}ms " +
                        "ocr=${tOcr}ms parse=${tParse}ms total=${total}ms messages=${messages.size}"
                )
                postEvent(JSONObject().apply {
                    put("type", "chat_read")
                    put("peer", peer)
                    put("messages", JSONArray().apply {
                        for (m in messages) {
                            put(JSONObject().apply {
                                put("direction", m.direction)
                                put("text", m.text)
                                put("time", m.time)
                                put("confidence", m.confidence)
                            })
                        }
                    })
                    put("count", messages.size)
                    put("timings", JSONObject().apply {
                        put("open_ms", tOpen)
                        put("shot_ms", tShot)
                        put("ocr_ms", tOcr)
                        put("parse_ms", tParse)
                        put("total_ms", total)
                    })
                })
                true to "read_chat:${messages.size} messages " +
                    "(open=${tOpen}ms shot=${tShot}ms ocr=${tOcr}ms parse=${tParse}ms)"
            }
        } finally {
            try { bitmap.recycle() } catch (e: Exception) { }
        }
    }

    /** 截当前屏。takeScreenshot 是 API 30+ 的无障碍服务接口，回调是异步的，
     *  这里用 CountDownLatch 等 15 秒。注意：API 34 的 ScreenshotResult 没有
     *  getBitmap()，只有 getHardwareBuffer()，要用 Bitmap.wrapHardwareBuffer
     *  包成硬件位图，再 copy 成 ARGB_8888 软件位图给 ML Kit 读像素。 */
    private fun takeScreenshotBitmap(): Pair<Bitmap?, String?> {
        val latch = CountDownLatch(1)
        var resultBitmap: Bitmap? = null
        var error: String? = null
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                java.util.concurrent.Executor { it.run() },
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        val hardwareBuffer = try { screenshot.hardwareBuffer } catch (t: Throwable) { null }
                        if (hardwareBuffer == null) {
                            error = "screenshot_no_buffer"
                            latch.countDown()
                            return
                        }
                        var hwBitmap: Bitmap? = null
                        try {
                            hwBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
                            if (hwBitmap == null) {
                                error = "screenshot_wrap_failed"
                            } else {
                                val sw = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                if (sw != null) {
                                    resultBitmap = sw
                                } else {
                                    error = "screenshot_convert_failed:copy_null"
                                }
                            }
                        } catch (t: Throwable) {
                            error = "screenshot_convert_failed:${t.message}"
                        } finally {
                            try { hwBitmap?.recycle() } catch (e: Exception) { }
                            try { hardwareBuffer.close() } catch (e: Exception) { }
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        error = "screenshot_failed:$errorCode"
                        latch.countDown()
                    }
                }
            )
        } catch (t: Throwable) {
            return null to "screenshot_error:${t.message}"
        }
        val ok = latch.await(15, TimeUnit.SECONDS)
        if (!ok) return null to "screenshot_timeout"
        if (error != null) return null to error
        if (resultBitmap == null) return null to "screenshot_empty"
        return resultBitmap to null
    }

    /** 系统“打开应用”确认弹窗处理（1.0.6）：用 startActivity 拉起陌陌时，Android 会弹一个
     *  系统弹窗（包名 android，不是陌陌）：“陌陌助手 想要打开 MOMO陌陌 应用程序。”，
     *  带“总是允许”勾选框和“打开”按钮。1.0.5 没处理它，settleMomo 的返回键把它关掉了，
     *  陌陌一直没打开，openChat 报 settle_failed:settle_timeout（真机 Dump seq 127）。
     *  做法：先勾“总是允许”（以后不再弹），再点“打开”，等 2 秒让陌陌回到前台。
     *  没弹窗返回 no_launch_dialog；弹窗出现得慢时重试一次（最多再等约 1 秒）。
     *  注意：这个弹窗在 android 包，不在陌陌窗口——不能走 extractAndReport 的
     *  “只读陌陌窗口”逻辑，直接读 rootInActiveWindow。 */
    private fun handleLaunchDialog(): String {
        repeat(2) { attempt ->
            val root = rootInActiveWindow
            if (root != null) {
                try {
                    val res = handleLaunchDialogOnce(root)
                    if (res != "no_launch_dialog") return res
                } finally {
                    root.recycle()
                }
            }
            if (attempt == 0) Thread.sleep(1000)
        }
        return "no_launch_dialog"
    }

    /** 单次检查并处理启动确认弹窗。返回 launch_dialog_handled / no_launch_dialog / 失败原因。 */
    private fun handleLaunchDialogOnce(root: AccessibilityNodeInfo): String {
        if (root.packageName?.toString() != "android") return "no_launch_dialog"
        // 检测：有“打开”按钮（android:id/button1）或“想要打开”文字
        val probe = findFirst(root) { n ->
            (viewIdOf(n) == "android:id/button1" && (n.text?.toString() ?: "") == "打开") ||
                (n.text?.toString() ?: "").contains("想要打开")
        } ?: return "no_launch_dialog"
        probe.recycle()
        // 先勾“总是允许”（已勾上就不再点），以后不再弹这个确认
        val checkbox = findFirst(root) { n ->
            n.className?.toString()?.contains("CheckBox") == true &&
                (n.text?.toString() ?: "") == "总是允许"
        }
        var alwaysAllow = "no_checkbox"
        if (checkbox != null) {
            try {
                if (!checkbox.isChecked) checkbox.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                alwaysAllow = "checked"
            } finally {
                checkbox.recycle()
            }
        }
        MomoBridge.log("launch dialog: always-allow $alwaysAllow")
        // 再点“打开”（勾选框后重新找一次，避免节点过期）
        val btn = findFirst(root) { n ->
            viewIdOf(n) == "android:id/button1" && (n.text?.toString() ?: "") == "打开"
        } ?: findFirst(root) { n ->
            (n.text?.toString() ?: "") == "打开" && n.isClickable
        } ?: return "launch_dialog_no_open_button"
        val target = if (btn.isClickable) btn else findClickableParent(btn)
        if (target == null) {
            btn.recycle()
            return "launch_dialog_open_no_clickable"
        }
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (target !== btn) target.recycle()
        btn.recycle()
        MomoBridge.log("launch dialog: tapped open")
        Thread.sleep(2000)
        return "launch_dialog_handled"
    }

    /** 开屏广告处理（1.0.5）：找到“跳过广告”按钮（viewId splash_tv_skip 或文本“跳过广告”）
     *  就点掉并返回 true；没有广告返回 false。依据 2026-11-06 真机 Dump seq 97。 */
    private fun dismissSplash(root: AccessibilityNodeInfo): Boolean {
        val skip = findFirst(root) { n ->
            viewIdOf(n) == ID_SPLASH_SKIP || n.text?.toString() == "跳过广告"
        } ?: return false
        val target = if (skip.isClickable) skip else findClickableParent(skip)
        if (target == null) {
            skip.recycle()
            return false
        }
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (target !== skip) target.recycle()
        skip.recycle()
        return true
    }

    /** 启动陌陌后的安顿（1.0.5）：消开屏广告；若停在某个聊天里则按返回键退回主界面
     *  （消息列表）；若已在目标聊天里直接返回 already_in_chat；若退出了陌陌则重新拉起。
     *  最多安顿 5 轮，返回 (是否安顿好, 明细)。
     *  依据 2026-11-06 真机 Dump seq 97（开屏广告）/ seq 98（启动后直接回到上次的果果聊天）。 */
    private fun settleMomo(peer: String?): Pair<Boolean, String> {
        for (i in 0 until 5) {
            val root = rootInActiveWindow ?: return false to "no_window"
            var done = true
            var detail = "settled"
            try {
                if (root.packageName?.toString() != MOMO_PKG) {
                    // 按返回键退出陌陌了：重新拉起再安顿
                    val intent = packageManager.getLaunchIntentForPackage(MOMO_PKG)
                        ?: return false to "no_momo_intent"
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                    done = false
                    detail = "relaunched"
                } else if (dismissSplash(root)) {
                    done = false
                    detail = "splash_dismissed"
                } else {
                    val input = findInput(root)
                    if (input != null) {
                        val cur = peerName(root)
                        input.recycle()
                        if (peer != null && cur == peer) return true to "already_in_chat"
                        // 在别的聊天里（或认不出人名）：按返回键退到消息列表
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        done = false
                        detail = "back_from_chat:${cur ?: "?"}"
                    } else if (isOnFilteredPage(root) || isOnFoldedPage(root)) {
                        // 1.0.40：陌陌恢复到了上次停的子页（过滤页/折叠页）上——
                        // 没有输入框，旧逻辑会直接当“已安顿”返回，后面
                        // ensureMessageTab 再报 wrong_tab。先退出来再安顿。
                        done = false
                        detail = "escape_subpage"
                        if (isOnFilteredPage(root)) escapeFilteredPage()
                        else escapeFoldedPage()
                    }
                }
            } finally {
                root.recycle()
            }
            if (done) return true to detail
            Thread.sleep(1500)
        }
        return false to "settle_timeout"
    }

    /** 在当前界面找某人的会话行：精确文本 → 文本包含人名 → contentDescription 含人名。
     *  返回 (节点, 匹配方式 exact/contains/desc)，调用方负责 recycle 节点。
     *  1.0.40：系统入口行（异常账号消息过滤 / 已折叠消息）不是会话，永远不
     *  匹配——点进去是子页，助手会在里面卡住（2026-11-18 过滤页卡死）。 */
    private fun findPeerRow(root: AccessibilityNodeInfo, peer: String): Pair<AccessibilityNodeInfo?, String> {
        if (SYSTEM_ROW_NAMES.contains(normalizeName(peer))) return null to "system_row"
        findFirst(root) { n -> n.text?.toString() == peer && !isPaymentNode(n) }
            ?.let { return it to "exact" }
        // 文本包含人名（比如名字和时间拼在一个节点里）；限长防误伤大段文字
        findFirst(root) { n ->
            val t = n.text?.toString() ?: ""
            t.contains(peer) && t.length <= peer.length + 20 && !isPaymentNode(n)
        }?.let { return it to "contains" }
        findFirst(root) { n ->
            (n.contentDescription?.toString() ?: "").contains(peer) && !isPaymentNode(n)
        }?.let { return it to "desc" }
        return null to ""
    }

    /** 人名归一化（1.0.29）：去不可见字符（\ufeff、零宽空格、不间断空格）再 trim，
     *  两边都干净才能对上。六年三年名字里带 \ufeff 就打不开（open 失败
     *  nearby_enter_chat_timeout 的一种）；带刺玫瑰这类正常名归一化后原样。 */
    private fun normalizeName(s: String): String {
        return s.replace("\uFEFF", "").replace("\u200B", "").replace("\u200C", "")
            .replace("\u200D", "").replace("\u00A0", " ").trim()
    }

    /** 消息列表的 RecyclerView（1.0.29）：优先按 viewId 认
     *  （com.immomo.momo:id/recyclerview，真机 Dump seq 4271 实测），
     *  找不到再按老办法（RecyclerView/ListView 可滚动 → 任意可滚动）。
     *  调用方负责 recycle 返回的节点。 */
    private fun findConversationList(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        findFirst(root) { viewIdOf(it) == ID_CONV_RECYCLER && it.isScrollable }
            ?.let { return it }
        findFirst(root) { viewIdOf(it) == ID_CONV_RECYCLER }
            ?.let { return it }
        findFirst(root) { n ->
            val cls = n.className?.toString() ?: ""
            (cls.contains("RecyclerView") || cls.contains("ListView")) && n.isScrollable
        }?.let { return it }
        return findFirst(root) { it.isScrollable }
    }

    /** 一行会话的名字：行内 viewId 为 chatlist_item_tv_name 的节点文本（归一化后），
     *  没有返回 null。只认这个 viewId，不把消息预览、时间戳当名字。 */
    private fun conversationRowName(item: AccessibilityNodeInfo): String? {
        val n = findFirst(item) { viewIdOf(it) == ID_CHATLIST_NAME } ?: return null
        try {
            return normalizeName(n.text?.toString() ?: "").takeIf { it.isNotEmpty() }
        } finally {
            n.recycle()
        }
    }

    private data class ConvRowSearch(
        val row: AccessibilityNodeInfo?,
        val how: String, // row_exact / row_contains / no_list / list_empty / not_on_screen
        val nameRows: Int, // 本屏名字行数
        val firstRow: String? // 本屏第一行名字（滚屏进度校验用）
    )

    /** 在消息列表当前屏按行找人（1.0.29）：只在会话 RecyclerView 的直接子行里找，
     *  行名取 chatlist_item_tv_name（归一化后比对），不再整树搜文本。
     *  整树搜会在别的容器（顶部 tab、消息预览）里误伤或漏掉；按行找和
     *  listConversations（extractConversationRows）是同一套逻辑，那套已证实
     *  能找到带刺玫瑰（seq 3998/4270 的 conversations_list 里有她）。
     *  调用方负责 recycle 返回的行节点。 */
    private fun findConversationRow(root: AccessibilityNodeInfo, peer: String): ConvRowSearch {
        val want = normalizeName(peer)
        val list = findConversationList(root) ?: return ConvRowSearch(null, "no_list", 0, null)
        try {
            var nameRows = 0
            var firstRow: String? = null
            var containsRow: AccessibilityNodeInfo? = null
            for (i in 0 until list.childCount) {
                val item = list.getChild(i) ?: continue
                val name = try {
                    conversationRowName(item)
                } catch (e: Exception) {
                    null
                }
                // 1.0.40：系统入口行（异常账号消息过滤 / 已折叠消息）不是会话，
                // 不计入行数、也不参与匹配——点进去是子页，助手会在里面卡住。
                if (name == null || SYSTEM_ROW_NAMES.contains(name)) {
                    item.recycle()
                    continue
                }
                nameRows++
                if (firstRow == null) firstRow = name
                if (name == want) {
                    containsRow?.recycle()
                    return ConvRowSearch(item, "row_exact", nameRows, firstRow)
                }
                if (containsRow == null && name.contains(want)) {
                    containsRow = item // 先留着，继续找精确匹配
                } else {
                    item.recycle()
                }
            }
            if (containsRow != null) return ConvRowSearch(containsRow, "row_contains", nameRows, firstRow)
            return ConvRowSearch(
                null,
                if (nameRows == 0) "list_empty" else "not_on_screen",
                nameRows,
                firstRow
            )
        } finally {
            list.recycle()
        }
    }

    /** 当前屏会话列表的名字行数（1.0.29：openChat 前确认列表真的加载出来了）。
     *  0 表示列表还在加载、或停在“马上聊”页（行里没有 chatlist_item_tv_name）。 */
    private fun countConversationNameRows(): Int {
        val root = rootInActiveWindow ?: return 0
        try {
            return countConversationNameRows(root)
        } finally {
            root.recycle()
        }
    }

    /** 同上，但用调用方给的 root（不回收 root，供轮询复用，避免每次重取）。
     *  1.0.36：折叠页的行也带 chatlist_item_tv_name（seq 7113 实测），
     *  骨架不在的页上数行没有意义——折叠页上或消息 tab 骨架不在时直接记 0，
     *  让门和 gate 都认不出错页上的行，不再把折叠名当成会话行数。 */
    private fun countConversationNameRows(root: AccessibilityNodeInfo): Int {
        if (isOnFoldedPage(root) || isOnFilteredPage(root) || !hasMessageTabChrome(root)) return 0
        val list = findConversationList(root) ?: return 0
        try {
            var n = 0
            for (i in 0 until list.childCount) {
                val item = list.getChild(i) ?: continue
                try {
                    // 1.0.40：系统入口行（异常账号消息过滤 / 已折叠消息）不是会话，
                    // 不计入“列表已加载”的行数。
                    val name = conversationRowName(item)
                    if (name != null && !SYSTEM_ROW_NAMES.contains(name)) n++
                } finally {
                    item.recycle()
                }
            }
            return n
        } finally {
            list.recycle()
        }
    }

    /** 宽松行数（1.0.30）：同一屏上行内能认出人名的行数，复用 listConversations
     *  的 extractConversationRows（不认 chatlist_item_tv_name，只认行内像人名的
     *  文本）。严格数为 0 但宽松数 > 0 时，列表其实已加载，只是行布局/名字
     *  viewId 对不上——不能报 list_empty。 */
    private fun countConversationRowsLenient(root: AccessibilityNodeInfo): Int {
        val names = LinkedHashMap<String, Int>()
        extractConversationRows(root, names)
        return names.size
    }

    private data class ListGate(val strictRows: Int, val lenientRows: Int, val inMomo: Boolean)

    /** 等会话列表加载出来（1.0.30；1.0.34 改）：每 1 秒数一次行，最长 timeoutMs 毫秒。
     *  1.0.34 起只认严格行数 > 0 才算加载好——宽松行数不再放行：马上聊推荐行
     *  也满足宽松计数（2026-11-13 13:20，cmd 524 在错 tab 上列出 9 个推荐名），
     *  门在错 tab 上放行、openChat 滚到底也找不到人。宽松数只记日志供诊断。
     *  1.0.36：countConversationNameRows 本身已对折叠页/无骨架记 0（折叠页
     *  的行也带 chatlist_item_tv_name，seq 7113 实测），所以门在这里也认不
     *  出错页上的行；ensureMessageTab 另有折叠页退出 + 骨架 + 选中态验证。
     *  等满仍为 0 才返回 0 行。每次都取新鲜 root；顺带记下前台是不是陌陌——
     *  不是陌陌时数 0 毫无意义，调用方要报 not_in_momo 而不是 list_empty。 */
    private fun waitForConversationList(timeoutMs: Long = 15000): ListGate {
        val deadline = System.currentTimeMillis() + timeoutMs
        var strict = 0
        var lenient = 0
        var inMomo = false
        while (true) {
            val root = rootInActiveWindow
            if (root != null) {
                try {
                    inMomo = root.packageName?.toString() == MOMO_PKG
                    if (inMomo) {
                        strict = countConversationNameRows(root)
                        if (strict == 0) lenient = countConversationRowsLenient(root)
                        if (strict > 0) return ListGate(strict, lenient, true)
                    }
                } finally {
                    root.recycle()
                }
            }
            if (System.currentTimeMillis() >= deadline) return ListGate(strict, lenient, inMomo)
            Thread.sleep(1000)
        }
    }

    /** 是不是停在“已折叠消息”子页上（1.0.36）：只认返回键 viewId
     *  fold_session_header_back。真消息列表里也有一个“已折叠消息”行，
     *  但那行没有这个 viewId，所以文本不能当判断信号。只查不点；
     *  root 由调用方取、自己回收。 */
    private fun isOnFoldedPage(root: AccessibilityNodeInfo): Boolean {
        val n = findFirst(root) { viewIdOf(it) == ID_FOLD_BACK }
        if (n != null) n.recycle()
        return n != null
    }

    /** 从“已折叠消息”子页退回真消息列表（1.0.36）：点返回键（或其可点击
     *  父节点），最多试 2 次；点不动时改按一次系统返回键。不在折叠页上时
     *  直接返回 true。返回 true=已不在折叠页上。 */
    private fun escapeFoldedPage(): Boolean {
        repeat(2) { attempt ->
            val root = rootInActiveWindow ?: return false
            try {
                if (!isOnFoldedPage(root)) return true
                val back = findFirst(root) { viewIdOf(it) == ID_FOLD_BACK }
                var clicked = false
                if (back != null) {
                    try {
                        val target = if (back.isClickable) back else findClickableParent(back)
                        if (target != null) {
                            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            if (target !== back) target.recycle()
                            clicked = true
                        }
                    } finally {
                        back.recycle()
                    }
                }
                if (!clicked) performGlobalAction(GLOBAL_ACTION_BACK)
            } finally {
                root.recycle()
            }
            Thread.sleep(1200)
            val root2 = rootInActiveWindow
            if (root2 != null) {
                try {
                    if (!isOnFoldedPage(root2)) return true
                } finally {
                    root2.recycle()
                }
            }
            MomoBridge.log("escapeFoldedPage: attempt ${attempt + 1}/2 still folded")
        }
        return false
    }

    /** 是不是停在“异常用户过滤”子页上（1.0.40）：标题文本精确等于
     *  “异常用户过滤”，或副标题含“异常用户进行消息拦截”。标题节点没有
     *  专属 viewId（seq 10632 实测），只能认文本；真消息列表里的入口行
     *  叫“异常账号消息过滤”（账号≠用户），副标题那句也只在这页上出现，
     *  所以真列表/聊天页上不会误判。只查不点；root 由调用方取、自己回收。 */
    private fun isOnFilteredPage(root: AccessibilityNodeInfo): Boolean {
        val hit = findFirst(root) { n ->
            val t = n.text?.toString()?.trim() ?: ""
            t == FILTER_TITLE || t.contains(FILTER_SUBTITLE_MARK)
        }
        if (hit != null) hit.recycle()
        return hit != null
    }

    /** 找过滤页左上角的返回按钮（1.0.40）：页内返回 ImageButton 在左上
     *  （seq 10632 实测 bounds [0,75,158,233]），没有 viewId，只能按
     *  “可点击 ImageButton + 左上区域”认。列表里的头像是 FrameLayout、
     *  且从 y≈413 起，不会误认。找不到返回 null；调用方负责回收。 */
    private fun findFilteredPageBackButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return findFirst(root) { n ->
            if (!n.isClickable) return@findFirst false
            val cls = n.className?.toString() ?: ""
            if (!cls.contains("ImageButton")) return@findFirst false
            val r = Rect()
            n.getBoundsInScreen(r)
            r.top < screenH * 0.20 && r.left < screenW * 0.20
        }
    }

    /** 从“异常用户过滤”子页退回真消息列表（1.0.40，与 escapeFoldedPage
     *  同款）：先点页内左上返回键（点不动时点其可点击父节点），点不动改按
     *  一次系统返回键；最多试 2 次。不在过滤页上时直接返回 true。
     *  返回 true=已不在过滤页上。 */
    private fun escapeFilteredPage(): Boolean {
        repeat(2) { attempt ->
            val root = rootInActiveWindow ?: return false
            try {
                if (!isOnFilteredPage(root)) return true
                val back = findFilteredPageBackButton(root)
                var clicked = false
                if (back != null) {
                    try {
                        val target = if (back.isClickable) back else findClickableParent(back)
                        if (target != null) {
                            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            if (target !== back) target.recycle()
                            clicked = true
                        }
                    } finally {
                        back.recycle()
                    }
                }
                if (!clicked) performGlobalAction(GLOBAL_ACTION_BACK)
            } finally {
                root.recycle()
            }
            Thread.sleep(1200)
            val root2 = rootInActiveWindow
            if (root2 != null) {
                try {
                    if (!isOnFilteredPage(root2)) return true
                } finally {
                    root2.recycle()
                }
            }
            MomoBridge.log("escapeFilteredPage: attempt ${attempt + 1}/2 still filtered")
        }
        return false
    }

    /** 消息 tab 的页面骨架在不在（1.0.36）：底部“消息”tab + 顶部子 tab 栏
     *  都在才算真停在消息 tab 主页上。已折叠消息子页、聊天页、资料页都没有
     *  这套骨架。只查不点；root 由调用方取、自己回收。 */
    private fun hasMessageTabChrome(root: AccessibilityNodeInfo): Boolean {
        val tab = findFirst(root) { viewIdOf(it) == ID_MAIN_TAB_CHAT }
        if (tab == null) return false
        tab.recycle()
        val layout = findFirst(root) { viewIdOf(it) == ID_TAB_LAYOUT }
        if (layout == null) return false
        layout.recycle()
        return true
    }

    /** 顶部某个子 tab 是不是选中态（1.0.36）：在 tablayout 里找标题文本
     *  等于 label 的子 tab，看它的 isSelected。返回 true/false，找不到
     *  tab 或标题时返回 null（信号不明，不做判断）。只查不点；
     *  root 由调用方取、自己回收。 */
    private fun subTabSelected(root: AccessibilityNodeInfo, label: String): Boolean? {
        val layout = findFirst(root) { viewIdOf(it) == ID_TAB_LAYOUT } ?: return null
        try {
            for (i in 0 until layout.childCount) {
                val tab = layout.getChild(i) ?: continue
                try {
                    val title = findFirst(tab) { viewIdOf(it) == ID_TAB_TITLE }
                    val text = title?.text?.toString()
                    if (title != null) title.recycle()
                    if (text == label) return tab.isSelected
                } finally {
                    tab.recycle()
                }
            }
            return null
        } finally {
            layout.recycle()
        }
    }

    /** 真消息列表验证（1.0.36；1.0.40 加过滤页）：同时满足才算“ok”——
     *  (0) 不在“异常用户过滤”子页上（1.0.40：它的行也带
     *  chatlist_item_tv_name，且没有消息 tab 骨架，不先排除会在后面
     *  被当成 wrong_tab——排除是为了让调用方明确知道这是过滤页、
     *  走退页逻辑，而不是含糊的 wrong_tab）；
     *  (1) 不在已折叠消息子页上；(2) 消息 tab 骨架（底部 tab + 顶部 tablayout）在；
     *  (3) 严格行（chatlist_item_tv_name）> 0（countConversationNameRows
     *  本身已对折叠页/过滤页/无骨架记 0，这里是同一道防线）；
     *  (4) 顶部“消息”子 tab 没被明确指出未选中——“马上聊”选中且“消息”
     *  未选中时判 wrong_tab；选中态不明（两个都没置位/找不到）时不判，
     *  靠严格行兜底。
     *  返回 ok / filtered / folded / wrong_tab。只查不点；root 由调用方取、自己回收。 */
    private fun verifyRealMessageList(root: AccessibilityNodeInfo): String {
        if (isOnFilteredPage(root)) return "filtered"
        if (isOnFoldedPage(root)) return "folded"
        if (!hasMessageTabChrome(root)) return "wrong_tab"
        val msgSel = subTabSelected(root, "消息")
        if (msgSel == false && subTabSelected(root, "马上聊") == true) return "wrong_tab"
        return if (countConversationNameRows(root) > 0) "ok" else "wrong_tab"
    }

    /** 等真消息列表出现（1.0.36；1.0.40 加过滤页）：每 500ms 验证一次
     *  （过滤页/折叠页/骨架/严格行/选中态），遇到过滤页或折叠页就先退出
     *  来再等。前台不是陌陌时立即报 not_in_momo；timeout 内验证通过返回
     *  "ok"，否则返回最后一次的验证结果（filtered / folded / wrong_tab）。 */
    private fun waitForRealMessageList(timeoutMs: Long): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = "wrong_tab"
        while (true) {
            val root = rootInActiveWindow
            if (root != null) {
                try {
                    if (root.packageName?.toString() != MOMO_PKG) return "not_in_momo"
                    last = verifyRealMessageList(root)
                    if (last == "ok") return "ok"
                } finally {
                    root.recycle()
                }
            }
            if (last == "filtered") {
                if (!escapeFilteredPage()) {
                    MomoBridge.log("waitForRealMessageList: escapeFilteredPage failed, still filtered")
                }
            }
            if (last == "folded") {
                if (!escapeFoldedPage()) {
                    MomoBridge.log("waitForRealMessageList: escapeFoldedPage failed, still folded")
                }
            }
            if (System.currentTimeMillis() >= deadline) return last
            Thread.sleep(500)
        }
    }

    /** 横滑 ViewPager（1.0.34）：切顶部子 tab 失败时的兜底。手势落在列表区
     *  （y≈40% 屏高），300ms；向左滑进下一页、向右滑回上一页，ViewPager 会
     *  接管横向滑动。返回 dispatchGesture 的结果。 */
    private fun swipePagerLeft(): Boolean {
        val path = Path().apply {
            moveTo(screenW * 0.85f, screenH * 0.40f)
            lineTo(screenW * 0.15f, screenH * 0.40f)
        }
        return dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 300)).build(), null, null
        )
    }

    /** 同上，向右滑（回上一页）。 */
    private fun swipePagerRight(): Boolean {
        val path = Path().apply {
            moveTo(screenW * 0.15f, screenH * 0.40f)
            lineTo(screenW * 0.85f, screenH * 0.40f)
        }
        return dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 300)).build(), null, null
        )
    }

    /** 切到真正的“消息”子 tab 并验证（1.0.34 建，1.0.36 加固，1.0.40
     *  加过滤页 + 未知子页兜底）：验证标准是 verifyRealMessageList——
     *  不在过滤页/折叠页上、消息 tab 骨架在、严格行
     *  （chatlist_item_tv_name）> 0、“马上聊”没被明确选中。只认严格行是不够的：
     *  折叠页和过滤页的行也带 chatlist_item_tv_name（seq 7113 / 10632 实测），
     *  1.0.34 的门在折叠页上照样放行（cmd 538-542 对恩米报 scroll_end:scrolled_2、
     *  listConversations 发回 9 个折叠名）。
     *  流程：先退过滤页/折叠页（它们在消息 tab 栈里，点底部 tab 退不出去）
     *  → 点底部“消息”（点完可能还在子页，再退一次）→ 点顶部“消息”子 tab
     *  （等 5 秒看验证过没，刚切页列表可能还在加载）→ 仍不过就重切一次子 tab
     *  （再等 3 秒）→ 仍不过就横滑 ViewPager 先左后右各一向（每向等 3 秒）
     *  → 仍不过就按系统返回最多 3 次兜底（1.0.40：未知子页通用逃生——
     *  陌陌子页不止过滤页/折叠页，一页一页打补丁永远打不完；走到这里命令
     *  本来就要失败，退栈是最可能把它救回真列表的办法；从主 tab 页按返回
     *  会退到桌面，那时验出 not_in_momo，下一条命令会重新拉起陌陌）→
     *  仍不过返回 wrong_tab。返回 ok / not_in_momo / wrong_tab。 */
    private fun ensureMessageTab(): String {
        val root0 = rootInActiveWindow
        if (root0 == null) return "not_in_momo"
        val inMomo0 = try {
            root0.packageName?.toString() == MOMO_PKG
        } finally {
            root0.recycle()
        }
        if (!inMomo0) return "not_in_momo"
        // 1.0.36：先退出折叠页——点底部 tab 弹不出它，留在这后面全是错页。
        // 退不出去也不在这里直接判死刑，交给后面的验证循环再试（它也会退）。
        // 1.0.40：过滤页同理，先退出来（它也没有底部 tab 栏，点 tab 退不出）。
        if (!escapeFilteredPage()) {
            MomoBridge.log("ensureMessageTab: escapeFilteredPage failed at entry, will rely on verify loop")
        }
        if (!escapeFoldedPage()) {
            MomoBridge.log("ensureMessageTab: escapeFoldedPage failed at entry, will rely on verify loop")
        }
        clickBottomTab("消息")
        Thread.sleep(1500)
        // 底部 tab 点完也可能还在子页（点 tab 不弹栈）：再退一次
        if (!escapeFilteredPage()) {
            MomoBridge.log("ensureMessageTab: escapeFilteredPage failed after bottom tab, will rely on verify loop")
        }
        if (!escapeFoldedPage()) {
            MomoBridge.log("ensureMessageTab: escapeFoldedPage failed after bottom tab, will rely on verify loop")
        }
        clickTopSubTab("消息")
        Thread.sleep(1000)
        var st = waitForRealMessageList(5000)
        if (st == "ok") return "ok"
        if (st == "not_in_momo") return "not_in_momo"
        MomoBridge.log("ensureMessageTab: top-tab attempt 1/2 verify=$st, retrying")
        clickTopSubTab("消息")
        Thread.sleep(1000)
        st = waitForRealMessageList(3000)
        if (st == "ok") return "ok"
        if (st == "not_in_momo") return "not_in_momo"
        MomoBridge.log("ensureMessageTab: top-tab attempt 2/2 verify=$st, swiping pager left")
        swipePagerLeft()
        Thread.sleep(1000)
        st = waitForRealMessageList(3000)
        if (st == "ok") return "ok"
        if (st == "not_in_momo") return "not_in_momo"
        MomoBridge.log("ensureMessageTab: swipe left verify=$st, swiping pager right")
        swipePagerRight()
        Thread.sleep(1000)
        st = waitForRealMessageList(3000)
        if (st == "ok") return "ok"
        if (st == "not_in_momo") return "not_in_momo"
        // 1.0.40：最后手段——未知子页兜底。tab 重切 + 横滑都拉不回验证时，
        // 当前屏可能停在某个没见过的子页上；按系统返回最多 3 次，每次重验，
        // 回到真列表就返回 ok，否则才报 wrong_tab。
        MomoBridge.log("ensureMessageTab: generic back-escape (verify=$st)")
        repeat(3) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            Thread.sleep(1200)
            st = waitForRealMessageList(2000)
            if (st == "ok") return "ok"
            if (st == "not_in_momo") return "not_in_momo"
        }
        MomoBridge.log("ensureMessageTab: wrong_tab (verify=$st after tab retries + pager swipes + back escape)")
        return "wrong_tab"
    }

    /** 宽松找行（1.0.30）：findConversationRow 的兜底。严格名字 viewId 认不出
     *  行时（行布局变了、名字节点还没绑定），用行内像人名的文本
     *  （parseConversationRow，listConversations 同款）比对。调用方负责 recycle 返回的行。 */
    private fun findConversationRowLenient(root: AccessibilityNodeInfo, peer: String): Pair<AccessibilityNodeInfo?, String> {
        val want = normalizeName(peer)
        val list = findConversationList(root) ?: return null to "no_list"
        try {
            var containsRow: AccessibilityNodeInfo? = null
            for (i in 0 until list.childCount) {
                val item = list.getChild(i) ?: continue
                val names = LinkedHashMap<String, Int>()
                try {
                    parseConversationRow(item, names)
                } catch (e: Exception) {
                    // 解析失败就当这行没名字，继续下一行
                }
                val name = names.keys.firstOrNull()?.let { normalizeName(it) }
                // 1.0.40：系统入口行（异常账号消息过滤 / 已折叠消息）不是会话，
                // 宽松匹配也不认它——点进去是子页，助手会在里面卡住。
                if (name.isNullOrEmpty() || SYSTEM_ROW_NAMES.contains(name)) {
                    item.recycle()
                    continue
                }
                if (name == want) {
                    containsRow?.recycle()
                    return item to "row_exact_lenient"
                }
                if (containsRow == null && name.contains(want)) {
                    containsRow = item // 先留着，继续找精确匹配
                } else {
                    item.recycle()
                }
            }
            if (containsRow != null) return containsRow to "row_contains_lenient"
            return null to "not_on_screen_lenient"
        } finally {
            list.recycle()
        }
    }

    /** 点底部“消息”标签（1.0.8：逻辑挪到通用 clickBottomTab，行为不变）。 */
    private fun clickMessageTab(): String? = clickBottomTab("消息")

    /** 点底部 tab（1.0.8；1.0.11：文本匹配从精确改成包含——子 tab 文案若是“附近的人”
     *  也不能漏掉；底部优先（bottom > 75% 屏高）再全树找的顺序不变，误伤风险低）：
     *  文本含 label 或描述含 label，节点本身可点就点它，否则点可点击父节点。
     *  返回命中方式或 null。自己取新鲜 root、用完回收，调用方不用传 root。 */
    private fun clickBottomTab(label: String): String? {
        val root = rootInActiveWindow ?: return null
        try {
            fun matchTab(bottomOnly: Boolean): AccessibilityNodeInfo? {
                return findFirst(root) { n ->
                    val t = n.text?.toString() ?: ""
                    val d = n.contentDescription?.toString() ?: ""
                    if (!t.contains(label) && !d.contains(label)) return@findFirst false
                    if (isPaymentNode(n)) return@findFirst false
                    if (bottomOnly) {
                        val r = Rect()
                        n.getBoundsInScreen(r)
                        r.bottom > screenH * 0.75
                    } else true
                }
            }
            val tab = matchTab(true) ?: matchTab(false) ?: return null
            val target = if (tab.isClickable) tab else findClickableParent(tab)
            if (target == null) {
                tab.recycle()
                return "hit_tab_no_clickable_parent"
            }
            val detail = if (target === tab) "hit_tab" else "hit_tab_parent"
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (target !== tab) target.recycle()
            tab.recycle()
            return detail
        } finally {
            root.recycle()
        }
    }

    /** 点顶部子 tab（1.0.11）：文本精确 → 文本包含（“附近的人”也不能漏）→ 描述含
     *  label，优先顶部区域（节点 top < 30% 屏高），找不到再全树找。用于首页顶部的
     *  “附近”子 tab（推荐 / 附近 / 关注）和“更多”页里的“附近”入口。
     *  返回命中方式或 null。自己取新鲜 root、用完回收。 */
    private fun clickTopSubTab(label: String): String? {
        val root = rootInActiveWindow ?: return null
        try {
            fun matchTab(topOnly: Boolean, exact: Boolean): AccessibilityNodeInfo? {
                return findFirst(root) { n ->
                    val t = n.text?.toString() ?: ""
                    val d = n.contentDescription?.toString() ?: ""
                    val hit = if (exact) t == label || d.contains(label)
                    else t.contains(label) || d.contains(label)
                    if (!hit) return@findFirst false
                    if (isPaymentNode(n)) return@findFirst false
                    if (topOnly) {
                        val r = Rect()
                        n.getBoundsInScreen(r)
                        r.top < screenH * 0.30
                    } else true
                }
            }
            val tab = matchTab(true, true) ?: matchTab(true, false)
                ?: matchTab(false, true) ?: matchTab(false, false) ?: return null
            val target = if (tab.isClickable) tab else findClickableParent(tab)
            if (target == null) {
                tab.recycle()
                return "hit_subtab_no_clickable_parent"
            }
            val detail = if (target === tab) "hit_subtab" else "hit_subtab_parent"
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (target !== tab) target.recycle()
            tab.recycle()
            return detail
        } finally {
            root.recycle()
        }
    }

    /** 当前界面上有没有底部 tab（1.0.14，backToHome 用）：只查不点。
     *  匹配规则跟 clickBottomTab 一致（文本/描述含 label，非支付节点，
     *  优先底部区域 bottom > 75% 屏高，再全树找）。调用方负责回收 root。 */
    private fun findBottomTab(root: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
        fun matchTab(bottomOnly: Boolean): AccessibilityNodeInfo? {
            return findFirst(root) { n ->
                val t = n.text?.toString() ?: ""
                val d = n.contentDescription?.toString() ?: ""
                if (!t.contains(label) && !d.contains(label)) return@findFirst false
                if (isPaymentNode(n)) return@findFirst false
                if (bottomOnly) {
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    r.bottom > screenH * 0.75
                } else true
            }
        }
        return matchTab(true) ?: matchTab(false)
    }

    /** 当前屏像不像直播间/全屏页（1.0.21）：屏上有“下滑进入上一个房间”
     *  或“进入直播间”这类直播间特有的文案。直播页按返回会在房间之间循环，
     *  底部 tab 栏一直不出现，backToHome 的慢循环磨蹭半天也回不去。
     *  只查不点；root 由调用方取、自己回收。 */
    private fun looksLikeLiveStream(root: AccessibilityNodeInfo): Boolean {
        val hit = findFirst(root) { n ->
            val t = (n.text?.toString() ?: "") + (n.contentDescription?.toString() ?: "")
            t.contains("下滑进入上一个房间") || t.contains("进入直播间") ||
                t.contains("上一个房间") || t.contains("下一个房间")
        }
        if (hit != null) hit.recycle()
        return hit != null
    }

    /** 按返回键回到主界面（1.0.14）：先确认底部 tab 栏可见（首页/直播/消息/
     *  小宇宙/更多）；不在主界面就按返回，最多按 6 次（资料页/聊天页/直播页
     *  都会逐级退回；回不到也别在子页面里硬找 tab，见 gotoNearbyPage）。
     *  返回 true=底部 tab 已可见（主界面）；false=按了 6 次还没回来。
     *  1.0.21：先判直播/全屏页——是就快速连按 3 次返回（300ms 间隔）
     *  退出全屏，再进正常 6 次循环；尽力而为，逃不出去也不报错。 */
    private fun backToHome(): Boolean {
        // 1.0.15：硬上限——最多按 6 次返回（已有），另加总时长 15 秒兜底；
        // 树遍历变慢时也不许在这一步磨蹭太久。
        val startMs = System.currentTimeMillis()
        // 1.0.21 直播页逃逸：先看一眼是不是直播间，是就快速连按 3 次返回
        // 退出全屏（直播页慢按返回会在房间之间循环，tab 栏一直不出现）。
        val firstRoot = rootInActiveWindow
        if (firstRoot != null) {
            try {
                if (looksLikeLiveStream(firstRoot)) {
                    MomoBridge.log("backToHome: looks like live stream, quick-escaping (3x back)")
                    repeat(3) {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        Thread.sleep(300)
                    }
                    Thread.sleep(800)
                }
            } finally { firstRoot.recycle() }
        }
        repeat(6) { attempt ->
            val root = rootInActiveWindow
            var tabsVisible = false
            var onFiltered = false
            if (root != null) {
                try {
                    val home = findBottomTab(root, "首页")
                    val msg = if (home == null) findBottomTab(root, "消息") else null
                    home?.recycle()
                    msg?.recycle()
                    tabsVisible = home != null || msg != null
                    // 1.0.40：过滤页没有底部 tab，盲按返回也可能退不出去
                    // （页内返回键才是正路）；认出来就走页内返回。
                    onFiltered = isOnFilteredPage(root)
                } finally { root.recycle() }
            }
            if (tabsVisible) return true
            if (System.currentTimeMillis() - startMs > 15_000) {
                MomoBridge.log("backToHome: timed out after ${System.currentTimeMillis() - startMs}ms")
                return false
            }
            if (onFiltered) {
                MomoBridge.log("backToHome: on filtered page, escaping via in-page back")
                escapeFilteredPage()
            } else {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            MomoBridge.log("back_to_home: back attempt ${attempt + 1}/6")
            Thread.sleep(1200)
        }
        // 最后再确认一次
        val root = rootInActiveWindow
        val tabsVisible = root?.let {
            try {
                val home = findBottomTab(it, "首页")
                val msg = if (home == null) findBottomTab(it, "消息") else null
                home?.recycle()
                msg?.recycle()
                home != null || msg != null
            } finally { it.recycle() }
        } ?: false
        return tabsVisible
    }

    /** 陌陌在前台时按返回键退到桌面（1.0.14，冷人 open 时的兜底）：
     *  当资料页按返回退不回主界面（比如返回又打开了别的页面），先回桌面，
     *  再重新拉起陌陌。 */
    private fun relaunchMomo() {
        performGlobalAction(GLOBAL_ACTION_HOME)
        Thread.sleep(1200)
        val intent = packageManager.getLaunchIntentForPackage(MOMO_PKG)
        if (intent == null) {
            MomoBridge.log("relaunch_momo: no launch intent for $MOMO_PKG")
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            MomoBridge.log("relaunch_momo: failed ${e.message}")
        }
        Thread.sleep(2500)
        settleMomo(null)
    }

    /** 进附近页（1.0.11 建，1.0.14 改稳）：这版陌陌底部没有“附近”tab（只有
     *  首页/直播/消息/小宇宙/更多，真机 Dump seq 336 证实），1.0.8 的
     *  clickBottomTab("附近") 永远匹配不到。
     *  改走：点底部“首页”→ 在首页顶部找“附近”子 tab（推荐/附近/关注）；
     *  首页没有则兜底去“更多”tab 里找“附近”。返回命中明细或 null。
     *  1.0.14：找 tab 之前先回到首页（backToHome，修冷人第二次 open 报
     *  no_nearby_tab：那时停在资料页上，底部 tab 栏根本不存在，直接找 tab
     *  找不到）。回不到首页就先回桌面再重新拉起陌陌（relaunchMomo），再试一次。
     *  1.0.17：进附近页后显式点一下页内的“附近”（本地）页签（见 selectLocalNearbyTab）。
     *  1.0.19：再显式切到“附近的人”（人列表，见 selectPeopleNearbyTab）——
     *  1.0.18 诊断证实助手曾停在“附近动态”页（屏上“附近没有人发动态”），
     *  人在人列表里不在动态里，所以一直 nearby_peer_not_found。
     *  根因：open_nearby_chat 连报 nearby_peer_not_found，而抓屏 peer 一直是
     *  “全国”——本函数只点了首页顶部的“附近”子 tab 进附近页，从没选过页内
     *  的本地/全国切换；页签停在“全国”时，findNearbyPeerRow 在全国列表里找
     *  本地的人，自然找不到（用户自己看手机确认本地名单根本不快滚）。 */
    /** 1.0.17：进附近页后点一下页内的“附近”（本地）页签，确保落在本地列表
     *  而不是“全国”。点一下本地“附近”页签（已在本地时重复点一下无害），等
     *  页面沉淀，再继续。返回命中方式或 null（找不到也不报错，留在当前视图，
     *  由调用方按原流程继续找人）。 */
    private fun selectLocalNearbyTab(): String? {
        Thread.sleep(1500)
        val detail = clickTopSubTab("附近")
        if (detail != null) {
            MomoBridge.log("selectLocalNearbyTab: local tab selected ($detail)")
            Thread.sleep(1500)
        } else {
            MomoBridge.log("selectLocalNearbyTab: no local tab found, staying on current view")
        }
        // 1.0.18：把点本地页签的结果也发回服务器（MomoBridge.log 到不了 relay）
        postEvent(JSONObject().apply {
            put("type", "nearby_diag")
            put("peer", "")
            put("stage", "select_local_tab")
            put("detail", detail ?: "null")
        })
        return detail
    }

    /** 1.0.19：进附近页后显式切到“附近的人”（人列表），不是“附近动态”。
     *  根因（1.0.18 诊断证实，不是猜的）：open_nearby_chat 报
     *  nearby_peer_not_found 时，nearby_diag 快照里屏上只有
     *  “附近没有人发动态”“多”——助手停在附近动态页（动态流是空的），
     *  人在人列表里，不在动态里，所以 findNearbyPeerRow 永远找不到。
     *  用户 2026-11-07 19:21 确认：附近动态、附近的人是附近页里两个
     *  可切换的视图，必须切到人列表才能找人。
     *  只试“附近的人”（精确→包含，顶部优先；“人”太泛会误伤列表里带
     *  “人”的名字，不做兜底）。点中后等列表加载。返回命中方式或 null，
     *  结果发 nearby_diag（stage=select_people_tab）回服务器。 */
    private fun selectPeopleNearbyTab(): String? {
        Thread.sleep(1000)
        val detail = clickTopSubTab("附近的人")
        if (detail != null) {
            MomoBridge.log("selectPeopleNearbyTab: people tab selected ($detail)")
            Thread.sleep(1500)
        } else {
            MomoBridge.log("selectPeopleNearbyTab: no people tab found, staying on current view")
        }
        postEvent(JSONObject().apply {
            put("type", "nearby_diag")
            put("peer", "")
            put("stage", "select_people_tab")
            put("detail", detail ?: "null")
        })
        return detail
    }

    private fun gotoNearbyPage(): String? {
        // 1.0.21：把“回首页→点 tab”抽成一次尝试。第一次尝试失败（回不到首页，
        // 或“首页”“更多”两个 tab 都点不到——如卡在直播页，backToHome 误判
        // 成功或 tab 栏根本不存在）就 relaunchMomo 再重试一次，仍失败才返回
        // null。只 relaunch 一次，不循环。1.0.20 之前只在 backToHome 失败时
        // relaunch，tab 点不到时直接认输，就是这次卡住的根因。
        fun attempt(): String? {
            if (!backToHome()) {
                MomoBridge.log("gotoNearbyPage: back_to_home failed")
                return null
            }
            val homeDetail = clickBottomTab("首页")
            if (homeDetail != null) {
                Thread.sleep(1500)
                val sub = clickTopSubTab("附近")
                if (sub != null) {
                    val local = selectLocalNearbyTab()
                    val people = selectPeopleNearbyTab()
                    return "home:$homeDetail:$sub:local=$local:people=$people"
                }
                MomoBridge.log("gotoNearbyPage: home has no nearby subtab")
            } else {
                MomoBridge.log("gotoNearbyPage: no home tab")
            }
            val moreDetail = clickBottomTab("更多")
            if (moreDetail != null) {
                Thread.sleep(1500)
                val sub = clickTopSubTab("附近")
                if (sub != null) {
                    val local = selectLocalNearbyTab()
                    val people = selectPeopleNearbyTab()
                    return "more:$moreDetail:$sub:local=$local:people=$people"
                }
                MomoBridge.log("gotoNearbyPage: more has no nearby entry")
            } else {
                MomoBridge.log("gotoNearbyPage: no more tab")
            }
            return null
        }
        val first = attempt()
        if (first != null) return first
        MomoBridge.log("gotoNearbyPage: first attempt failed, relaunching Momo and retrying once")
        relaunchMomo()
        return attempt()
    }

    /** 把列表往前滚一屏（1.0.9，1.0.29 改）：1.0.29 起按 viewId 优先找会话 RecyclerView
     *  （findConversationList）再滚它，不再滚“整树第一个可滚动节点”。
     *  消息列表页上整树第一个可滚动的是顶部 HorizontalScrollView tab 条或 ViewPager，
     *  滚它们 10 遍会话列表一动不动，findPeerRow 永远看到同一屏——这就是
     *  cmd 459（2026-11-10 18:48）滚 10 遍还报 peer_not_found:scrolled_10 的
     *  最可能原因。找不到会话列表时回退到老办法（别的屏没有该 viewId）。 */
    private fun scrollListForward(root: AccessibilityNodeInfo): Boolean {
        val list = findConversationList(root) ?: return false
        val ok = list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        list.recycle()
        return ok
    }

    /** 把列表往后滚一屏（1.0.9，1.0.29 改）：同 scrollListForward，滚会话列表本身。 */
    private fun scrollListBackward(root: AccessibilityNodeInfo): Boolean {
        val list = findConversationList(root) ?: return false
        val ok = list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        list.recycle()
        return ok
    }

    /** 把消息列表滚回顶部（1.0.9）：循环往上滚，直到返回 false（已到顶）为止，
     *  最多约 5 次，每次间隔约 800ms。每次滚都取新鲜 root（滚完旧节点会过期）。
     *  找不到可滚动列表时直接返回，不报错——调用方再按现有逻辑往下找。 */
    private fun scrollListToTop() {
        repeat(5) {
            val root = rootInActiveWindow ?: return
            val moved = try {
                scrollListBackward(root)
            } finally {
                root.recycle()
            }
            if (!moved) return
            Thread.sleep(800)
        }
    }

    /** 轮询确认是否进入了目标聊天，最长 timeoutMs 毫秒。
     *  1.0.16：打招呼界面也算“已进入”——peerName 认 chat_greet_name（裸名），
     *  findInput 认 message_ed_msgeditor（打招呼界面的输入框和正规聊天同一
     *  viewId），两者都对上即进聊天了；正规聊天（chat_user_name）照旧认。 */
    private fun waitForChat(peer: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val root = rootInActiveWindow
            if (root != null) {
                try {
                    if (findInput(root) != null && peerName(root) == peer) return true
                } finally {
                    root.recycle()
                }
            }
            Thread.sleep(500)
        }
        return false
    }

    /** 打开他自己的陌陌个人主页（“我的”tab / 头像），成功后自动 Dump 一份树发回。
     *  找不到 tab 也不报错，只回 detail 说明，靠自动学界面后续补。 */
    private fun openProfile(): Pair<Boolean, String> {
        val intent = packageManager.getLaunchIntentForPackage(MOMO_PKG) ?: return false to "no_momo_intent"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        Thread.sleep(1500)
        // 1.0.6：先处理系统“打开应用”确认弹窗（和 openChat 同一个问题，真机 Dump seq 127）
        val launchDialog = handleLaunchDialog()
        fun ret(ok: Boolean, d: String): Pair<Boolean, String> = ok to "$launchDialog:$d"
        // 安顿界面（1.0.5）：消开屏广告、退出聊天回到主界面（底部 tab 栏只在主界面可见）
        val (settled, settleDetail) = settleMomo(null)
        if (!settled) return ret(false, "settle_failed:$settleDetail")
        val root = rootInActiveWindow ?: return ret(false, "no_window")
        try {
            val tab = findProfileTab(root)
            if (tab == null) return ret(true, "profile_tab_not_found")
            val target = if (tab.isClickable) tab else findClickableParent(tab)
            if (target == null) {
                tab.recycle()
                return ret(true, "profile_tab_no_clickable_parent")
            }
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (target !== tab) target.recycle()
            tab.recycle()
        } finally {
            root.recycle()
        }
        Thread.sleep(2000)
        val root2 = rootInActiveWindow
        val tree = NodeDumper.dump(root2, screenW, screenH)
        root2?.recycle()
        postEvent(JSONObject().apply {
            put("type", "tree_dump")
            put("peer", currentPeer)
            put("screen", "profile")
            put("auto", false)
            put("tree", tree)
        })
        return ret(true, "profile_opened_dumped_${tree.optInt("node_count")}")
    }

    /** 找“我的”tab 或头像：文本 ==“我的”/“我” 或描述含“我的”，优先底部 tab 栏；
     *  其次找 viewId 含 avatar/mine/profile 的节点（主界面的头像一般点进去就是个人主页）。 */
    private fun findProfileTab(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        fun match(bottomOnly: Boolean, avatar: Boolean): AccessibilityNodeInfo? {
            return findFirst(root) { n ->
                val t = n.text?.toString() ?: ""
                val d = n.contentDescription?.toString() ?: ""
                val vid = viewIdOf(n).lowercase()
                val isMine = t == "我的" || t == "我" || d.contains("我的")
                val isAvatar = avatar && (vid.contains("avatar") || vid.contains("mine") || vid.contains("profile"))
                if (!isMine && !isAvatar) return@findFirst false
                if (isPaymentNode(n)) return@findFirst false
                if (bottomOnly) {
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    r.bottom > screenH * 0.75
                } else true
            }
        }
        return match(true, false) ?: match(false, false) ?: match(false, true)
    }

    // ---------------- 附近的人 + 消息列表（1.0.8） ----------------
    //
    // liu 2026-11-06 23:24 亲口说：别光盯着一个人（人家可能下线了），附近那么多人，
    // 要挨个找着聊。网页版做不了附近（本机 IP 在国外，附近的人不准），必须走手机 App。
    // 注意：手头没有真实的附近页/消息列表树（自动学界面还没抓到过），下面的人名/距离/
    // 年龄/未读提取都是按常规 Android 界面做的启发式，没在真机上验证过——第一次实测
    // 后按真实 Dump 再调（见 docs/parse-1.0.8.md）。
    // 1.0.11 补充：底部栏已由真机 Dump seq 336 证实（首页/直播/消息/小宇宙/更多，无“附近”），
    // 但首页顶部子 tab（推荐/附近/关注）和附近页本身的结构仍没抓到过，仍是启发式——
    // 真机验证时先 dump 首页确认“附近”子 tab 的真实文案/位置，再跑 list_nearby 对照。

    /** 拉起陌陌并安顿到主界面：处理系统“打开应用”确认弹窗（1.0.6）、消开屏广告、
     *  退出聊天（settleMomo）。返回 (是否安顿好, 明细)，明细含启动弹窗处理结果。 */
    private fun launchAndSettle(): Pair<Boolean, String> {
        // 1.0.26：陌陌已经在前台就别再 startActivity——每次拉起都会让附近人列表刷新重排，
        // 名单一变就找不到人（liu 2026-11-09 11:06 纠正：他自己打开陌陌名单不刷新、可以
        // 一直往下翻）。只有不在陌陌里才拉起，拉起后等 1.5 秒再安顿。
        val alreadyInMomo = try {
            rootInActiveWindow?.packageName?.toString() == MOMO_PKG
        } catch (e: Exception) {
            false
        }
        if (alreadyInMomo) {
            MomoBridge.log("launchAndSettle: already in Momo, skipping relaunch")
            val (settled, settleDetail) = settleMomo(null)
            if (!settled) return false to "settle_failed:$settleDetail"
            return true to "already_in_momo:$settleDetail"
        }
        val intent = packageManager.getLaunchIntentForPackage(MOMO_PKG) ?: return false to "no_momo_intent"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        Thread.sleep(1500)
        val launchDialog = handleLaunchDialog()
        val (settled, settleDetail) = settleMomo(null)
        if (!settled) return false to "$launchDialog:settle_failed:$settleDetail"
        return true to "$launchDialog:$settleDetail"
    }

    /** 1.0.22：online 取值 online（在线）/ recent（刚刚/X分钟前）/
     *  offline（离线/X小时前/X天前）/ unknown（卡片里没看到状态文案）。
     *  lastActiveMin 只在 recent/online 时有值（在线/刚刚记 0，"X分钟前"记 X）。 */
    private data class NearbyPerson(
        val name: String,
        val distanceKm: Double?,
        val age: Int?,
        val online: String = "unknown",
        val lastActiveMin: Int? = null
    )

    /** 附近页距离正则："3.56km"、"15分钟前 · 11.58km"、"500m"。 */
    private val DIST_KM_RE = Regex("(\\d+(\\.\\d+)?)\\s*km")
    private val DIST_M_RE = Regex("(\\d+)\\s*m\\b")
    /** 1.0.22：在线状态正则。"15分钟前 · 11.58km"这种时间+距离合在一起的
     *  文本也用 find 抓分钟数，别用 matchEntire。 */
    private val MIN_AGO_RE = Regex("(\\d+)\\s*分钟前")
    private val HOUR_AGO_RE = Regex("(\\d+)\\s*小时前")
    private val DAY_AGO_RE = Regex("(\\d+)\\s*天前")
    /** 年龄：单独两位数、“28岁”、“女 28”、“♀26”；只在已含距离的卡片里认。 */
    private val AGE_RE = Regex("^(?:[男女♀♂]\\s*)?(\\d{2})\\s*岁?$")
    private val TAB_WORDS = setOf("附近", "消息", "我的", "动态", "直播", "发现", "首页", "关注")
    private val STATUS_WORDS = setOf("在线", "离线", "刚刚", "在线聊", "视频", "语音", "置顶")

    /** 像不像人名：短文本、不是纯数字、不是时间/日期/距离/tab 标签/状态词。 */
    private fun looksLikeName(t: String): Boolean {
        val s = t.trim()
        if (s.isEmpty() || s.length > 20) return false
        if (s.all { it.isDigit() }) return false
        if (TIME_RE.matches(s)) return false
        if (Regex("^\\d{2}-\\d{2}(\\s+\\d{1,2}:\\d{2})?$").matches(s)) return false
        if (s.contains("昨天") || s.contains("今天")) return false
        if (s.contains("km") || s.contains("分钟前") || s.contains("小时前") || s.contains("天前")) return false
        if (TAB_WORDS.contains(s) || STATUS_WORDS.contains(s)) return false
        if (s.contains("岁")) return false
        return true
    }

    /** 文本里的距离（km）；"500m" 折算成 0.5km；没有返回 null。 */
    private fun parseDistance(t: String): Double? {
        DIST_KM_RE.find(t)?.let { return it.groupValues[1].toDoubleOrNull() }
        DIST_M_RE.find(t)?.let { return (it.groupValues[1].toDoubleOrNull() ?: return null) / 1000.0 }
        return null
    }

    /** 收集某子树下所有带文本的节点（文本 + 屏幕坐标），调用方不回收传入的根节点。 */
    private fun collectTextNodes(n: AccessibilityNodeInfo, out: MutableList<Pair<String, Rect>>) {
        val t = n.text?.toString()?.trim().orEmpty()
        if (t.isNotEmpty()) {
            val r = Rect()
            n.getBoundsInScreen(r)
            out.add(t to r)
        }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            collectTextNodes(c, out)
            c.recycle()
        }
    }

    /** 抓附近的人：先进附近页（1.0.11：gotoNearbyPage，首页→顶部“附近”子 tab，兜底“更多”），
     *  等 3 秒加载，提当前屏的人（最多 20 个）。
     *  1.0.39：边滚边收——只读当前屏时 RecyclerView 只渲染屏上那几项，屏上 6 个
     *  就只报 6 个，底下的人永远看不到。现每屏提取后往下滚一屏再提，按名字去重
     *  （有距离的优先），最多滚 4 屏、最多收 20 人；滚不动或连续两屏没新人就停。
     *  名单以 nearby_list 事件发回服务器；回执 detail 是 "nearby:N"。
     *  进不去附近页报 no_nearby_tab；列表为空报 nearby_empty。 */
    private fun listNearby(): Pair<Boolean, String> {
        val (ok, launchDetail) = launchAndSettle()
        if (!ok) return false to launchDetail
        MomoBridge.log("list_nearby: launched ($launchDetail)")
        // 1.0.24：已经在附近人列表上就别重进——重进会洗牌重排，名单全变。
        // liu 2026-11-09 10:22 纠正：他自己打开陌陌名单不刷新、可以一直往下翻；
        // 我每次 list_nearby 都 gotoNearbyPage() 重进一次，名单就全变了，根本打不开人。
        val navDetail = if (isOnNearbyPeopleList()) {
            MomoBridge.log("list_nearby: already on nearby people list, skipping gotoNearbyPage")
            "already_on_list"
        } else {
            gotoNearbyPage() ?: return false to "no_nearby_tab"
        }
        MomoBridge.log("list_nearby: nav $navDetail")
        Thread.sleep(3000)
        // 1.0.39：边滚边收，跨屏去重
        val merged = LinkedHashMap<String, NearbyPerson>()
        var noNewScreens = 0
        for (screen in 0 until 5) {
            val root = rootInActiveWindow ?: return false to "no_window"
            try {
                val people = extractNearbyPeople(root)
                var added = 0
                for (p in people) {
                    val prev = merged[p.name]
                    val prevHasDist = prev?.distanceKm != null
                    val newHasDist = p.distanceKm != null
                    if (prev == null || (!prevHasDist && newHasDist) ||
                        (prevHasDist == newHasDist && prev?.online == "unknown" &&
                            p.online != "unknown")) {
                        if (prev == null) added++
                        merged[p.name] = p
                    }
                }
                MomoBridge.log("list_nearby: screen $screen extracted ${people.size}, merged ${merged.size} (+$added)")
                if (merged.size >= 20) break
                if (added == 0) {
                    noNewScreens++
                    if (noNewScreens >= 2) break
                } else {
                    noNewScreens = 0
                }
                if (screen == 4) break
                if (!scrollNearbyPeopleListForward(root)) {
                    MomoBridge.log("list_nearby: cannot scroll further, stopping")
                    break
                }
                Thread.sleep(1500)
            } finally {
                root.recycle()
            }
        }
        val people = merged.values.toList()
        val arr = org.json.JSONArray()
        for (p in people) {
            arr.put(JSONObject().apply {
                put("name", p.name)
                if (p.distanceKm != null) put("distance_km", p.distanceKm)
                if (p.age != null) put("age", p.age)
                // 1.0.22：在线状态（调用方优先聊 online / recent 的人）。
                put("online", p.online)
                if (p.lastActiveMin != null) put("last_active_min", p.lastActiveMin)
            })
        }
        postEvent(JSONObject().apply {
            put("type", "nearby_list")
            put("people", arr)
        })
        if (people.isEmpty()) return false to "nearby_empty"
        return true to "nearby:${people.size}"
    }

    /** 1.0.39：把附近人列表（竖向 RecyclerView）往下滚一屏。附近页有两个滚动
     *  列表：大卡片轮播（横向，宽 0 屏外一页）+ 竖向人名列表。只滚竖向那个——
     *  认高大于宽、且子项最多的可滚动列表；横向轮播滚了也刷不出新人。返回
     *  是否成功滚了。调用方负责在滚完后等列表沉淀再提人。 */
    private fun scrollNearbyPeopleListForward(root: AccessibilityNodeInfo): Boolean {
        val lists = findAllScrollableLists(root)
        var best: AccessibilityNodeInfo? = null
        var bestScore = -1
        for (list in lists) {
            val r = Rect()
            list.getBoundsInScreen(r)
            val vertical = r.height() > r.width()
            val kids = list.childCount
            val score = if (vertical) kids else -1
            if (score > bestScore) {
                bestScore = score
                best?.recycle()
                best = list
            } else {
                list.recycle()
            }
        }
        if (best == null) return false
        return try {
            val ok = best.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            MomoBridge.log("scrollNearbyPeopleListForward: scrolled=$ok (kids=$bestScore)")
            ok
        } finally {
            best.recycle()
        }
    }

    /** 收集树里所有可滚动的列表容器（1.0.14，附近页用）：附近页的 ViewPager 里
     *  有两个 RecyclerView——大卡片轮播（宽 0，屏外一页）+ 竖向人名列表，
     *  只取第一个会取到大卡片轮播（里面没距离，整页解析全空，再回落整树
     *  按距离分组就会张冠李戴：冷人的 0.9km 就是这么来的，敲敲弹卡上
     *  小玉儿的“相距0.9km”被配给了冷人）。收集到一个列表后不往其子树里
     *  找（列表不会嵌套列表）。返回的节点调用方负责回收。 */
    private fun findAllScrollableLists(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo): Boolean {
            val cls = n.className?.toString() ?: ""
            if ((cls.contains("RecyclerView") || cls.contains("ListView")) && n.isScrollable) {
                out.add(n)
                return true // 不往列表里找列表
            }
            var found = false
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                if (walk(c)) found = true else c.recycle()
            }
            return found
        }
        walk(root)
        return out
    }

    /** 从附近页当前屏提取人（1.0.14 改准）。附近页有两个滚动列表（大卡片轮播
     *  + 竖向人名列表），两个都按子项解析（大卡片没距离，只出名字+年龄；
     *  人名列表出名字+距离+年龄；同名去重，有距离的优先）。不再回落到整树
     *  按距离分组——那是 0.9km 张冠李戴的根源（敲敲弹卡上小玉儿的
     *  “相距0.9km”被配给了冷人，真实距离是资料页上的 6.11km）。
     *  去重，最多 20 人。 */
    private fun extractNearbyPeople(root: AccessibilityNodeInfo): List<NearbyPerson> {
        val out = LinkedHashMap<String, NearbyPerson>()
        val lists = findAllScrollableLists(root)
        if (lists.isEmpty()) {
            // 没有滚动容器：附近页一定有列表，空着报空（不再整树兜底）
            return emptyList()
        }
        for (list in lists) {
            try {
                for (i in 0 until list.childCount) {
                    val item = list.getChild(i) ?: continue
                    try {
                        parseNearbyCard(item)?.let { p ->
                            val prev = out[p.name]
                            // 1.0.22：去重时，有距离的优先（原规则不变）；距离有无相同
                            // 时，已知在线状态的优先（别让大卡片里没状态的版本盖掉
                            // 人名列表里带"在线/X分钟前"的版本）。
                            val prevHasDist = prev?.distanceKm != null
                            val newHasDist = p.distanceKm != null
                            if (prev == null || (!prevHasDist && newHasDist) ||
                                (prevHasDist == newHasDist && prev?.online == "unknown" &&
                                    p.online != "unknown")) {
                                out[p.name] = p
                            }
                        }
                    } finally {
                        item.recycle()
                    }
                    if (out.size >= 20) break
                }
            } finally {
                list.recycle()
            }
            if (out.size >= 20) break
        }
        return out.values.toList()
    }

    /** 解析一张附近人名片（1.0.14 改准）：名字取卡片内最靠上的像人名文本；
     *  距离和年龄尽力抓（抓不到就空）。大卡片里没有距离，距离留空，别去
     *  别的卡片上借（冷人的 0.9km 就是借来的，真实是 6.11km）。
     *  没有名字返回 null（不是人名片，跳过）。 */
    private fun parseNearbyCard(item: AccessibilityNodeInfo): NearbyPerson? {
        val texts = mutableListOf<Pair<String, Rect>>()
        collectTextNodes(item, texts)
        var dist: Double? = null
        var age: Int? = null
        // 1.0.22：在线状态——只认本卡片内的状态文案，别去别的卡片上借
        // （1.0.14 的教训：借来的距离张冠李戴，状态同理）。
        // 优先级：在线 > 最近（刚刚/X分钟前）> 离线（离线/X小时前/X天前）> 未知。
        // "离线"不含"在线"子串，两者不会误判；"在线聊"含"在线"，同样算在线。
        var online = "unknown"
        var lastActiveMin: Int? = null
        for ((t, _) in texts) {
            if (dist == null) dist = parseDistance(t)
            if (age == null) {
                AGE_RE.matchEntire(t)?.groupValues?.get(1)?.toIntOrNull()?.let {
                    if (it in 16..80) age = it
                }
            }
            when {
                t.contains("在线") -> { online = "online"; lastActiveMin = 0 }
                t.contains("刚刚") -> if (online != "online") {
                    online = "recent"; lastActiveMin = 0
                }
                MIN_AGO_RE.find(t) != null -> if (online != "online") {
                    online = "recent"
                    lastActiveMin = MIN_AGO_RE.find(t)?.groupValues?.get(1)?.toIntOrNull()
                }
                t.contains("离线") || HOUR_AGO_RE.containsMatchIn(t) ||
                    DAY_AGO_RE.containsMatchIn(t) -> if (online == "unknown") {
                    online = "offline"
                }
            }
        }
        val name = texts.filter { looksLikeName(it.first) }
            .minByOrNull { it.second.top }?.first ?: return null
        return NearbyPerson(name, dist, age, online, lastActiveMin)
    }

    /** 当前是不是在和某人的聊天里（1.0.14）：输入框在 + 标题是这个人。 */
    private fun isInChatNow(peer: String): Boolean {
        val r = rootInActiveWindow ?: return false
        try {
            return findInput(r) != null && peerName(r) == peer
        } finally {
            r.recycle()
        }
    }

    /** 读资料页的真实距离（1.0.14）：tv_multi_info 如 "6.11km · 在线 · 265获赞 · 67粉丝"。
     *  列表里大卡片没距离，别再用借来的；openNearbyChat 成功后回执里带上真实距离。 */
    private fun readProfileDistance(root: AccessibilityNodeInfo): Double? {
        findFirst(root) { viewIdOf(it).contains("tv_multi_info") }?.let { tv ->
            val d = parseDistance(tv.text?.toString() ?: "")
            tv.recycle()
            if (d != null) return d
        }
        return null
    }

    private fun readProfileDistanceNow(): Double? {
        val r = rootInActiveWindow ?: return null
        try { return readProfileDistance(r) } finally { r.recycle() }
    }

    /** 子树里有没有某文本（1.0.14，findProfileGreetButton 用）：不回收传入的根节点。 */
    private fun subtreeHasText(n: AccessibilityNodeInfo, text: String): Boolean {
        if (n.text?.toString() == text) return true
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            val found = subtreeHasText(c, text)
            c.recycle()
            if (found) return true
        }
        return false
    }

    /** 资料页上真正能进聊天的“打招呼”按钮（1.0.14）：优先底部操作栏那个
     *  （viewId profile_tv_start_chat + 文本“打招呼”，在屏内）；其次底部
     *  操作栏容器 profile_layout_start_chat（里面是“打招呼”不是“关注”）；
     *  最后屏内可见的任意“打招呼/私信”。屏外的不要（ViewPager 里还有两个
     *  “打招呼”在屏幕下面，点它们没用——冷人第一次 open 就是点错了才超时）。
     *  返回可点击的节点（调用方负责回收），找不到返回 null。 */
    private fun findProfileGreetButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        fun visible(n: AccessibilityNodeInfo): Boolean {
            val r = Rect(); n.getBoundsInScreen(r)
            return r.top >= 0 && r.bottom <= screenH && r.height() > 0 && r.width() > 0
        }
        fun toClickable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            return if (n.isClickable) n else findClickableParent(n)
        }
        // 1. 底部操作栏：profile_tv_start_chat + “打招呼”
        findFirst(root) { n ->
            viewIdOf(n).contains("profile_tv_start_chat") && n.text?.toString() == "打招呼" &&
                visible(n) && !isPaymentNode(n)
        }?.let { tv ->
            val target = toClickable(tv)
            if (target != null) {
                if (target !== tv) tv.recycle()
                return target
            }
            tv.recycle()
        }
        // 2. 底部操作栏容器 profile_layout_start_chat（里面是“打招呼”不是“关注”）
        findFirst(root) { n ->
            viewIdOf(n).contains("profile_layout_start_chat") && visible(n) && !isPaymentNode(n) &&
                subtreeHasText(n, "打招呼")
        }?.let { return it }
        // 3. 屏内可见的任意“打招呼/私信/发消息”（DFS 顺序，屏外的已被 visible 滤掉）
        findFirst(root) { n ->
            val t = n.text?.toString() ?: ""
            val d = n.contentDescription?.toString() ?: ""
            (t == "打招呼" || t == "私信" || t == "发消息" ||
                d.contains("打招呼") || d.contains("私信")) &&
                visible(n) && !isPaymentNode(n)
        }?.let { tv ->
            val target = toClickable(tv)
            if (target != null) {
                if (target !== tv) tv.recycle()
                return target
            }
            tv.recycle()
        }
        return null
    }

    /** 找附近页里竖向的人名列表（1.0.14）：附近页有两个 RecyclerView（大卡片轮播
     *  + 人名列表），竖向的那个（高 > 宽、在屏内）才是人名列表。找不到返回 null。
     *  返回的节点调用方负责回收。 */
    private fun findNearbyList(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return findFirst(root) { n ->
            val cls = n.className?.toString() ?: ""
            if (!(cls.contains("RecyclerView") || cls.contains("ListView")) || !n.isScrollable) return@findFirst false
            val r = Rect(); n.getBoundsInScreen(r)
            r.width() > 0 && r.height() > r.width()
        }
    }

    /** 附近页人名列表滚一屏（1.0.14）：只滚竖向的人名列表，别滚到大卡片轮播或
     *  横向 ViewPager 上去。找不到竖向列表时回落到通用滚动。 */
    private fun scrollNearbyList(root: AccessibilityNodeInfo, forward: Boolean): Boolean {
        val list = findNearbyList(root) ?: findFirst(root) { n ->
            val cls = n.className?.toString() ?: ""
            (cls.contains("RecyclerView") || cls.contains("ListView")) && n.isScrollable
        } ?: findFirst(root) { it.isScrollable }
        if (list == null) return false
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val ok = list.performAction(action)
        list.recycle()
        return ok
    }

    /** 附近页人名列表滚回顶部（1.0.14）：往回滚最多 5 次，滚不动就停。 */
    private fun scrollNearbyListToTop() {
        repeat(5) {
            val root = rootInActiveWindow ?: return
            val moved = try { scrollNearbyList(root, false) } finally { root.recycle() }
            if (!moved) return
            Thread.sleep(800)
        }
    }

    /** 附近页人名列表往下滚一屏（1.0.14）。 */
    private fun scrollNearbyListForwardOnce(): Boolean {
        val root = rootInActiveWindow ?: return false
        try { return scrollNearbyList(root, true) } finally { root.recycle() }
    }

    /** 在附近列表里找某人的卡片（1.0.14）：先找当前屏；找不到就把列表滚回顶部
     *  再找，再往下滚四屏找（1.0.16：原来 2 屏；附近页是活的，会刷新滚动，
     *  人可能已滑出当前屏——小小美人鱼两次 peer_not_found 就是这个原因，
     *  贝贝妈咪也是名单 7 分钟过期后滚 2 屏没找到）。返回 (节点, 匹配方式)，
     *  调用方负责回收节点。 */
    /** 1.0.18：把当前屏的文本快照以 nearby_diag 事件发回服务器（走 MQTT，
     *  能进 relay 的 events.jsonl），同时记本地 log。注意：MomoBridge.log
     *  只到本地界面，到不了服务器，所以诊断必须走 postEvent。
     *  内容：文本节点数、前 15 条可见文本（单条 ≤20 字防刷屏）、是否含
     *  “附近”/“全国”、两者是否被选中（isSelected/isChecked，只能尽
     *  力判断——页签的选中态可能在父节点上，不保证抓到）。 */
    private fun postNearbyDiag(peer: String, stage: String) {
        val root = rootInActiveWindow
        if (root == null) {
            postEvent(JSONObject().apply {
                put("type", "nearby_diag")
                put("peer", peer)
                put("stage", stage)
                put("text_count", -1)
                put("texts", "(no window)")
            })
            MomoBridge.log("nearby_diag[$stage] peer=$peer: no window")
            return
        }
        var textCount = 0
        val texts = ArrayList<String>()
        var hasNearby = false
        var hasNational = false
        var nearbySelected = false
        var nationalSelected = false
        fun walk(n: AccessibilityNodeInfo) {
            val t = n.text?.toString()?.trim() ?: ""
            if (t.isNotEmpty()) {
                textCount++
                if (texts.size < 15 && t.length <= 20) texts.add(t)
                if (t.contains("附近")) {
                    hasNearby = true
                    if (n.isSelected || n.isChecked) nearbySelected = true
                }
                if (t.contains("全国")) {
                    hasNational = true
                    if (n.isSelected || n.isChecked) nationalSelected = true
                }
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c)
                c.recycle()
            }
        }
        try {
            walk(root)
        } catch (e: Exception) {
            MomoBridge.log("nearby_diag walk error: ${e.message}")
        } finally {
            root.recycle()
        }
        val summary = texts.joinToString(" | ").take(300)
        postEvent(JSONObject().apply {
            put("type", "nearby_diag")
            put("peer", peer)
            put("stage", stage)
            put("text_count", textCount)
            put("texts", summary)
            put("has_nearby", hasNearby)
            put("has_national", hasNational)
            put("nearby_selected", nearbySelected)
            put("national_selected", nationalSelected)
        })
        MomoBridge.log("nearby_diag[$stage] peer=$peer: texts=$textCount nearby=$hasNearby(sel=$nearbySelected) national=$hasNational(sel=$nationalSelected) [$summary]")
    }

    /** 1.0.18：数当前屏的文本节点数（列表是否加载出来的粗判据）。 */
    private fun countTextNodes(): Int {
        val root = rootInActiveWindow ?: return -1
        var count = 0
        fun walk(n: AccessibilityNodeInfo) {
            val t = n.text?.toString()?.trim() ?: ""
            if (t.isNotEmpty()) count++
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c)
                c.recycle()
            }
        }
        try {
            walk(root)
        } catch (_: Exception) {
        } finally {
            root.recycle()
        }
        return count
    }

    private fun findNearbyPeerRow(peer: String): Pair<AccessibilityNodeInfo?, String> {
        // 1.0.15：滚屏次数封顶——滚回顶部最多 5 次（scrollNearbyListToTop 里已有）、
        // 往下最多 4 屏（1.0.16：原来 2 屏，下面循环），另加总时长 20 秒兜底。
        // 4 屏约 6–7 秒，放得下 20 秒。1.0.20：open 已不再每次重进
        // （isOnNearbyPeopleList 命中就跳过 gotoNearbyPage，直接用已加载的列表），
        // 剩下的失败模式是人在列表里滑得更深了，多滚几屏就能找到。
        val startMs = System.currentTimeMillis()
        fun findOnce(): Pair<AccessibilityNodeInfo?, String> {
            val r = rootInActiveWindow ?: return null to ""
            try { return findPeerRow(r, peer) } finally { r.recycle() }
        }
        val (row, how) = findOnce()
        if (row != null) return row to how
        // 1.0.18：屏看着是空的（文本节点很少，列表可能还没加载出来）就先等
        // 3 秒再找一次，别直接去滚一个空列表。只重试一次。
        val firstCount = countTextNodes()
        if (firstCount in 0..4) {
            MomoBridge.log("findNearbyPeerRow: screen looks empty ($firstCount text nodes), waiting 3s and retrying once")
            Thread.sleep(3000)
            val (rowR, howR) = findOnce()
            if (rowR != null) return rowR to howR
        }
        // 滚回顶部再找
        MomoBridge.log("open_nearby_chat: peer not on screen, scrolling list to top")
        scrollNearbyListToTop()
        Thread.sleep(1000)
        val (row2, how2) = findOnce()
        if (row2 != null) return row2 to how2
        // 往下滚四屏找（1.0.16：原来 2 屏）
        for (i in 0 until 4) {
            if (System.currentTimeMillis() - startMs > 20_000) {
                MomoBridge.log("findNearbyPeerRow: timed out after ${System.currentTimeMillis() - startMs}ms")
                // 1.0.18：找遍了都没找到，发屏幕快照回服务器再报失败（不再瞎猜）
                postNearbyDiag(peer, "timeout")
                return null to ""
            }
            if (!scrollNearbyListForwardOnce()) break
            Thread.sleep(1200)
            val (row3, how3) = findOnce()
            if (row3 != null) return row3 to how3
        }
        // 1.0.18：找遍了都没找到，发屏幕快照回服务器再报失败（不再瞎猜）
        postNearbyDiag(peer, "not_found")
        return null to ""
    }

    /** 1.0.20：当前屏是不是已经是附近人列表。双重确认：① 用 listNearby
     *  同一套 extractNearbyPeople 能提出 ≥1 张人名片；② 屏上有“附近”页签
     *  且被选中（选中态可能在父节点上，父子都查）。
     *  两个都满足才算在列表上——首页轮播也可能提出人名片，但首页的
     *  “附近”子 tab 不会被选中；附近动态页的“附近”虽被选中，但动态
     *  卡片没有人名片结构，extractNearbyPeople 提不出来（时刻意只认卡片）。
     *  满足就跳过 gotoNearbyPage()，直接在当前屏找人——重进会洗牌重排，
     *  刚拉到的人就没了（1.0.18 诊断证实：19:43:10 拉到邪恶女巫。等
     *  6 人，19:43:48 重进后屏上是走过/失 忆等另一批人）。 */
    private fun isOnNearbyPeopleList(): Boolean {
        val root = rootInActiveWindow ?: return false
        try {
            var nearbySelected = false
            fun walk(n: AccessibilityNodeInfo) {
                val t = n.text?.toString()?.trim() ?: ""
                if (t.contains("附近")) {
                    if (n.isSelected || n.isChecked) nearbySelected = true
                    val p = n.parent
                    if (p != null) {
                        try {
                            if (p.isSelected || p.isChecked) nearbySelected = true
                        } finally {
                            p.recycle()
                        }
                    }
                }
                for (i in 0 until n.childCount) {
                    val c = n.getChild(i) ?: continue
                    walk(c)
                    c.recycle()
                }
            }
            walk(root)
            if (!nearbySelected) return false
            return extractNearbyPeople(root).isNotEmpty()
        } finally {
            root.recycle()
        }
    }

    /** 是不是停在某人的资料页上（1.0.37）：只认资料页专属 viewId
     *  （profile_tv_start_chat / profile_layout_start_chat / tv_multi_info），
     *  不认宽泛的“打招呼”文本——打招呼界面本身也有那文本，不能当信号。
     *  找到的节点内部回收，调用方不用管。 */
    private fun isOnProfilePage(root: AccessibilityNodeInfo): Boolean {
        findFirst(root) { n ->
            val vid = viewIdOf(n)
            vid.contains("profile_tv_start_chat") ||
                vid.contains("profile_layout_start_chat") ||
                vid.contains("tv_multi_info")
        }?.let { it.recycle(); return true }
        return false
    }

    /** 在附近页点开某人的资料卡，再点“打招呼/私信”进聊天。
     *  卡片一点就直接进聊天时也认。返回明细（成功为 nearby_chat_opened:<人名>）。
     *  1.0.14：
     *  - 先回主界面再进附近页（gotoNearbyPage 里已做，修第二次 open 报 no_nearby_tab）；
     *  - 人名找不到时把列表滚回顶部、再往下滚四屏找（1.0.16：原来 2 屏；修
     *    小小美人鱼两次 peer_not_found，附近页是活的，会刷新滚动）；
     *  - 资料页的“打招呼”认准底部操作栏那个（profile_tv_start_chat），屏外
     *    ViewPager 里的不要（修冷人第一次 nearby_enter_chat_timeout，点错了按钮）；
     *  - 点后确认输入框出现才算进聊天；超时从 8 秒放宽到 15 秒；
     *  - 成功时回执里带上资料页的真实距离（列表里大卡片没距离，别再用借来的）。
     *  1.0.16：点“打招呼”后开的是打招呼专用界面（chat_greet_head_container，
     *  裸名 chat_greet_name + 同一个 message_ed_msgeditor），不是正规聊天
     *  ——peerName 认它，waitForChat / isInChatNow 才不会再报
     *  nearby_enter_chat_timeout；sendText 直接在该界面里打字发免费文字，
     *  绝不点礼物卡（见 findSendButton 的 gift guard 和 PAY_KEYWORDS）。 */
    private fun openNearbyChat(peer: String): Pair<Boolean, String> {
        if (peer.isBlank()) return false to "empty_peer"
        // 1.0.15：全局时限 60 秒。openNearbyChat 最坏路径很长（安顿 + 回首页 +
        // 滚列表 + 点资料卡 + 找打招呼 + 等聊天），单条命令占工作线程太久会
        // 拖住后面所有命令；超时直接回 nearby_timeout，别硬撑到最后。
        val deadline = System.currentTimeMillis() + 60_000
        fun timedOut(): Boolean = System.currentTimeMillis() > deadline
        val (ok, launchDetail) = launchAndSettle()
        if (!ok) return false to launchDetail
        if (timedOut()) return false to "nearby_timeout"
        MomoBridge.log("open_nearby_chat: launched ($launchDetail)")
        // 1.0.20：先看当前屏是不是已经是附近人列表（调用方刚跑过
        // list_nearby，页面已加载）。若是，跳过 gotoNearbyPage()——重进会
        // 洗牌重排，刚拉到的人就不在屏上了；只在不在附近人列表上时才
        // 调 gotoNearbyPage()。结果发 nearby_diag（skip_reentry /
        // reentered）回服务器，以便验证。
        if (isOnNearbyPeopleList()) {
            postEvent(JSONObject().apply {
                put("type", "nearby_diag")
                put("peer", peer)
                put("stage", "skip_reentry")
                put("detail", "already_on_nearby_people_list")
            })
            MomoBridge.log("open_nearby_chat: already on nearby people list, skipping gotoNearbyPage")
            Thread.sleep(1000)
        } else {
            postEvent(JSONObject().apply {
                put("type", "nearby_diag")
                put("peer", peer)
                put("stage", "reentered")
                put("detail", "not_on_nearby_people_list")
            })
            MomoBridge.log("open_nearby_chat: not on nearby people list, entering via gotoNearbyPage")
            gotoNearbyPage() ?: return false to "no_nearby_tab"
            if (timedOut()) return false to "nearby_timeout"
            // 1.0.18：沉淀从 3 秒放到 5 秒，给附近列表留出加载时间。
            Thread.sleep(5000)
        }
        // 在附近列表里找人名卡片（精确 → 包含 → 描述），找不到就滚回来找（1.0.14）
        val (row, how) = findNearbyPeerRow(peer)
        if (row == null) return false to "nearby_peer_not_found"
        if (timedOut()) {
            row.recycle()
            return false to "nearby_timeout"
        }
        val target = if (row.isClickable) row else findClickableParent(row)
        if (target == null) {
            row.recycle()
            return false to "nearby_peer_no_clickable_parent"
        }
        MomoBridge.log("open_nearby_chat: hit row_$how")
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (target !== row) target.recycle()
        row.recycle()
        Thread.sleep(2000)
        // 卡片一点就直接进聊天了？
        if (isInChatNow(peer)) return true to "nearby_chat_opened:$peer"
        // 资料页：读真实距离（1.0.14，大卡片在列表里没距离）
        val profileDist = readProfileDistanceNow()
        val distSuffix = if (profileDist != null) ":dist=$profileDist" else ""
        if (profileDist != null) MomoBridge.log("open_nearby_chat: profile distance $profileDist km")
        // 资料页：找“打招呼”按钮点进去（1.0.14：认准底部操作栏那个，屏外的不要）
        // 1.0.15：尝试次数封顶 2 次（已有），每轮前先查全局时限。
        var clickedGreet = false
        for (attempt in 0 until 2) {
            if (timedOut()) return false to "nearby_timeout"
            val r = rootInActiveWindow ?: return false to "no_window"
            val btn = try { findProfileGreetButton(r) } finally { r.recycle() }
            if (btn == null) {
                MomoBridge.log("open_nearby_chat: no greet button (attempt ${attempt + 1}/2)")
                Thread.sleep(1500)
                continue
            }
            clickedGreet = true
            try { btn.performAction(AccessibilityNodeInfo.ACTION_CLICK) } finally { btn.recycle() }
            MomoBridge.log("open_nearby_chat: clicked greet btn (attempt ${attempt + 1}/2)")
            Thread.sleep(2500)
            if (isInChatNow(peer)) return true to "nearby_chat_opened:$peer$distSuffix"
        }
        if (!clickedGreet) return false to "no_message_button"
        // 1.0.15：等聊天也受全局时限管——剩不到 2 秒就不等了，直接超时。
        val remainMs = deadline - System.currentTimeMillis()
        if (remainMs < 2000) return false to "nearby_timeout"
        return if (waitForChat(peer, minOf(15000L, remainMs))) true to "nearby_chat_opened:$peer$distSuffix"
        else false to "nearby_enter_chat_timeout"
    }

    /** 抓消息列表：回到消息列表，当前屏提会话行，向下滚再提，直到滚到底或满 30 人。
     *  名单以 conversations_list 事件发回服务器；回执 detail 是 "conversations:N"。
     *  空列表报 conversations_empty。 */
    private fun listConversations(): Pair<Boolean, String> {
        val (ok, launchDetail) = launchAndSettle()
        if (!ok) return false to launchDetail
        MomoBridge.log("list_conversations: launched ($launchDetail)")
        // 1.0.34：安顿只退到主界面，不保证停在消息 tab——必须验证真在消息列表上
        // 再读行，否则会把马上聊推荐名当成会话发回去（2026-11-13 13:20，cmd 524
        // 发回 9 个推荐名：小玉儿、长发姑娘……，真会话一个没有）。错 tab 时报
        // wrong_tab，不发错误名单。
        // 1.0.36：那 9 个名其实是“已折叠消息”子页上的行（seq 7113 实测），
        // 行带 chatlist_item_tv_name，1.0.34 的严格行门拦不住；ensureMessageTab
        // 现先退折叠页再验骨架 + 选中态，错页时报 wrong_tab，不发错误名单。
        val tab = ensureMessageTab()
        if (tab != "ok") return false to tab
        val names = LinkedHashMap<String, Int>() // 人名 -> 未读数（去重，保序）
        var scrolls = 0
        while (names.size < 30) {
            val root = rootInActiveWindow ?: break
            try {
                extractConversationRows(root, names)
            } finally {
                root.recycle()
            }
            if (names.size >= 30) break
            val root2 = rootInActiveWindow ?: break
            val moved = try {
                scrollListForward(root2)
            } finally {
                root2.recycle()
            }
            if (!moved) break
            scrolls++
            Thread.sleep(1200)
            if (scrolls > 20) break // 兜底：防止无限滚
        }
        if (names.isEmpty()) return false to "conversations_empty"
        val arr = org.json.JSONArray()
        for ((name, unread) in names) {
            arr.put(JSONObject().apply {
                put("name", name)
                put("unread", unread)
            })
        }
        postEvent(JSONObject().apply {
            put("type", "conversations_list")
            put("conversations", arr)
        })
        return true to "conversations:${names.size}"
    }

    /** 从消息列表当前屏提取会话行。按滚动列表的子项分组：行内最靠上、偏左、
     *  像人名的短文本当名字（时间在右上角，用横向位置排除）；未读数尽力抓
     *  （描述含“未读”的数字，或行内单独的 1~2 位数字角标），抓不到记 0。
     *  没有滚动容器时不兜底（消息列表一定是 RecyclerView，整树收名字会把
     *  消息预览误当人名）。 */
    private fun extractConversationRows(root: AccessibilityNodeInfo, out: LinkedHashMap<String, Int>) {
        val list = findFirst(root) { n ->
            val cls = n.className?.toString() ?: ""
            (cls.contains("RecyclerView") || cls.contains("ListView")) && n.isScrollable
        } ?: findFirst(root) { it.isScrollable } ?: return
        try {
            for (i in 0 until list.childCount) {
                val item = list.getChild(i) ?: continue
                try {
                    parseConversationRow(item, out)
                } finally {
                    item.recycle()
                }
            }
        } finally {
            list.recycle()
        }
    }

    /** 解析一条消息列表行：名字取行内最靠上、偏左（中心 X < 75% 屏宽）的像人名文本；
     *  未读数取描述含“未读”的数字，次选行内单独的 1~2 位数字角标；没有名字返回。 */
    private fun parseConversationRow(item: AccessibilityNodeInfo, out: LinkedHashMap<String, Int>) {
        val texts = mutableListOf<Pair<String, Rect>>()
        var unread = 0
        fun walk(n: AccessibilityNodeInfo) {
            val t = n.text?.toString()?.trim().orEmpty()
            val d = n.contentDescription?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) {
                val r = Rect()
                n.getBoundsInScreen(r)
                texts.add(t to r)
            }
            if (d.contains("未读")) {
                Regex("(\\d+)").find(d)?.groupValues?.get(1)?.toIntOrNull()?.let { unread = it }
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c)
                c.recycle()
            }
        }
        walk(item)
        if (unread == 0) {
            for ((t, _) in texts) {
                if (Regex("^\\d{1,2}$").matches(t)) {
                    unread = t.toInt()
                    break
                }
            }
        }
        val name = texts.filter { (t, r) ->
            looksLikeName(t) && (r.left + r.right) / 2 <= screenW * 0.75
        }.minByOrNull { it.second.top }?.first ?: return
        // 1.0.40：系统入口行（异常账号消息过滤 / 已折叠消息）不是会话，
        // 不报回服务器——报回去调用方可能拿它当人去打开聊天，点进子页卡住。
        if (SYSTEM_ROW_NAMES.contains(name)) return
        if (!out.containsKey(name)) out[name] = unread
    }

    private fun findClickableParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var p = node.parent
        while (p != null) {
            if (p.isClickable) return p
            val next = p.parent
            p.recycle()
            p = next
        }
        return null
    }

    /** 发一条消息。返回 (成功, 说明)。
     *  newGreeting：true=新打招呼（计入每天 5 人），false=回消息（不计）；
     *  传 null 时沿用 1.0.23 的快照判断（条数为 0 就是新打招呼）。 */
    private fun sendText(peer: String, text: String, newGreeting: Boolean? = null): Pair<Boolean, String> {
        if (text.isBlank()) return false to "empty_text"
        // 1.0.7 快捷路径：已经在目标聊天里就跳过 openChat，直接打字；
        // 否则先确保打开该会话（明细透传，方便服务器端判断哪一步出问题）
        val (opened, openDetail) = if (isInChat(peer)) {
            true to "already_in_chat"
        } else {
            openChat(peer)
        }
        if (!opened) return false to "open_chat_failed:$openDetail"
        // 1.0.7：打字前停顿从 5~20 秒缩到 1~3 秒（见 RateLimiter.humanDelayMs），
        // 用户盯着看的时候 20 秒太显眼了；10 秒发送间隔不动。
        Thread.sleep(RateLimiter.humanDelayMs())
        val root = rootInActiveWindow ?: return false to "no_window"
        // 发送前快照：记下当前 message_root 条数和各条时间戳（发送校验用，见 snapshotChat）
        val before = snapshotChat(root)
        // 1.0.54：别再只靠快照判断新打招呼还是回消息——“收到的招呼”里
        // 对方那句招呼是卡片、不是消息节点，快照条数为 0，回消息会被误算
        // 成新打招呼（2026-12-03：回半兜糖占掉 1 个名额，第 5 个新打招呼
        // 陌路人被 rate_limited:daily_limit 挡住）。调用方直接传：
        // send_text 一律 false，open_nearby_chat 一律 true；null 才
        // 回落到 1.0.23 的快照判断。每天 5 人上限只计新打招呼，回消息不限制。
        val isNewGreeting = newGreeting ?: (before.count == 0)
        // 限速（防封号）：新打招呼计入每天 5 人上限，回消息不计。
        val (allowed, reason) = RateLimiter.canSend(prefs, isNewGreeting)
        if (!allowed) return false to "rate_limited:$reason"
        try {
            val input = findInput(root) ?: return false to "no_input"
            try {
                // 1.0.7：输入框里已经是要发的这句话（上次失败留下的草稿，见命令 17/18），
                // 就不再重复 setText，直接去点发送。
                val existing = input.text?.toString()?.trim().orEmpty()
                if (existing != text) {
                    // 先点一下输入框聚焦（陌陌输入文字后才会切换出发送按钮）
                    input.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    val args = Bundle().apply {
                        putCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text
                        )
                    }
                    if (!input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                        return false to "set_text_failed"
                    }
                }
            } finally {
                input.recycle()
            }
            // 1.0.7：setText 是异步的，单次 400ms 检查常读到空——命令 17/18 明明文字已进框
            // 却报 set_text_failed，文字留在框里没发出去。改为最多重试 4 次、每次间隔约 300ms，
            // 任一次读到文字即通过，不再一次读空就判失败。
            var textOk = false
            for (_attempt in 0 until 4) {
                Thread.sleep(300)
                val checkRoot = rootInActiveWindow ?: break
                try {
                    val input2 = findInput(checkRoot)
                    val cur = input2?.text?.toString()?.trim().orEmpty()
                    input2?.recycle()
                    // 1.0.16：输入框空着时 getText() 报的是提示语，不是真文字——正常聊天
                    // 是“请输入消息...”，打招呼界面是“礼貌地打个招呼...”（seq 601 实测）。
                    // 两个提示语都不算已输入，否则打招呼界面里 setText 失败也会被误判成功。
                    if (cur.isNotEmpty() && cur != "请输入消息..." && cur != "礼貌地打个招呼...") {
                        textOk = true
                        break
                    }
                } finally {
                    checkRoot.recycle()
                }
            }
            if (!textOk) return false to "set_text_failed"
            // 找发送按钮：输入文字后发送按钮才出现，所以要重新取一次 root
            val freshRoot = rootInActiveWindow ?: return false to "no_window"
            var sendMs = 0L
            try {
                val sendBtn = findSendButton(freshRoot)
                if (sendBtn == null) return false to "no_send_button"
                if (isPaymentNode(sendBtn)) {
                    sendBtn.recycle()
                    return false to "send_button_looks_like_payment"
                }
                sendMs = System.currentTimeMillis()
                sendBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                sendBtn.recycle()
            } finally {
                freshRoot.recycle()
            }
            Thread.sleep(800)
            RateLimiter.recordSend(prefs, isNewGreeting)
            // 发送校验（1.0.5）：发完后条数增加、或出现时间戳在发送时刻附近的新消息，就算成功。
            // 不再靠“在列表里找到发送的文字”校验——正文节点在无障碍树里永远是空的（见 snapshotChat）。
            val sent = checkSent(before, sendMs)
            postEvent(JSONObject().apply {
                put("type", "message")
                put("peer", peer)
                put("direction", "out")
                put("text", text)
            })
            // 1.0.28：记进 seenMessages，extractAndReport 再看到这条 out 就不
            // 重复上报（extractAndReport 从这版起也上报 out，见上面）。
            seenMessages.add("$peer|out|$text")
            if (seenMessages.size > 300) seenMessages.remove(seenMessages.first())
            // 1.0.8（liu 要求）：发完马上回消息列表，别在聊天里等——好立刻找下一个人发。
            // 只按一次返回（多按会退到陌陌首页或退出陌陌）；校验已在按返回之前完成。
            // 注意：若输入法键盘还弹着，这一下可能只收起键盘、未必退到列表；下次 openChat
            // 的 settleMomo 会再把界面安顿好，不影响继续发。
            performGlobalAction(GLOBAL_ACTION_BACK)
            Thread.sleep(800)
            // 1.0.25：新打招呼（isNewGreeting）发完别按 Home——按 Home 会退到主屏幕，
            // 附近人列表就丢了，下次 list_nearby 得重进、名单全刷（liu 2026-11-09 11:06
            // 纠正：他自己打开陌陌按返回回的是附近列表、不刷新，可以一直往下翻）。
            // 只按一次返回就停在附近列表/消息列表上，下次 open_nearby_chat 直接在当前
            // 列表里找人（isOnNearbyPeopleList 跳过重进），名单不刷。
            // 回消息（isNewGreeting=false）才按 Home：陌陌在前台时对方回消息不弹通知，
            // 服务器就看不见她的回复；回主屏幕后通知正常走，收件箱监视才能及时接上。
            if (isNewGreeting) {
                // 1.0.37：打招呼界面按返回后应回到附近列表，但实测常落在资料页
                // （打招呼界面是从资料页点“打招呼”进的，返回先回资料页）。
                // 资料页没有底部消息 tab，后续 open_chat/list_conversations 会
                // 报 wrong_tab（2026-11-15 雨燕、懂你两处撞上；临时解法是先跑
                // 一次 list_nearby 把导航重置回主 tab）。修法：返回后验是不是
                // 已在附近列表上；不是，且仍在聊天里（还有输入框，说明返回只收
                // 了键盘）或在资料页（有资料页专属 viewId），就再按一次返回；
                // 最多补按 2 次，每次都重验；验不出、或既不在列表也不在聊天/
                // 资料页上，就停手，不盲按。回消息分支不走这里（正常聊天返回
                // 去的是消息列表，没有资料页这一站）。
                // 1.0.38：1.0.37 的循环有两处不牢——(a) 在“不在聊天也不在资料
                // 页”时直接停手、从不验证，资料页检测一旦漏认（页面还在沉淀、
                // viewId 没进树）就会停在资料页上；(b) 循环结束不做最终确认，
                // 按完 800ms 就验，附近列表的 RecyclerView 可能还没填好，
                // isOnNearbyPeopleList（要求 extractNearbyPeople 非空）会把还在加
                // 载的列表误判成“不在列表上”，下一次 open_nearby_chat 就重进
                // 洗牌。改动：补按上限 2 次改 3 次（覆盖键盘还弹着的三段返回：
                // 收键盘 → 资料页 → 列表）；每次按完等 1200ms 让页面沉淀；
                // 循环结束仍未确认在列表上时，只等列表加载（最多 2.4 秒轮询），
                // 不再按返回——在列表上再按返回会退到首页。
                greetBackLoop@ for (_attempt in 0 until 3) {
                    if (isOnNearbyPeopleList()) break@greetBackLoop
                    val inChat = isInChatNow(peer)
                    if (!inChat) {
                        val r = rootInActiveWindow ?: break@greetBackLoop
                        try {
                            if (!isOnProfilePage(r)) break@greetBackLoop
                        } finally {
                            r.recycle()
                        }
                    }
                    MomoBridge.log("sendText: greet back landed on ${if (inChat) "chat" else "profile"}, pressing BACK again")
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    Thread.sleep(1200)
                }
                if (!isOnNearbyPeopleList()) {
                    // 未确认在列表上：可能只是列表还在加载。只等、不按返回。
                    var waited = 0
                    while (waited < 2400 && !isOnNearbyPeopleList()) {
                        Thread.sleep(800)
                        waited += 800
                    }
                    MomoBridge.log("sendText: greet back settle done, onNearbyList=${isOnNearbyPeopleList()}")
                }
            } else {
                performGlobalAction(GLOBAL_ACTION_HOME)
                Thread.sleep(500)
            }
            return if (sent) true to "sent" else true to "sent_unverified"
        } finally {
            root.recycle()
        }
    }

    private fun findSendButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestTop = -1
        var voiceBtn: AccessibilityNodeInfo? = null
        // 注意：遍历中不回收节点——候选节点 best 可能在子树里，提前回收会坏掉；
        // 单次发送漏几个节点对象可接受。
        fun walk(n: AccessibilityNodeInfo) {
            val t = n.text?.toString() ?: ""
            val d = n.contentDescription?.toString() ?: ""
            val vid = viewIdOf(n)
            val looksSend = t == "发送" || d.contains("发送") ||
                vid.lowercase().contains("send")
            // 1.0.16：绝不把礼物按钮当发送按钮。打招呼界面输入框左边就是
            // input_greet_gift_btn（seq 601），点它会进付费礼物流程；两张礼物卡
            // （card_left_bg / card_right_bg，39/168 陌陌币）同理，绝不能点。
            // 找不到真正的发送按钮时宁可报 no_send_button，也别猜着点。
            val isGift = vid.lowercase().contains("gift")
            if (looksSend && !isGift && n.isClickable && !isPaymentNode(n)) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.top > bestTop) {
                    bestTop = r.top
                    best = n
                }
            }
            // 兜底：依据 2026-11-06 真机 Dump，输入框左侧是 message_btn_gotoaudio（语音按钮）；
            // 陌陌在输入文字后把语音按钮换成发送按钮（无“发送”字样、viewId 里也没有 send）。
            // 调用方 sendText 已先确认输入框里有文字才走到这里，不会误触语音输入。
            if (voiceBtn == null && vid == ID_BTN_GOTO_AUDIO && n.isClickable && !isPaymentNode(n)) {
                voiceBtn = n
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { walk(it) }
            }
        }
        walk(root)
        return best ?: voiceBtn
    }

    private data class ChatSnapshot(val count: Int, val times: List<String>)

    /** 数当前聊天里的 message_root 条数，并收集各条的时间戳文本（供发送校验用）。
     *  注意：只数条数和时间戳，不读正文——陌陌的消息正文节点 message_tv_layouttextview
     *  在无障碍树里永远是空的（真机 Dump seq 98：14:26 旧消息和 19:49 发出的“在干嘛呢”
     *  正文都为空，陌陌自绘文字不暴露文本），正文只能靠通知拿。 */
    private fun snapshotChat(root: AccessibilityNodeInfo): ChatSnapshot {
        var count = 0
        val times = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo) {
            when (viewIdOf(n)) {
                ID_MSG_ROOT -> count++
                ID_MSG_TIMESTAMP -> {
                    n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { times.add(it) }
                }
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c)
                c.recycle()
            }
        }
        walk(root)
        return ChatSnapshot(count, times)
    }

    /** 发送校验（1.0.5）：发完后 message_root 条数增加、或出现时间戳在发送时刻附近
     *  （±3 分钟）的新消息，就算成功；否则报 sent_unverified。 */
    private fun checkSent(before: ChatSnapshot, sendMs: Long): Boolean {
        val root = rootInActiveWindow ?: return false
        return try {
            val after = snapshotChat(root)
            after.count > before.count ||
                after.times.any { isNearNow(it, sendMs) }
        } finally {
            root.recycle()
        }
    }

    /** 时间戳是否在发送时刻附近（±3 分钟）。时间戳形如 "11-06 19:49  11.65km"，
     *  没有年份，按今年算；跨年（时间戳是去年 12 月 31 日）时按去年再算一次。 */
    private fun isNearNow(ts: String, sendMs: Long): Boolean {
        val m = Regex("^(\\d{2})-(\\d{2}) (\\d{1,2}):(\\d{2})").find(ts) ?: return false
        val (mo, d, h, mi) = m.destructured
        val now = java.util.Calendar.getInstance().apply { timeInMillis = sendMs }
        val year = now.get(java.util.Calendar.YEAR)
        val tsCal = java.util.Calendar.getInstance().apply {
            set(year, mo.toInt() - 1, d.toInt(), h.toInt(), mi.toInt(), 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        var diffMin = (sendMs - tsCal.timeInMillis) / 60000
        if (diffMin < -3) {
            tsCal.set(java.util.Calendar.YEAR, year - 1)
            diffMin = (sendMs - tsCal.timeInMillis) / 60000
        }
        return kotlin.math.abs(diffMin) <= 3
    }

    private fun postEvent(ev: JSONObject) {
        ev.put("at", java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US)
            .format(java.util.Date()))
        MomoBridge.postEvent(ev)
    }
}
