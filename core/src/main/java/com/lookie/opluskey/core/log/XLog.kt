package com.lookie.opluskey.core.log

import android.util.Log
import com.lookie.opluskey.core.TokenSyntax
import com.lookie.opluskey.core.VERBOSE_LOG
import io.github.libxposed.api.XposedModule

/**
 * 日志统一出口。
 *
 * ## 五档各管一件事
 *
 * | 档 | 语义 | 什么时候用 |
 * | --- | --- | --- |
 * | [e] | 这件事没做成，且**没有兜底** | 签名闸拒装、接管点一个都没装上、动作执行失败 |
 * | [w] | 降级、跳过、拿不到，但**已经兜住** | 候选落空、配置读不到走默认、某条通道不通 |
 * | [i] | 正常进展 | 装上了、注册完成、请求已发出、动作已执行 |
 * | [d] | 只对开发有用 | 反射候选逐个试、每帧几何、逐行 shell 输出 |
 *
 * ## 两条硬约束（决定了档位不能随便挑）
 *
 * 1. **`(system)` 侧 `i` 与 `d` 都进不了 LSPosed 日志页** —— 实测见 `docs/device/lsposed.md`
 *    十五：同一份 debug 包，`XLog.i` 在 `com.oplus.gesture*` 侧正常落盘，在 `(system)` 侧被
 *    进程级日志级别整档挡掉；那里只有 `w` 会留下。所以**跑在 system_server 里的判据行只能写
 *    [w]**，降到 [i] 等于把它删掉。判据是「这段代码会不会在注入目标进程里执行」。
 * 2. **[d] 在 release 里被 `VERBOSE_LOG=false` 编译期消除（不分进程）**，因此凡是
 *    「用户报毛病时要靠它判案」的行都不能挂在 [d] 上。[i] 常驻，不受这个开关影响。
 *
 * 一句话：**判据留在 [w]，正常进展写 [i]，只有开发和噪音走 [d]**。
 */
object XLog {
    /** LSPosed 日志页里按这个 TAG 过滤。 */
    private const val TAG = "OplusKey"

    @Volatile
    private var module: XposedModule? = null

    fun bind(module: XposedModule) {
        this.module = module
    }

    /**
     * 详细日志（仅 debug 构建）。必须 `inline`：只有内联进调用点，`if (VERBOSE_LOG)` 才能在
     * 编译期把整段连同字符串字面量一起消掉。参数不是函数类型会触发 `NOTHING_TO_INLINE`，
     * 内联收益在死代码消除而非调用开销，故显式压掉。
     *
     * 注意：这个重载**只管得住字面量**。传进来的 `String` 在调用点就已经求值了 ——
     * release 下 `if (VERBOSE_LOG)` 把函数体消掉，但拼串照跑。参数是「拼出来的」时用
     * [d] 的 lambda 重载）。
     */
    @Suppress("NOTHING_TO_INLINE")
    inline fun d(msg: String) {
        if (VERBOSE_LOG) write(Log.DEBUG, msg, null)
    }

    /**
     * [d] 的**惰性**版：只有真要打这一行时才求值。
     *
     * 用在「参数本身要花点钱」的地方 —— 典型是把一个对象摊平成字符串（Join / 遍历 Bundle /
     * `flattenToShortString()`），而那条路径每次按键、每条消息都走。
     */
    @Suppress("NOTHING_TO_INLINE")
    inline fun d(msg: () -> String) {
        if (VERBOSE_LOG) write(Log.DEBUG, msg(), null)
    }

    /**
     * 正常进展 —— 「这件事按预期发生了」。
     *
     *  常驻（不像 [d] 那样受 `VERBOSE_LOG` 门控）：这类行回答的是「走到哪一步了」，
     *  用户报问题时缺了它只能靠猜。宿主 / 界面 / 命令三侧都读得到。
     *
     *  **不许在 system_server 里用**：那一侧的 `i` 进不了日志页（见类注释第 1 条），
     *  写在 `inject/` 里的判据行要留在 [w]。
     */
    fun i(
        msg: String,
        tr: Throwable? = null,
    ) = write(Log.INFO, msg, tr)

