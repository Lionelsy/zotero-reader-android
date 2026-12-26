package io.github.lionelsy.zoteroreader.ui

import androidx.compose.runtime.saveable.Saver

/** 冻结上限（RULINGS A1.2）：跟踪的详情 provider key 数量上限。 */
const val DETAIL_STATE_MAX_TRACKED_KEYS: Int = 64

/** 三处 SaveableStateProvider 与该文件的淘汰/清理共用的唯一 provider key 构造器。 */
internal fun detailStateProviderKey(itemKey: String?): String =
    "detail_${itemKey?.takeIf { it.isNotBlank() } ?: "empty"}"

/**
 * 有界 LRU 键跟踪器：记录最近访问过的非空白 item key（不含 "detail_" 前缀），按旧→新排列。
 * 不变量：order.size <= maxKeys；无重复；无空白/null key；"detail_empty" 永不进入（因 null/空白被忽略）。
 */
internal class DetailStateKeyTracker(val maxKeys: Int = DETAIL_STATE_MAX_TRACKED_KEYS) {
    init {
        require(maxKeys >= 1) { "DetailStateKeyTracker requires maxKeys >= 1, was $maxKeys" }
    }

    private val order = ArrayDeque<String>()
    private var droppedOnRestore: List<String> = emptyList()

    /**
     * 访问 [key]：null/空白忽略并返回空（不改顺序）；已在表则移到 MRU；新 key 追加到 MRU；
     * 超过 maxKeys 时按旧→新返回被淘汰的键列表。刚访问的 key 永不出现于淘汰列表（maxKeys >= 1 且在表尾）。
     */
    fun recordAccess(key: String?): List<String> {
        val normalized = key?.takeIf { it.isNotBlank() } ?: return emptyList()
        order.remove(normalized)
        order.addLast(normalized)
        if (order.size <= maxKeys) return emptyList()
        val evicted = ArrayList<String>(order.size - maxKeys)
        while (order.size > maxKeys) evicted.add(order.removeFirst())
        return evicted
    }

    /** 按旧→新返回全部跟踪的 item key 并清空；空表返回空。 */
    fun clearAll(): List<String> {
        if (order.isEmpty()) return emptyList()
        val cleared = order.toList()
        order.clear()
        return cleared
    }

    /** 旧→新不可变快照，长度 <= maxKeys；Saver 的唯一保存来源。 */
    fun snapshot(): List<String> = order.toList()

    /** 恢复时仅因超过 maxKeys 被截掉的最旧有效 key（旧→新；非 String/空白/重复项被静默忽略、不入此表）；仅首次读取非空，之后清空。 */
    internal fun takeDroppedOnRestore(): List<String> {
        val dropped = droppedOnRestore
        droppedOnRestore = emptyList()
        return dropped
    }

    /** 仅供 [restoreDetailStateKeyTracker] 使用：直接以已校验的 kept/dropped 初始化。 */
    internal fun seedRestored(keys: List<String>, dropped: List<String>) {
        check(order.isEmpty()) { "DetailStateKeyTracker is already populated" }
        check(keys.size <= maxKeys) { "restored keys exceed maxKeys" }
        order.addAll(keys)
        droppedOnRestore = dropped
    }
}

internal data class RestoredDetailStateKeys(
    val tracker: DetailStateKeyTracker,
    val droppedKeys: List<String>
)

/**
 * 恢复规则（RULINGS A1.2）：过滤非 String 与空白；重复 key 去重并保留最后一次（最近）出现；
 * 只保留最后 maxKeys 个（最旧丢弃）；返回被丢弃的旧 key（旧→新；dropped 仅含因超过 maxKeys 被截掉的最旧有效 key；非 String/空白/重复项静默忽略、不入 dropped）。maxKeys 不写入保存值，恒用默认 64。
 */
