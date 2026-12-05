package com.iptv.player.ui

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.Window
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import com.iptv.player.R
import com.iptv.player.config.NetworkUtils
import com.iptv.player.config.PairingServer
import com.iptv.player.config.QrCodeGenerator

/**
 * 配置对话框：TV 屏幕显示二维码与局域网地址，手机扫码后网页提交；
 * 同时提供电视端手动输入 M3U 的入口。
 */
class PairingDialog(
    context: Context,
    private val onSubmit: (text: String, isUrl: Boolean) -> Unit,
    /** 以下三项用于复用同一套二维码页面（直播源 / 节目单接口）：为空时保持默认文案 */
    private val pageTitle: String? = null,
    private val pageHint: String? = null,
    private val inputHint: String? = null
) : Dialog(context) {

    private var server: PairingServer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(R.layout.dialog_pairing)

        pageTitle?.let { findViewById<TextView>(R.id.tvPairTitle).text = it }
        pageHint?.let { findViewById<TextView>(R.id.tvPairHint).text = it }
        inputHint?.let { findViewById<EditText>(R.id.etM3u).hint = it }

        // 先启动服务、拿到真正绑定成功的端口，再生成二维码：
        // 8899 被其他应用占用时，旧逻辑仍把 8899 写进二维码，手机必然打不开。
        val handler = android.os.Handler(context.mainLooper)
        val pairTitle = pageTitle ?: context.getString(R.string.pairing_title)
        val pairHint = pageHint ?: context.getString(R.string.pairing_hint)
        val pairPlaceholder = inputHint ?: context.getString(R.string.hint_m3u)
        var bound: PairingServer? = null
        var boundPort = 0
        // 端口 0 交给系统分配，避开固定 8899 可能被其他直播软件占用/拦截的问题；
        // 万一系统分配失败，再退回固定端口段。
        for (port in listOf(0, 8899, 8900, 8901, 8902)) {
            val candidate = PairingServer(
                port = port,
                onSubmit = { text, isUrl ->
                    handler.post {
                        onSubmit(text, isUrl)
                        dismiss()
                    }
                },
                pageTitle = pairTitle,
                pageHint = pairHint,
                urlPlaceholder = pairPlaceholder
            )
            if (candidate.startSafely() && candidate.actualPort > 0) {
                bound = candidate
                boundPort = candidate.actualPort
                break
            }
            candidate.stopSafely()
        }
        server = bound

        val tvUrl = findViewById<TextView>(R.id.tvPairUrl)
        val ivQr = findViewById<ImageView>(R.id.ivQr)
        val ips = NetworkUtils.getLocalIps(context)
        val active = bound
        when {
            active == null || boundPort <= 0 -> {
                // 不显示一个连不上的二维码，直接说明原因，手动输入仍可用
                ivQr.setImageDrawable(null)
                tvUrl.text = "配对服务启动失败：端口被占用或网络不可用，请重试，或在下方手动输入"
            }
            ips.isEmpty() -> {
                ivQr.setImageDrawable(null)
                tvUrl.text = "没获取到电视的局域网 IP，请检查网络后重试，或在下方手动输入"
            }
            else -> {
                // 电视可能同时有 Wi-Fi 和有线两个地址，且不在同一网段。
                // 默认用 Wi-Fi（手机最可能连的就是它），点一下 URL 可切换到另一个地址。
                var index = 0
                val render = {
                    val ip = ips[index]
                    val url = "http://$ip:$boundPort"
                    ivQr.setImageBitmap(QrCodeGenerator.generate(url))
                    val alternatives = ips
                        .filterIndexed { i, _ -> i != index }
                        .joinToString("\n") { "备用：http://$it:$boundPort" }
                    tvUrl.text = buildString {
                        append(url)
                        if (alternatives.isNotEmpty()) {
                            append("\n")
                            append(alternatives)
                        }
                        if (ips.size > 1) append("\n（点击此处切换地址）")
                    }
                }
                render()
                if (ips.size > 1) {
                    tvUrl.isClickable = true
                    tvUrl.isFocusable = true
                    tvUrl.setOnClickListener {
                        index = (index + 1) % ips.size
                        render()
                    }
                }
            }
        }

        findViewById<Button>(R.id.btnManualConfirm).setOnClickListener {
            val text = findViewById<EditText>(R.id.etM3u).text.toString().trim()
            if (text.isBlank()) {
                Toast.makeText(context, "请输入内容", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val isUrl = text.startsWith("http://", true) || text.startsWith("https://", true)
            onSubmit(text, isUrl)
            dismiss()
        }
        findViewById<Button>(R.id.btnClose).setOnClickListener { dismiss() }
    }

    override fun dismiss() {
        server?.stopSafely()
        super.dismiss()
    }
}