    /**
     * 降级 / 跳过 / 拿不到 —— 事情没按最顺的路走，但**已经被兜住**，用户侧后果有限。
     *
     *  这一档同时是「判据级」：`(system)` 侧只留 `w` 及以上，所以注入侧判「这次按键是不是
     *  侧键、判成什么手势、接管点装没装上」只能写在这里。
     */
    fun w(
        msg: String,
        tr: Throwable? = null,
    ) = write(Log.WARN, msg, tr)

    /**
     * 失败且**没有兜底** —— 功能已经不可用，用户会直接看到「按了没反应」。
     *
     *  别再拿它当「带异常的日志」用：异常但已兜住的（候选全落空、某条通道不通）是 [w]。
     */
    fun e(
        msg: String,
        tr: Throwable? = null,
    ) = write(Log.ERROR, msg, tr)

    /** 导出用的内存环形缓冲：只留最近 [BUFFER_MAX] 条（**本进程**的日志）。 */
    private const val BUFFER_MAX = 2000

    /** [lastStack] 最多留这么多字符 —— 一条栈通常一两千字符，这个上限够放下半个深链。 */
    private const val LAST_STACK_MAX = 8_000

    /**
     * 同内容合并的时间窗（毫秒）—— 以**最后一次**合并为基准往后滚。
     *
     *  1 秒：同一阵连击、同一拍里反复重试都落在里面；而「上一次按压」与下一次之间必然隔着
     *  别的行（判据链本身就把每一次按压写成了好几行），不会跨按压把两次算成一次。
     *  时间窗收得再短就失去意义（连击本来就几十毫秒一条），再长则会把“两次不同的动作”
     *  说成一次。
     */
    private const val MERGE_WINDOW_MS = 1_000L

    /**
     * 缓冲本体 —— **`ArrayDeque` + 一把锁**，不用并发队列。
     *
     *  `ConcurrentLinkedDeque.size()` 是 O(n) 遍历，而这里每条日志都要按它裁一次上界：
     *  满载 2000 条时，单条日志白跑两千次节点访问，而 `w` 这条路径就在按键热路径上。
     *  锁里只做「加一条 / 裁一条」，临界区是常数级；日志本来就是各个线程都在写，
     *  一把短锁比一条 O(n) 的遍历便宜得多（也不能用计数器近似 —— 见下面 [write] 里那段说明）。
     */
    private val buffer = ArrayDeque<String>(BUFFER_MAX)

    private val stamp =
        java.time.format.DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

    /**
     * 缓冲本体的**溢出计数** —— 从进程起来到现在，被 [BUFFER_MAX] 挤掉了多少条。
     *
     *  导出时写进文件头（见 `LogPull.header`）：一份长日志缺了开头时，得能看出是「没发生过」
     *  还是「发生过但被裁了」。原先这件事静默无痕，排查时最容易被误读。
     */
    private var dropped = 0L

    /**
     * 最近一次带异常的日志那一份**完整堆栈**（缓冲里只留「类型 + message」，见 [write]）。
     *
     *  另存一格而不是塞进缓冲：一条栈动辄几百行，进环形缓冲会把整段判据行挤掉；而真出异常时
     *  那一条栈恰恰是最需要看的。导出时附在文件末尾（见 `LogPull.header` / `ConfigTransfer`）。
     */
    @Volatile
    private var lastStack: String? = null