internal fun restoreDetailStateKeyTracker(
    saved: List<*>,
    maxKeys: Int = DETAIL_STATE_MAX_TRACKED_KEYS
): RestoredDetailStateKeys {
    val seen = HashSet<String>()
    val reversedDistinct = ArrayList<String>(saved.size)
    for (index in saved.indices.reversed()) {          // 逆序：首次遇到即该 key 的最后一次出现
        val element = saved[index]                      // List<*> 读取，静态类型 Any?，不会逐元素强转 String
        if (element !is String) continue
        if (element.isBlank()) continue
        if (seen.add(element)) reversedDistinct.add(element)
    }
    val deduped = reversedDistinct.asReversed().toList() // 旧→新
    val dropped: List<String>
    val kept: List<String>
    if (deduped.size > maxKeys) {
        dropped = deduped.take(deduped.size - maxKeys)
        kept = deduped.takeLast(maxKeys)
    } else {
        dropped = emptyList()
        kept = deduped
    }
    val tracker = DetailStateKeyTracker(maxKeys)
    tracker.seedRestored(kept, dropped)
    return RestoredDetailStateKeys(tracker = tracker, droppedKeys = dropped)
}

/**
 * 保存值为 ArrayList<String>（元素均为 String，Bundle 原生可保存；长度 <= maxKeys）。
 * 不保存 maxKeys；restore 对非 List 容器返回 null（rememberSaveable 回退到初始工厂新建空 tracker）。
 */
internal val DetailStateKeyTrackerSaver: Saver<DetailStateKeyTracker, Any> = Saver(
    save = { tracker -> ArrayList(tracker.snapshot()) },
    restore = { saved ->
        val raw = saved as? List<*>
        if (raw == null) null else restoreDetailStateKeyTracker(raw).tracker
    }
)

/**
 * 纯协调器：MainScreen 只做接线（SideEffect 内调用 onState，见 §3.1.2）。本类不依赖 Compose：
 * removeState 是注入回调，只在 apply 之后由 SideEffect 调用；本类永不从组合函数体中调用它。
 *
 * 冻结规则（W1-RULINGS-ADDENDUM-1 §1，优先于 W1-RULINGS A1.2 原文）：
 *  0. 初始 `lastGeneration = 0L`、`lastSelectedItemKey = null`（`previousProviderKey` 初始 null）；
 *     首帧 generation=0 且 current 非空 → 走第 2 条访问 pass；首帧 generation != 0 → 走第 1 条重置 pass。
 *  1. generation != lastGeneration（重置 pass）：
 *       lastGeneration = generation；
 *       cleared = tracker.clearAll()；对每个 cleared key k：
 *         k == currentProviderKey → pendingRemovalKeys.add(k)（当前仍显示，不删）；
 *         否则 → removeState(detailStateProviderKey(k))。
 *       若 currentProviderKey != null 且 != previousProviderKey（同帧切到不同的新选择；含空 tracker 首帧 generation != 0 或空表重置选中非空新 key）：
 *         对新 key 执行访问 pass（recordAccess + 删除匹配淘汰 + pendingRemovalKeys.remove(currentProviderKey)）；
 *       否则不记录访问（旧 key 正在离开/保持重置状态；同一 pass 不把即将离开的旧 key 重新记入）。
 *       最后 drain pending 中 != currentProviderKey 的键（== current 的保留）。
 *  2. 无重置（generation == lastGeneration，含首帧 generation=0）：
 *       若 currentProviderKey != null 且 != previousProviderKey（key 变化/首帧非空；非重置访问 pass 仅在 key 变化或首帧非空时执行，相同 (key, generation) 重复调用不 recordAccess —— 系 ADDENDUM §1 规则 3 幂等与规则 1 重置态的具体化）：
 *         recordAccess(current item key)；对每个被淘汰 key 的 provider key（!= 当前 key）removeState；
 *         recordAccessPass 还会 pendingRemovalKeys.remove(currentProviderKey)（当前 key 不再待删）。
 *       否则（相同 key / current 为 null）：不记录访问。
 *       drain pending 中 != currentProviderKey 的键（== current 的保留）。
 *  3. 幂等：相同 (key, generation) 重复调用：不 recordAccess、不 removeState（pending 中当前 key 保留；非当前 pending 仍被排空）——非重置分支访问 pass 仅在 key 变化或首帧非空时执行，系 ADDENDUM §1 规则 3 幂等与规则 1 重置态的具体化。
 * removeState 的参数恒为 detailStateProviderKey(trackedKey)。
 */
