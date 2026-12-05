package com.iptv.player.ui

import android.app.Activity
import android.content.DialogInterface
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.iptv.player.R

/**
 * 设置页的数值输入控件。
 *
 * 从 MainActivity 抽出（主界面拆分的一部分）：行为与原实现完全一致 ——
 * 电视遥控器没有数字键，所以数值项一律不用 EditText，而是
 * 「选中数值后按确定 → 弹数字键盘 → 输完再按一次确定才写入」。
 */
object NumberFieldBinder {

    /** 把一个 TextView 绑成可编辑的数值格 */
    fun bind(
        activity: Activity,
        target: TextView,
        label: String,
        initial: Int,
        min: Int,
        max: Int,
        suffix: String,
        toast: (String) -> Unit
    ) {
        target.tag = initial
        target.text = display(initial, suffix)
        target.setOnClickListener {
            val current = valueOr(target, initial)
            prompt(activity, label, current, min, max, suffix, toast) { picked ->
                target.tag = picked
                target.text = display(picked, suffix)
            }
        }
    }

    fun valueOr(target: TextView, default: Int): Int = (target.tag as? Int) ?: default

    private fun display(v: Int, suffix: String): String =
        if (suffix.isBlank()) v.toString() else "$v$suffix"

    /**
     * 数字输入弹窗：遥控器方向键选键 + 确定输入，输入完再按一次「确定」才写入。
     * 打开时预填当前值，所以「不改直接确定」也是安全的。
     */
    private fun prompt(
        activity: Activity,
        label: String,
        current: Int,
        min: Int,
        max: Int,
        suffix: String,
        toast: (String) -> Unit,
        onConfirm: (Int) -> Unit
    ) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_number_input, null)
        val tvValue = view.findViewById<TextView>(R.id.tvNumValue)
        val tvHint = view.findViewById<TextView>(R.id.tvNumHint)

        val buf = StringBuilder(current.toString())

        fun render() {
            tvValue.text = if (buf.isEmpty()) "—" else buf.toString()
        }

        fun type(digit: Char) {
            if (buf.length >= 6) return
            // 只有范围不含 0 时才禁止「0 开头」。直播延迟这类允许 0=自动 的项，
            // 如果也拦掉 0，用户就永远输不进「自动」这个合法值。
            if (buf.isEmpty() && digit == '0' && min > 0) return
            buf.append(digit)
            render()
        }

        fun backspace() {
            if (buf.isNotEmpty()) buf.deleteCharAt(buf.length - 1)
            render()
        }

        mapOf(
            R.id.key0 to '0', R.id.key1 to '1', R.id.key2 to '2', R.id.key3 to '3',
            R.id.key4 to '4', R.id.key5 to '5', R.id.key6 to '6', R.id.key7 to '7',
            R.id.key8 to '8', R.id.key9 to '9'
        ).forEach { (id, digit) ->
            view.findViewById<TextView>(id).setOnClickListener { type(digit) }
        }
        view.findViewById<TextView>(R.id.keyBack).setOnClickListener { backspace() }
        view.findViewById<TextView>(R.id.keyClear).setOnClickListener {
            buf.setLength(0)
            render()
        }

        tvHint.text = "范围 $min–$max$suffix · 输完按「确定」"
        render()

        val dialog = AlertDialog.Builder(activity)
            .setTitle(label)
            .setView(view)
            .setPositiveButton("确定", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_dark)
            dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)
                ?.setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val typed = buf.toString().toIntOrNull()
                if (typed == null) {
                    toast("请先输入数字")
                    return@setOnClickListener
                }
                val fixed = typed.coerceIn(min, max)
                dialog.dismiss()
                if (fixed != typed) toast("已调整为 $fixed$suffix（范围 $min–$max）")
                onConfirm(fixed)
            }
        }
        dialog.show()
        // 焦点默认落在「确定」：值不改时按一下就关；要改就往键盘上走
        try {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).requestFocus()
        } catch (t: Throwable) {
            // 个别机型按钮还没 attach，忽略即可
        }
    }
}