    /**
     * 同内容合并的账 —— 上一笔可合并的那一行是什么、已经重复了几次、落在缓冲的哪一格。
     *
     *  键是 `优先级 + 正文`：同一句判据行在短时间内反复出现（连击、每拍重试、同一失败反复打）时，
     *  它会被并成一条，靠末尾的「（同内容共 N 次）」说明次数。
     *
     *  ## 为什么在出口合并，而不让调用点自己去重
     *
     *  判据行的字面量是接口（AGENTS.md 一、2），调用点一个字都不能改；而去重口径只该有一份 ——
     *  散到各调用点就是「有的路径合了、有的没合」，用户日志反而更难读。
     *
     *  ## 为什么必须在**格式化之前**判
     *
     *  这条路径的真正开销不在写盘，而在每次都要 `LocalDateTime.now().format(stamp)` 再走三处
     *  出口（logcat / 框架日志 / 缓冲）—— 那三次都是跨进程。合并如果做在拼完之后，就只剩
     *  「缓冲少一行」，CPU 一点没省。所以命中合并时**直接返回**，不格式化、不发任何一处。
     *
     *  ## 为什么可以「不落地」中间的重复
     *
     *  合并的是**紧挨着的同一句**，而且窗口只有 [MERGE_WINDOW_MS]：同一个按压的连击、同一拍
     *  的重试落在里面，而「上一次按压」与「下一次按压」之间必然隔着别的行（以及几十毫秒以上），
     *  不会跨按压并在一起。所以时间线的先后与「这一下发生了什么事」都未变 —— 只是不再用它
     *  占满整个缓冲（旧行为下 2000 条的环形缓冲会被一句重复彻底冲掉）。
     */
    private var mergeKey: String? = null

    /** [mergeKey] 那一笔已重复的总次数（含第一次）。 */
    private var mergeCount = 0

    /** [mergeKey] 那一笔在缓冲里的下标（`-1` = 还没落过 / 已被裁掉）。 */
    private var mergeIndex = -1

    /** [mergeKey] 那一笔落缓冲时的**原始**正文（含时间戳前缀）—— 不改写，次数另拼。 */
    private var mergeBase: String? = null

    /** 最近一次合并（或建立账）的时刻（`uptimeMillis`）—— 超过 [MERGE_WINDOW_MS] 就另起一笔。 */
    private var mergeLastAt = 0L

    /** 被挤掉的条数（见 [dropped]）。 */
    fun droppedLines(): Long = synchronized(buffer) { dropped }

    /** 最近一次异常的完整堆栈；`null` = 这个进程里还没出过带 `Throwable` 的日志。 */
    fun lastStack(): String? = lastStack

    /** 导出用：把缓冲拼成文本（**本进程**）。另外两个进程那份由 `wire/LogWire` 一问一答收上来。 */
    fun snapshot(): String = synchronized(buffer) { buffer.joinToString("\n") }

    /**
     * 缓冲里的每一行（拷贝一份快照）。
     *
     *  分片回给设置页时按**行**切：切在行中间会把时间戳劈开，拼回去也对不齐。
     *  拷贝而不是直接遍历 `buffer`（并发队列）：边读边有人在后面写，会把「这次导出的行数」
     *  与「实际拼出来的行数」弄成两个值。
     */
    fun lines(): List<String> = synchronized(buffer) { ArrayList(buffer) }

    /**
     * 单测用：把缓冲与合并账本清回开机状态。
     *
     *  `XLog` 是 `object`，同一趟 JVM 里的几个 `@Test` 共用同一份缓冲 —— 不清的话
     * 「合并了几次」会被上一个用例带过来。只给测试用，生产代码不应调用。
     */
    internal fun clearForTest() {
        synchronized(buffer) {
            buffer.clear()
            dropped = 0
            forgetMerge()
        }
    }

    /** 单测用：缓冲上界（核对「合并之后不会被环形裁剪吃掉」那条用例）。 */
    internal val BUFFER_MAX_FOR_TEST: Int get() = BUFFER_MAX

