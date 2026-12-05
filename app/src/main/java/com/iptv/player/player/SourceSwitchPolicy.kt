package com.iptv.player.player

/**
 * 自动换源策略（从 PlayerManager 抽出的看门狗状态机）。
 *
 * 只回答三个问题：
 *  - 现在还能不能换线（额度、冷却、熔断、观察期）；
 *  - 这次卡死该原地恢复还是该换线；
 *  - 新线路切换后要重置哪些计数。
 *
 * 不持有播放器、不发网络请求，所有时间都由调用方传入，便于单独测试。
 * 行为与拆分前完全一致：三条自动换线路径（卡顿 / 卡死 / 软解失败）共用同一份额度。
 */
class SourceSwitchPolicy(
    /** 设置项「切源冷却」：卡顿换线的最小间隔 */
    private val switchCooldownMs: Long
) {

    /** 换线额度扣减结果 */
    enum class Budget {
        /** 还有额度，已扣一次 */
        ALLOWED,

        /** 额度已用完，调用方必须停下 */
        EXHAUSTED,

        /** 额度已用完，且本次需要向用户提示一次 */
        EXHAUSTED_NOTIFY
    }

    /** 卡死判定结果 */
    enum class FreezeDecision {
        /** 刚换过线路的观察期内，本轮不判定卡死 */
        GRACE,

        /** 原地恢复（级别见 [FreezeOutcome.recoverLevel]） */
        RECOVER,

        /** 这条线路已经不可用，应尝试换线 */
        SWITCH
    }

    /**
     * @param decision 本轮处理方式
     * @param recoverLevel 原地恢复级别：1 = 回到直播点重新准备；2 = 整条重建
     */
    data class FreezeOutcome(
        val decision: FreezeDecision,
        val recoverLevel: Int = 0
    )

    /** 这个频道剩余的自动换线额度 —— 观众视角的「忍耐预算」 */
    private var budget = 0
    /** 上次提示「已停止自动换线」的时间：三条路径共用，避免同一件事弹三次 */
    private var exhaustedNotifiedAtMs = 0L

    /** 连续恢复次数（进度恢复前进后清零） */
    private var freezeRecoveries = 0
    /** 近期卡死时间点，用于判断「这条线路是不是已经废了」 */
    private val freezeTimestamps = ArrayDeque<Long>()
    /** 连续「卡死换线」次数：只有稳定播放够久才清零，防止两条线路无限来回切 */
    private var freezeSwitchChain = 0
    /** 本次稳定播放起点，用于判断线路是否已经撑住 */
    private var stableSinceMs = 0L
    /** 所有线路都卡死后的冷却截止时间 */
    private var freezeSwitchCooldownUntilMs = 0L
    /** 刚换过线路后的观察期截止时间：期间不再因卡死换源，避免连续跳线 */
    private var freezeSwitchGraceUntilMs = 0L

    /**
     * 卡顿换线链：连续因卡顿换过的线路数量。
     * 与 [freezeSwitchChain] 分开统计——卡顿触发的换线比「画面彻底定格」更频繁，
     * 需要独立的计数与冷却，否则会和卡死看门狗互相清空计数。
     */
    private var stallSwitchChain = 0
    /** 卡顿换线冷却截止时间（所有线路都卡过一遍后暂停一阵） */
    private var stallSwitchCooldownUntilMs = 0L
    /** 上次因卡顿换线的时间，用于防抖：换线后立刻又不稳时不要连续跳 */
    private var lastStallSwitchMs = 0L

    /** 起播尝试轮次：所有线路按顺序试完一遍算一轮，用于限制「全线路重试」次数 */
    private var startupRounds = 0

    /** 当前线路的连续卡死恢复次数（回调提示用） */
    val freezeRecoveryCount: Int get() = freezeRecoveries

    /** 是否还处于首轮起播（决定起播看门狗用 12 秒还是 20 秒） */
    val isFirstStartupRound: Boolean get() = startupRounds == 0

    /**
     * 换台：重新给一份额度，并清空所有换线计数与冷却。
     * 必须在当前频道赋值之后调用，额度按该频道的线路数计算。
     */
    fun resetForNewChannel(sourceCount: Int) {
        resetBudget(sourceCount)
        startupRounds = 0
        freezeSwitchChain = 0
        stableSinceMs = 0L
        freezeSwitchCooldownUntilMs = 0L
        stallSwitchChain = 0
        stallSwitchCooldownUntilMs = 0L
        lastStallSwitchMs = 0L
    }

    /** 按频道线路数重置额度（换台、用户手动指定线路时调用） */
    fun resetBudget(sourceCount: Int) {
        budget = sourceCount.coerceAtLeast(1)
        exhaustedNotifiedAtMs = 0L
    }

    /** 用户手动换线 / 换源：清空熔断与卡死统计，并给新线路一段观察期 */
    fun resetForManualSwitch(now: Long, sourceCount: Int) {
        resetBudget(sourceCount)
        startupRounds = 0
        freezeRecoveries = 0
        freezeTimestamps.clear()
        freezeSwitchChain = 0
        stableSinceMs = 0L
        stallSwitchChain = 0
        stallSwitchCooldownUntilMs = 0L
        freezeSwitchGraceUntilMs = now + FREEZE_SWITCH_GRACE_MS
    }

    /** 兜底内核失败后换线：额度已在换线时扣过，这里只重置统计并给观察期 */
    fun resetAfterFallbackSwitch(now: Long) {
        startupRounds = 0
        freezeRecoveries = 0
        freezeTimestamps.clear()
        freezeSwitchChain = 0
        stableSinceMs = 0L
        stallSwitchChain = 0
        stallSwitchCooldownUntilMs = 0L
        freezeSwitchGraceUntilMs = now + FREEZE_SWITCH_GRACE_MS
    }

    /** 每次真正切源后调用：新线路的卡死恢复次数从 0 开始 */
    fun resetFreezeRecoveries() {
        freezeRecoveries = 0
    }

    /**
     * 起播阶段换线轮次 +1。
     *
     * @return false = 已达到轮次上限，不应再重试
     */
    fun tryBeginStartupRound(maxRounds: Int): Boolean {
        if (startupRounds >= maxRounds) return false
        startupRounds++
        return true
    }

    /**
     * 扣一次自动换线额度。
     *
     * 三条自动换线路径共用这一个闸门，所以「停止自动换线」是一个统一状态，
     * 不存在「卡顿那条停了、卡死那条还在偷偷换」的情况。
     */
    fun consumeBudget(now: Long): Budget {
        if (budget > 0) {
            budget--
            return Budget.ALLOWED
        }
        // 额度耗尽：只提示一次（带间隔），反复弹「已停止换线」本身就是新的打扰
        if (now - exhaustedNotifiedAtMs >= SWITCH_EXHAUSTED_NOTIFY_INTERVAL_MS) {
            exhaustedNotifiedAtMs = now
            return Budget.EXHAUSTED_NOTIFY
        }
        return Budget.EXHAUSTED
    }

    /**
     * 播放进度恢复前进：清零连续恢复次数；稳定播放够久则归还一次额度。
     *
     * 稳定计时必须以 [STABLE_REFUND_MS] 为界把起点推到当前时刻，
     * 否则每轮巡检都会再归还一次，额度等于无限。
     */
    fun onProgressAdvanced(now: Long, sourceCount: Int) {
        freezeRecoveries = 0
        if (stableSinceMs == 0L) stableSinceMs = now
        if (now - stableSinceMs >= STABLE_REFUND_MS) {
            stableSinceMs = now
            freezeSwitchChain = 0
            stallSwitchChain = 0
            if (budget < sourceCount) budget++
        }
    }

    /**
     * 卡顿换线准入：冷却 / 熔断 / 防抖。
     *
     * @return true = 可以换线
     */
    fun allowStallSwitch(now: Long, sourceCount: Int): Boolean {
        // 所有线路都因为卡顿被换过一遍：暂停一会儿，避免两条弱线路来回跳
        if (now < stallSwitchCooldownUntilMs) return false
        if (stallSwitchChain >= sourceCount) {
            stallSwitchChain = 0
            stallSwitchCooldownUntilMs = now + FREEZE_SWITCH_COOLDOWN_MS
            // 这里不再提示：统一由额度耗尽时提示一次，避免「这条路径说停了、那条还在跳」
            return false
        }
        // 防抖：刚换过线路就立刻又不稳时，先让新线路自己恢复，不要连续跳
        return !(lastStallSwitchMs > 0L && now - lastStallSwitchMs < switchCooldownMs)
    }

    /** 卡顿换线已提交：更新防抖时间与链长，并让新线路进入观察期 */
    fun commitStallSwitch(now: Long) {
        lastStallSwitchMs = now
        stallSwitchChain++
        freezeSwitchGraceUntilMs = now + FREEZE_SWITCH_GRACE_MS
        freezeRecoveries = 0
        freezeTimestamps.clear()
        stableSinceMs = 0L
    }

    /**
     * 卡死换线准入：冷却 / 熔断。
     *
     * @return true = 可以换线
     */
    fun allowFreezeSwitch(now: Long, sourceCount: Int): Boolean {
        // 所有线路刚被判定卡死，冷却期内不再来回切，避免频繁黑屏跳线
        if (now < freezeSwitchCooldownUntilMs) return false
        // 每条线路都试过一遍且都没撑住：停止自动换线，冷却一段时间后再允许
        if (freezeSwitchChain >= sourceCount) {
            freezeSwitchChain = 0
            freezeRecoveries = 0
            freezeTimestamps.clear()
            freezeSwitchCooldownUntilMs = now + FREEZE_SWITCH_COOLDOWN_MS
            return false
        }
        return true
    }

    /** 卡死换线已提交：清空卡死统计，避免新线路立刻被判死 */
    fun commitFreezeSwitch(now: Long) {
        freezeRecoveries = 0
        freezeTimestamps.clear()
        freezeSwitchChain++
        stableSinceMs = 0L
        freezeSwitchGraceUntilMs = now + FREEZE_SWITCH_GRACE_MS
    }

    /**
     * 进度已确认长时间静止（且已不在起播阶段）后调用，判断如何处理。
     *
     * 注意：一旦不在观察期内，本方法即视为一次卡死，会累加恢复次数与时间窗。
     */
    fun evaluateFreeze(now: Long): FreezeOutcome {
        // 刚换过线路：新线路起播、建缓冲期间不干预
        if (now < freezeSwitchGraceUntilMs) {
            return FreezeOutcome(FreezeDecision.GRACE)
        }
        freezeRecoveries++
        freezeTimestamps.addLast(now)
        while (freezeTimestamps.isNotEmpty() &&
            now - freezeTimestamps.first() > FREEZE_SWITCH_WINDOW_MS
        ) {
            freezeTimestamps.removeFirst()
        }
        // 恢复过一次仍然卡死，或短时间内反复卡死：这条线路已经不可用
        val shouldSwitch = freezeRecoveries >= 2 ||
            freezeTimestamps.size >= FREEZE_SWITCH_THRESHOLD
        return FreezeOutcome(
            decision = if (shouldSwitch) FreezeDecision.SWITCH else FreezeDecision.RECOVER,
            recoverLevel = if (freezeRecoveries <= 1) 1 else 2
        )
    }

    private companion object {
        /** 时间窗内反复卡死达到该次数，说明这条线路已经不可用，直接换线路 */
        private const val FREEZE_SWITCH_THRESHOLD = 4
        private const val FREEZE_SWITCH_WINDOW_MS = 300_000L
        /** 刚换过线路后的观察期：新线路起播 / 建缓冲期间不因卡死再换，避免连续跳线 */
        private const val FREEZE_SWITCH_GRACE_MS = 30_000L
        /**
         * 稳定播放这么久，归还一次换线额度（上限 = 该频道线路数）。
         *
         * 旧实现「稳定 60 秒就清零换线计数」会让额度永远回满、「所有线路都试过」
         * 永远达不成；改成按额度归还后，频繁跳线的频道必然耗尽并停下，
         * 而「看三小时偶发卡两次」的正常频道不受影响。
         */
        private const val STABLE_REFUND_MS = 180_000L
        /** 所有线路都卡死后，暂停自动换线的时长，避免两条线路无限来回切 */
        private const val FREEZE_SWITCH_COOLDOWN_MS = 120_000L
        /** 「已停止自动换线」提示的最小间隔：三条换线路径共用，防止反复弹窗 */
        private const val SWITCH_EXHAUSTED_NOTIFY_INTERVAL_MS = 60_000L
    }
}
