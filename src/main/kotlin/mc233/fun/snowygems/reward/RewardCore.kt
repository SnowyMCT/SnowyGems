package mc233.`fun`.snowygems.reward

import mc233.`fun`.snowygems.config.GemConfig
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack

enum class RewardPhase { APPLY, REMOVE }

/**
 * 一次奖励执行所需的上下文. [item] 是被作用的目标装备(强化/镶嵌类奖励), 可能为 null(纯玩家类奖励,
 * 如点券/金币兑换券). 修改 item 的 ItemMeta 需要调用方自行 setItemMeta 后写回背包.
 */
class RewardContext(
    val player: Player?,
    var item: ItemStack?,
    val gem: GemConfig,
    val phase: RewardPhase,
    val success: Boolean
) {
    /** 本条奖励的撤销凭据，只保存本次实际变化，不持有玩家或物品引用。 */
    val undoData: MutableMap<String, String> = linkedMapOf()
    /** Number of rewards that have actually applied in this execution. */
    var successfulRewards: Int = 0
}

interface Reward {
    /** Only rewards with an implemented undo contract may return a reusable gem. */
    val reversible: Boolean get() = false

    fun apply(ctx: RewardContext): Boolean

    /**
     * 撤销本奖励对目标物品造成的效果(拆卸宝石时调用).
     * 默认什么都不做——只有真正改动物品的奖励(属性/附魔)才需要实现.
     * 玩家类奖励(点券/金币/给物品)没有\"可撤销\"的语义, 保持默认即可.
     * @return 是否确实撤销了点什么
     */
    fun revert(ctx: RewardContext): Boolean = false
}

class ParsedReward(val call: FunctionCall, val flags: Set<String>) {

    /**
     * 对应的 Reward 实例(注册表加载时由 [RewardFactory] 创建并缓存, 运行时零分配).
     * 所有 Reward 实现都是不可变配置持有者, apply()/revert() 只读不写自身, 可安全共享.
     * 未识别的函数名为 null(加载时已记录, 运行时不重复查找).
     */
    var reward: Reward? = null

    fun matchesPhase(phase: RewardPhase): Boolean {
        return when {
            flags.contains("onRemove") -> phase == RewardPhase.REMOVE
            flags.contains("onSuccess") -> phase == RewardPhase.APPLY
            else -> phase == RewardPhase.APPLY
        }
    }

    val ignorable get() = flags.contains("ignorable")
}

class FunctionCall(val name: String, val args: LinkedHashMap<String, String>) {
    fun arg(key: String, def: String = ""): String = args[key] ?: def
    fun argOrNull(key: String): String? = args[key]
}

object RewardTokenParser {

    /** 行尾 $onSuccess / $onRemove / $ignorable 等标记; 预编译避免每次解析都重新编译正则 */
    private val flagRegex = Regex("""\${'$'}([A-Za-z]+)""")

    /** 解析一行奖励: 去掉整行包裹的引号后, 交给共用的拆头与参数表逻辑 */
    fun parseLine(raw: String): ParsedReward {
        var s = raw.trim()
        if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length - 1)
        }
        val (name, argsText, tail) = splitHead(s)
        val flags = flagRegex.findAll(tail).map { it.groupValues[1] }.toSet()
        return ParsedReward(FunctionCall(name, parseArgs(argsText)), flags)
    }

    /**
     * 把 `名字{参数} 尾巴` 拆成三段: (名字, 花括号内的参数串, 尾巴).
     *
     * 规则: 没有花括号时按第一个空白拆成 (名字, "", 尾巴); 花括号不闭合时剩余部分整体当参数串,
     * 不抛异常. 奖励行和技能行都走这里, 免得两份解析对同一行给出不同切分.
     */
    fun splitHead(raw: String): Triple<String, String, String> {
        val s = raw.trim()
        val braceStart = s.indexOf('{')
        if (braceStart < 0) {
            val spaceIdx = s.indexOfFirst { it.isWhitespace() }
            return if (spaceIdx < 0) Triple(s, "", "")
            else Triple(s.substring(0, spaceIdx), "", s.substring(spaceIdx))
        }
        val name = s.substring(0, braceStart).trim()
        val closeIdx = findMatchingBrace(s, braceStart)
        return if (closeIdx < 0) Triple(name, s.substring(braceStart + 1), "")
        else Triple(name, s.substring(braceStart + 1, closeIdx), s.substring(closeIdx + 1))
    }

    /**
     * 解析 `k=v;k2=v2`: 分号只在顶层(不在 {} 内)生效; 没有 '=' 的裸参数(如 ItemFlag{HIDE_ENCHANTS})
     * 用参数名本身当 key 与 value.
     *
     * [strictQuotes] 是两类配置的历史差异, 改动前先看调用方:
     *  - true (奖励行): 引号内不切分, 值两侧成对的引号会被去掉;
     *  - false(技能行): 引号当普通字符 —— 现有技能配置里 `message{m="&8[...]"}` 的值本来就带引号,
     *    改成 true 会让玩家看到一对多余的引号.
     */
    fun parseArgs(argsText: String, strictQuotes: Boolean = true): LinkedHashMap<String, String> {
        val result = LinkedHashMap<String, String>()
        if (argsText.isBlank()) return result
        for (token in splitTopLevel(argsText, ';', strictQuotes)) {
            val t = token.trim()
            if (t.isEmpty()) continue
            val eqIdx = indexOfTopLevelEquals(t, strictQuotes)
            if (eqIdx < 0) {
                result[t] = t
                continue
            }
            val key = t.substring(0, eqIdx).trim()
            result[key] = t.substring(eqIdx + 1).trim().let {
                if (strictQuotes && it.length >= 2 && it.startsWith("\"") && it.endsWith("\"")) {
                    it.substring(1, it.length - 1)
                } else {
                    it
                }
            }
        }
        return result
    }

    /** 找到与 openIndex 处 '{' 匹配的 '}' 下标, 找不到返回 -1; 引号内的括号不计配对 */
    fun findMatchingBrace(s: String, openIndex: Int): Int {
        if (openIndex !in s.indices || s[openIndex] != '{') return -1
        var depth = 0
        var inQuote = false
        var escaped = false
        for (i in openIndex until s.length) {
            if (escaped) {
                escaped = false
                continue
            }
            if (s[i] == '\\' && inQuote) {
                escaped = true
                continue
            }
            if (s[i] == '"') {
                inQuote = !inQuote
                continue
            }
            if (inQuote) continue
            when (s[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    /** 按顶层分隔符切分; [strictQuotes] 时引号内的分隔符不切 */
    private fun splitTopLevel(s: String, delim: Char, strictQuotes: Boolean): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var inQuote = false
        val cur = StringBuilder()
        for (c in s) {
            when {
                strictQuotes && c == '"' -> { inQuote = !inQuote; cur.append(c) }
                c == '{' && !inQuote -> { depth++; cur.append(c) }
                c == '}' && !inQuote -> { depth--; cur.append(c) }
                c == delim && depth == 0 && !inQuote -> { out.add(cur.toString()); cur.clear() }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    /** 顶层(花括号外, [strictQuotes] 时也不在引号内) '=' 的下标, 没有返回 -1 */
    private fun indexOfTopLevelEquals(s: String, strictQuotes: Boolean): Int {
        var depth = 0
        var inQuote = false
        for (i in s.indices) {
            val c = s[i]
            when {
                strictQuotes && c == '"' -> inQuote = !inQuote
                c == '{' && !inQuote -> depth++
                c == '}' && !inQuote -> depth--
                c == '=' && depth == 0 && !inQuote -> return i
            }
        }
        return -1
    }
}