    /**
     * 日志的实际出口 —— 判据级日志**必须**走 [w]（或直接带 priority 走这里），`d` 在 release 里
     * 会被编译期消除、在 LSPosed 日志页里也整档看不到（AGENTS.md 二、1.2）。
     *
     *  `priority` 逐字透传给 `Log` / 框架日志，所以 `(system)` 侧的过滤行为与 `Log` 一致。
     */
    fun write(
        priority: Int,
        msg: String,
        tr: Throwable?,
    ) {
        //  `Throwable.toString()` 只给类型名 + 自己的 message，而 `InvocationTargetException`
        //  的 message 恒为 null —— 反射调用失败的根因全在 cause 里，只存 toString 等于把
        //  「为什么失败」丢掉。这里按 cause 链拼类型 + message（不存完整堆栈，避免爆缓冲）。
        val text = "$msg${tr?.let { " | " + causeChain(it) } ?: ""}"
        //  同内容合并的判据放在**最前面**（见 [mergeKey] 那段注释）：命中就不拼时间戳、不走出口。
        //  带 `Throwable` 的一律不合并 —— 那是异常现场，每条都有自己的栈，挤掉一条就是抹一处出事点。
        if (tr == null && tryMerge(priority, text)) return
        // 三处出口（缓冲 / logcat / 框架日志）都是尽力而为、失败即丢，绝不影响调用方。
        // 用 runCatching 是明确的丢弃语义，不是 AGENTS.md 五之二 2 禁的「以保护代 catch」。
        runCatching {
            //  上界靠「先加再按数裁」，**不靠单独的计数器**：计数器与缓冲的增删不是同一次原子操作，
            //  并发下会偏低 / 偏高，环形缓冲于是少留几条、或多涨出去不受 [BUFFER_MAX] 约束
            //  （高频 `d` 路径尤其明显）。所以这里在**同一把锁**里加与裁 —— 计数与裁剪是一件事。
            synchronized(buffer) {
                val line = "${level(priority)} ${java.time.LocalDateTime.now().format(stamp)} $text"
                buffer.addLast(line)
                //  新一笔的账建在这里：它记的是「缓冲里现在这一条」，合并时只改它末尾的次数。
                if (tr == null) {
                    mergeKey = "${priority}\u0000$text"
                    mergeCount = 1
                    mergeBase = line
                    mergeIndex = buffer.lastIndex
                    mergeLastAt = nowMs()
                } else {
                    forgetMerge()
                }
                while (buffer.size > BUFFER_MAX) {
                    buffer.removeFirst()
                    //  裁掉的那一条要计数（见 [dropped]）：没有这个数，导出时看不出开头缺了一截
                    dropped += 1
                    //  被裁掉的那一条可能正是账本指向的那一格 ⇒ 整体前移一位；移出表外就作废
                    if (mergeCount > 0) {
                        mergeIndex -= 1
                        if (mergeIndex < 0) forgetMerge()
                    }
                }
                //  刚建账那一条自己就被裁掉 ⇒ 账本没地方可改，直接作废（下一次同内容重开一条）。
                //  不可能发生（先 addLast 再裁，裁完至少还剩这一条），但留着这一行是为了「账本指针
                //  失效时必须自愈」这条不变式：缓冲空了还带着账本，后面的改写会找不到位置。
                if (mergeCount > 0 && buffer.isEmpty()) forgetMerge()
            }
            //  完整堆栈另存一格（见 [lastStack]）。取栈有成本，但这条路径只在真出异常时走一次，
            //  而缓冲里那一行只有「类型 + message」—— 没有这一份，栈就彻底没了。
            //
            //  **超长时不能只留头**：`Log.getStackTraceString` 把「Caused by / 根因」放在**最末**，
            //  从尾部 `take` 会把根因整段切掉，只剩一串自己的调用链 —— 那时日志看不出真正失败的原因。
            //  所以超长就留头留尾，中间标一句「已截断」。
            if (tr != null) lastStack = clipStack("$msg\n${Log.getStackTraceString(tr)}")
        }
        runCatching { Log.println(priority, TAG, text) }
        module?.let { m ->
            runCatching {
                if (tr == null) m.log(priority, TAG, msg) else m.log(priority, TAG, msg, tr)
            }
        }
    }

