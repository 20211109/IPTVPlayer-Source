package com.iptv.player.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.iptv.player.R
import com.iptv.player.data.Channel
import com.iptv.player.data.FavoriteManager
import com.iptv.player.util.LogoHelper

/**
 * 频道列表适配器：手机用列表行（item_channel_phone），电视用网格卡（item_channel）。
 * 两种布局的 ID 完全一致，除「当前节目」那一行外共用同一套绑定逻辑。
 */
class ChannelAdapter(
    private val onChannelClick: (Channel) -> Unit,
    private val onChannelFocus: (Channel) -> Unit = {},
    private val onChannelLongClick: (Channel) -> Unit = {},
    private val favorites: FavoriteManager? = null,
    private val onFavoriteClick: (Channel) -> Unit = {},
    /** 当前节目文本，由 Activity 从 EPG 缓存里取；没有则回退到分组名 */
    private val programOf: (Channel) -> String = { it.group },
    /** 弹窗选台卡片窄（5 列 ≈156dp），星标占位会把频道名挤没，弹窗里传 false */
    private val showStar: Boolean = true,
    /**
     * 宽版「频道名牌」：整张卡铺一块名牌，频道名直接写在上面（选台弹窗用）。
     *
     * 弹窗卡片只有 ~190dp 宽，原来「方台标 + 频道名 + 节目名」横排挤在一起，
     * 名字只能显示 1 个字。这个模式下改用 item_channel_picker：名牌铺满整张卡，
     * 名字居中自动缩字号；节目名/星标都不显示。
     */
    private val widePlate: Boolean = false
) : RecyclerView.Adapter<ChannelAdapter.VH>() {

    private val items = mutableListOf<Channel>()
    private var numberOffset = 0
    private var phoneLayout = false
    /** 当前正在播放的频道：只有它有红条+红点（方案原则「一屏一个红」） */
    private var playingName: String? = null
    /** 加载失败的台标地址，避免滚动时反复请求同一个坏链接 */
    private val failedLogos = mutableSetOf<String>()

    /**
     * TV 网格的固定卡片高度（px），0 表示用布局里的 @dimen/card_height。
     *
     * 为什么需要：TV 要「一屏正好 4 行 × 4 列 = 16 个」。
     * 布局里 card_height 是固定 80dp，而 1080p 电视的列表可视区只有约 330dp，
     * 4 行要 4×(80+2×10)=400dp —— 物理上放不下，第 4 行必然被底部状态栏压掉一半。
     * 所以由 Activity 量出可视区高度后按 4 等分算出行高传进来，
     * 任何分辨率/密度下都是完整 4 行，不靠猜固定值。
     */
    var itemHeightPx: Int = 0

    fun submitList(
        list: List<Channel>,
        numberOffset: Int = 0,
        phoneLayout: Boolean = false,
        playingName: String? = this.playingName
    ) {
        this.numberOffset = numberOffset
        this.phoneLayout = phoneLayout
        this.playingName = playingName
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    /** 播放频道变化时只刷新旧项与新项，不整表重排（保住 TV 遥控器焦点） */
    fun setPlayingChannel(name: String?) {
        if (playingName == name) return
        val previous = playingName
        playingName = name
        listOf(previous, name).forEach { target ->
            if (target == null) return@forEach
            val idx = items.indexOfFirst { it.normalizedName() == target }
            if (idx >= 0) notifyItemChanged(idx)
        }
    }

    /** 收藏状态变化后只刷新受影响的那一项，避免整表重排丢失焦点 */
    fun notifyFavoriteChanged(channel: Channel) {
        val idx = items.indexOfFirst { it.normalizedName() == channel.normalizedName() }
        if (idx >= 0) notifyItemChanged(idx)
    }

    /** 台标被用户修改后，清除失败标记以便重新加载 */
    fun invalidateLogo(name: String) {
        failedLogos.removeAll { it.startsWith(name + "|") }
    }

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        val logoSymbol: TextView = view.findViewById(R.id.tvLogo)
        val logoImage: ImageView = view.findViewById(R.id.ivLogo)
        val number: TextView = view.findViewById(R.id.tvNumber)
        val name: TextView = view.findViewById(R.id.tvName)
        val group: TextView = view.findViewById(R.id.tvGroup)
        val score: TextView = view.findViewById(R.id.tvScore)
        val playStripe: View = view.findViewById(R.id.playStripe)
        val star: ImageView = view.findViewById(R.id.ivStar)
        /** 分组 + 直播标识所在整行 */
        val metaRow: View = view.findViewById<View>(R.id.tvGroup).parent as View
        /** 宽版名牌底板；普通卡片没有这个 ID，取到 null */
        val plate: View? = view.findViewById(R.id.logoPlate)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val layout = when {
            phoneLayout -> R.layout.item_channel_phone
            widePlate -> R.layout.item_channel_picker
            else -> R.layout.item_channel
        }
        val v = LayoutInflater.from(parent.context).inflate(layout, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val ch = items[position]
        applyRowHeight(holder)
        holder.name.text = ch.name
        holder.number.text = (numberOffset + position + 1).toString()

        val program = programOf(ch)
        holder.group.text = if (program.isNotBlank()) program else ch.group

        bindLogo(holder, ch)

        // 一屏一个红：只有正在播放的频道显示 3dp 红条 + 5/6dp 红点。
        // 原来「有线路就显示直播中」会让 20 个频道全是红标，红色失去语义。
        val playing = ch.sources.isNotEmpty() && playingName?.let { ch.normalizedName() == it } == true
        holder.playStripe.visibility = if (playing) View.VISIBLE else View.GONE
        holder.score.visibility = if (playing) View.VISIBLE else View.GONE

        val fav = favorites?.isFavorite(ch) == true
        holder.star.isSelected = fav
        holder.star.contentDescription = holder.itemView.context.getString(
            if (fav) R.string.favorite_remove else R.string.favorite_add
        )
        // 星标自己处理点击，并截断事件，避免同时触发整行的「打开频道」
        // 弹窗选台时卡片很窄，隐藏星标把空间让给频道名（主列表始终显示）
        holder.star.visibility = if (showStar) View.VISIBLE else View.GONE
        holder.star.setOnClickListener {
            onFavoriteClick(ch)
            holder.star.isSelected = favorites?.isFavorite(ch) == true
        }

        holder.itemView.setOnClickListener { onChannelClick(ch) }
        holder.itemView.setOnLongClickListener {
            onChannelLongClick(ch)
            true
        }
        holder.itemView.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) onChannelFocus(ch)
        }
    }

    /**
     * 只对 TV 主网格的普通卡片生效：按 Activity 算出的行高等分铺满可视区。
     * 手机列表和选台弹窗的名牌卡不参与，保持各自布局里的高度。
     */
    private fun applyRowHeight(holder: VH) {
        if (itemHeightPx <= 0 || phoneLayout || widePlate) return
        val lp = holder.itemView.layoutParams ?: return
        if (lp.height != itemHeightPx) {
            lp.height = itemHeightPx
            holder.itemView.layoutParams = lp
        }
    }

    /** 台标：本地绘制图先占位，网络台标异步覆盖；失败保持本地图 */
    private fun bindLogo(holder: VH, ch: Channel) {
        if (widePlate) {
            bindPlate(holder, ch)
            return
        }
        val ctx = holder.itemView.context
        val local: android.graphics.Bitmap = LogoHelper.localLogo(ctx, ch)
        holder.logoSymbol.visibility = View.GONE
        holder.logoImage.setImageBitmap(local)
        holder.logoImage.visibility = View.VISIBLE

        val url = LogoHelper.resolve(ch) ?: return
        val key = ch.normalizedName() + "|" + url
        if (failedLogos.contains(key)) return
        holder.logoImage.load(url) {
            crossfade(true)
            listener(
                onSuccess = { _, _ -> holder.logoImage.visibility = View.VISIBLE },
                onError = { _, _ ->
                    failedLogos.add(key)
                    holder.logoImage.setImageBitmap(local)
                }
            )
        }
    }

    /**
     * 宽版名牌：整块底色 + 居中频道名。
     *
     * 这里刻意不用 LogoHelper 的方形绘制台标 —— 那是 192×192 的方图，
     * 放进 190×80 的名牌里只会缩成中间一小块，铺不满。
     * 底色按 CCTV / 地方台分两档，和主网格里方形台标的配色保持一致。
     */
    private fun bindPlate(holder: VH, ch: Channel) {
        val bgRes = if (LogoHelper.isCctvSeries(ch.name)) {
            R.drawable.bg_channel_plate_cctv
        } else {
            R.drawable.bg_channel_plate
        }
        // 复用 ViewHolder 时不重复换 drawable，避免滚动时反复新建
        if (holder.plate?.getTag(R.id.logoPlate) != bgRes) {
            holder.plate?.setBackgroundResource(bgRes)
            holder.plate?.setTag(R.id.logoPlate, bgRes)
        }
        holder.logoSymbol.text = ch.name
        holder.logoSymbol.visibility = View.VISIBLE
        holder.logoImage.setImageDrawable(null)
        holder.logoImage.visibility = View.GONE
    }

    override fun getItemCount() = items.size
}