internal class DetailStateRetentionCoordinator(
    private val tracker: DetailStateKeyTracker,
    private val removeState: (providerKey: String) -> Unit
) {
    private var lastGeneration: Long = 0L
    private var lastSelectedItemKey: String? = null
    private val pendingRemovalKeys = LinkedHashSet<String>()

    fun onState(selectedItemKey: String?, resetGeneration: Long) {
        val droppedOnRestore = tracker.takeDroppedOnRestore()
        if (droppedOnRestore.isNotEmpty()) {
            for (itemKey in droppedOnRestore) {
                pendingRemovalKeys.add(detailStateProviderKey(itemKey))
            }
        }
        val previousProviderKey = providerKeyOrNull(lastSelectedItemKey)
        val currentProviderKey = providerKeyOrNull(selectedItemKey)
        lastSelectedItemKey = selectedItemKey

        if (resetGeneration != lastGeneration) {       // 重置 pass（含首帧 generation != 0）
            lastGeneration = resetGeneration
            val cleared = tracker.clearAll()
            for (itemKey in cleared) {
                val providerKey = detailStateProviderKey(itemKey)
                if (providerKey == currentProviderKey) {
                    pendingRemovalKeys.add(providerKey) // 当前仍显示的 provider：离开组合后再删
                } else {
                    removeState(providerKey)
                }
            }
            if (currentProviderKey != null && currentProviderKey != previousProviderKey) {
                recordAccessPass(selectedItemKey, currentProviderKey) // 同帧新选择：对新 key 访问
            }
            drainPending(currentProviderKey)            // 当前 key（若在 pending）保留；其余全部删除
            return
        }
        // 无重置（含首帧 generation=0）：只有 key 变化/首帧非空才记录访问；相同 (key, gen) 幂等。
        if (currentProviderKey != null && currentProviderKey != previousProviderKey) {
            recordAccessPass(selectedItemKey, currentProviderKey)
        }
        drainPending(currentProviderKey)
    }

    /** 测试观测：尚未排空的 pending provider key（旧→新插入序）。 */
    internal fun pendingSnapshot(): List<String> = pendingRemovalKeys.toList()

    /** 测试观测：tracker 当前快照（旧→新）。 */
    internal fun trackedSnapshot(): List<String> = tracker.snapshot()

    private fun recordAccessPass(selectedItemKey: String?, currentProviderKey: String?) {
        val itemKey = selectedItemKey?.takeIf { it.isNotBlank() } ?: return
        val evicted = tracker.recordAccess(itemKey)
        if (currentProviderKey != null) {               // 当前 key 已重新跟踪，不再待删（ADDENDUM §1）
            pendingRemovalKeys.remove(currentProviderKey)
        }
        for (evictedItemKey in evicted) {
            val providerKey = detailStateProviderKey(evictedItemKey)
            if (providerKey != currentProviderKey) {
                removeState(providerKey)
            } else {                                    // 防御分支：LRU 不变量下不可达
                pendingRemovalKeys.add(providerKey)
            }
        }
    }

    private fun drainPending(currentProviderKey: String?) {
        val iterator = pendingRemovalKeys.iterator()
        while (iterator.hasNext()) {
            val providerKey = iterator.next()
            if (providerKey != currentProviderKey) {
                iterator.remove()
                removeState(providerKey)
            }
        }
    }

    private fun providerKeyOrNull(selectedItemKey: String?): String? =
        selectedItemKey?.takeIf { it.isNotBlank() }?.let(::detailStateProviderKey)
}