    /**
     * 命中同内容合并则把次数写到那一条末尾并返回 `true`；没命中返回 `false`（由 [write] 新增一行）。
     *
     *  全部在一把锁里做完：读账本、改缓冲里那一格。窗口过了或键不同就**不合并** ——
     *  这条路径宁可多留一行，也不能把跨了一件事的两条重复拽成一条。
     *
     *  改写靠 [mergeIndex] 直取，**不用 `lastIndexOf`**：那条是 O(n) 全表扫描，而它就在高频
     *  路径上 —— 同一句刷 1000 遍就是 1000×n 的比对，正好是这次要省掉的那种开销。
     */
    private fun tryMerge(
        priority: Int,
        text: String,
    ): Boolean =
        synchronized(buffer) {
            val key = "${priority}\u0000$text"
            if (key != mergeKey || mergeCount <= 0) return@synchronized false
            val now = nowMs()
            if (now - mergeLastAt > MERGE_WINDOW_MS) return@synchronized false
            val at = mergeIndex
            val base = mergeBase
            if (at < 0 || base == null || at >= buffer.size) {
                forgetMerge()
                return@synchronized false
            }
            mergeCount += 1
            mergeLastAt = now
            //  时间戳保留**第一次**那一条的：它回答的是「这件事从什么时候开始」，
            //  改成最后一次会把一串早就开始的重复说成刚发生。
            buffer[at] = "$base（同内容共 $mergeCount 次）"
            true
        }

    /**
     * 现在的毫秒数 —— 生产走 [android.os.SystemClock.uptimeMillis]，单测可覆盖。
     *
     *  单测跑在 JDK 上，`SystemClock` 是空壳、恒返 0，时间窗那一支就永远走不到
     *  「窗口过期」那个分支 —— 那正是最该钉住的边界（跨了两次按压却合在一起）。
     */
    internal var nowMs: () -> Long = { android.os.SystemClock.uptimeMillis() }

    /** 作废「上一条可合并」那笔账。 */
    private fun forgetMerge() {
        mergeKey = null
        mergeCount = 0
        mergeIndex = -1
        mergeBase = null
        mergeLastAt = 0L
    }

    /**
     * 把一段日志裁到 [LAST_STACK_MAX]：**留头留尾**，中间标一句截断说明。
     *
     *  `Log.getStackTraceString` 把 `Caused by` / 根因放在**最末** —— 从尾部 `take` 会把它整段切掉，
     * 只剩自己的调用链，那时用户交回来的日志看不出真正失败的原因。
     */
    private fun clipStack(text: String): String {
        if (text.length <= LAST_STACK_MAX) return text
        val marker = "\n…（中段已截断，原文 ${text.length} 字符）…\n"
        //  尾部分三成：根因链通常就在最后一两段 `Caused by` 里。
        val tail = LAST_STACK_MAX / 3
        return text.take(LAST_STACK_MAX - tail - marker.length) + marker + text.takeLast(tail)
    }

    /**
     * 执行一段可能碰 system_server 类的代码，任何失败都吞掉、只打日志。读静态字段会触发宿主类
     * 初始化，可能抛 `ExceptionInInitializerError` / `NoClassDefFoundError`，一旦顺着
     * `onPackageReady` 抛回框架就是开机循环。本函数把「模块出错」与「宿主出错」彻底隔开。
     *
     *  界面层那几处「同一件事的兜底」也走这一份（系统回调、写盘），别再各写一遍 try/catch：
     *  只是它们的失败含义不同，所以留了两个口子 —— [note] 换掉日志末尾那句说明（「不影响系统」
     *  对界面侧并不成立），[onError] 用来做本处特有的收尾（归零会话、弹一句提示）。
     *
     * @param what 出问题的是哪一环（日志里原样带上）
     * @param note 日志末尾那句说明 —— 说明的是「这次失败被怎么处理了」
     * @param onError 失败时本处额外的收尾；同样的异常已经打过日志，这里不必再打
     */
    fun guard(
        what: String,
        note: String = "不影响系统",
        onError: () -> Unit = {},
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (t: Throwable) {
            // Throwable 覆盖 Error（类初始化失败属于 Error）。文案写「失败」而非「安装失败」：
            // guard 也包着运行期动作，不能把排查方向带偏到「hook 没装上」。
            e("「$what」失败（已忽略，$note）：${t.javaClass.simpleName}", t)
            onError()
        }
    }

    /**
     * 命令正文的脱敏形式 —— 正文一律不进日志，只留「长度 + 指纹」。
     *
     * 为什么：命令正文可能内嵌 token / 密码（`curl -H "Authorization: ..."` 这类），而打这几条
     * 日志的地方都是 `w` 级 —— 正文既会进 logcat，也会进「导出日志」那份文件，等于把凭据抄了一份。
     *
     * 为什么保留长度与指纹：同一条命令两次执行的指纹一致，仍能把「同一处、前后两次」的日志对上；
     * 而「哪一步、哪条命令（名字）、退出码」这些判据不依赖正文本身。指纹取 `hashCode()` 的十六进制：
     * 够稳定、够便宜，不必为此引加密库（它只用于对照，不是凭据）。
     *
     * 空串单独给一个可读形式：打成 `<0字符 指纹0>` 看不出那是「空」。
     */
    fun redactCommand(command: String): String =
        if (command.isEmpty()) {
            "<空命令>"
        } else {
            "<${command.length}字符 指纹${Integer.toHexString(command.hashCode())}>"
        }

    /**
     * token 的脱敏形式 —— 只对**带正文的那几族**脱敏，其余原样返回。
     *
     *  `shell:` 后面跟的是整条命令全文、`intent:` 后面跟的是 action 串，都可能内嵌 token / 密码
     *  （理由同 [redactCommand]），所以只把冒号后面那段换成 [redactCommand] 的结果。
     *  其余 token（`keyevent:` / `app:` / `cmd:` / `window:` / `shortcut:` / `ringer:` / `oplus:` /
     *  `panel:` / `zoom:` / `power:menu` / `flashlight` / `none`）本身就是判据 —— 按下的是哪个键、
     *  开哪个 App、引哪条命令 —— 必须原样看得见，脱敏等于把判据抹掉。
     *
     *  判据只看冒号前那段前缀：认不出的前缀（`Action.parse` 会解析成 `none`、不执行）不在此列，
     *  那条正文由调用点自己用 [redactCommand] 收口。
     */
    fun redactToken(token: String): String {
        val prefix =
            when {
                token.startsWith(TokenSyntax.SHELL_PREFIX) -> TokenSyntax.SHELL_PREFIX
                token.startsWith(TokenSyntax.INTENT_PREFIX) -> TokenSyntax.INTENT_PREFIX
                else -> return token
            }
        return prefix + redactCommand(token.removePrefix(prefix))
    }

    /** 缓冲里那一列级别（logcat 的数值档 → 一个字母）。 */
    private fun level(priority: Int): String =
        when (priority) {
            Log.VERBOSE -> "V"
            Log.DEBUG -> "D"
            Log.INFO -> "I"
            Log.WARN -> "W"
            Log.ERROR -> "E"
            else -> "?"
        }
}

/**
 * 异常的「类型名 + message」按 cause 链拼成一行（最多四层）。
 *
 *  为什么不直接 `toString()`：`InvocationTargetException` 的 message 恒为 null，反射调用失败的
 *  根因全在 cause 里 —— 只存 `toString()` 的导出日志会只剩下一个类型名，用户交回来的那份日志
 *  于是没有任何可用信息。也不存完整堆栈：环形缓冲只有固定条数，堆栈会把判据行挤掉。
 */
private fun causeChain(root: Throwable): String =
    buildString {
        var current: Throwable? = root
        var depth = 0
        while (current != null && depth < 4) {
            if (depth > 0) append(" <- ")
            append(current.javaClass.name)
            append(": ")
            append(current.message ?: "-")
            current = current.cause
            depth++
        }
    }
