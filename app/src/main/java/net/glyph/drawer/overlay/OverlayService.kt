package net.glyph.drawer.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border        // ★この1行を追加
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlin.math.max
import kotlin.math.min
import android.content.res.Configuration
import net.glyph.drawer.GlyphSettings

private const val CHANNEL_ID = "glyphdrawer_overlay"
private const val NOTIF_ID = 1001

/** サムネ用にキャンバスサイズも一緒に持つ */
private data class Stroke(
    val points: List<Offset>,
    val canvasW: Float,
    val canvasH: Float
)

/** 見た目の調整ポイント */
private object OverlayStyle {
    // 既存色
    val PANEL_BG = Color(0x00000000)      // パネル全体は完全透明
    val DRAW_BG  = Color(0x1EEEEEFF)      // キャンバスの薄灰（α≈30）
    // val CURRENT_STROKE = Color.White
    val CURRENT_STROKE = Color(0xFFF57C00.toInt())   // オレンジ固定
    const val CURRENT_STROKE_WIDTH = 12f

    val STOCK_SLOT_BG = Color(0x37FFFFFF) // ストック台（α≈55）
    val STOCK_STROKE   = Color(0xFFF2A900.toInt())
    const val THUMB_STROKE_WIDTH = 3f
    const val THUMB_PAD = 6f             // サムネ内の余白（px）

    // ★ なぞり線シャドウ：右下に3pxほどズラした同形の線を先に描いて白飛びを防ぐ
    const val SHADOW_OFFSET = 3f

    const val CANVAS_ASPECT = 0.92f      // 中央キャンバスの縦横比（やや縦長）

    // OPEN/CLOSE用の色マル＆ボタン寸法
    val OPEN_DOT  = Color(0xFF9E9E9E)    // OPEN側の灰
    val CLOSE_DOT = Color(0xFF2E7D32)    // CLOSE側の緑
    val BtnSize   = 40.dp                // 丸ボタンの物理タッチ領域
    val DotSize   = 18.dp                // 色マル直径
    val EmojiSize = 18.sp                // ⏪／❌ の文字サイズ
}

class OverlayService : LifecycleService() {

    /** 起動状態 永続化＆ブロードキャスト用 */
    private companion object {
        const val ACTION_OVERLAY_STATE = "net.glyph.drawer.OVERLAY_STATE"
        const val EXTRA_RUNNING        = "running"
        const val PREF_NAME            = "overlay_state_pref"
        const val KEY_RUNNING          = "running"
    }

    private fun setOverlayRunning(value: Boolean) {
        getSharedPreferences(PREF_NAME, MODE_PRIVATE)
            .edit().putBoolean(KEY_RUNNING, value).apply()
    }

    private lateinit var wm: WindowManager
    private lateinit var lp: LayoutParams
    private var root: ComposeView? = null

    private val handler = Handler(Looper.getMainLooper())
    private var fgsStarted = false
    private var fgsTry = 0

    // Compose owners
    private val vmStore = ViewModelStore()
    private val vmOwner = object : ViewModelStoreOwner {
        override val viewModelStore: ViewModelStore = vmStore
    }
    private val savedOwner = object : SavedStateRegistryOwner {
        private val controller = SavedStateRegistryController.create(this)
        override val lifecycle get() = this@OverlayService.lifecycle
        override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry
        fun performRestore() = controller.performRestore(null)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        // 横画面に入ったら事故るので、最小コストで強制終了
        if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            stopSelf()
        }
    }

    // --- UI state ---
    private val STOCK_MAX = 5
    private val stocks = mutableStateListOf<Stroke>()
    private var isOpen by mutableStateOf(false)              // OPEN/CLOSE（5枚パネルもこれで開閉）
    private var canvasClosedByLimit by mutableStateOf(false) // 5枚到達でキャンバスが閉じたか
    private var overlayY by mutableIntStateOf(0)
    private var overlayX by mutableIntStateOf(0)             // ★横位置（縮小時のみ動く）

    // ★ 枠の倍率（100%基準・5%刻み。下限を割ったら100%へ戻る）
    private var scalePct by mutableIntStateOf(100)

    // ★ ユーザー設定（パネルOPEN時に読み直す。既定値は従来のハードコードと同じ）
    private var scaleLimit = GlyphSettings.DEFAULT_SCALE_LIMIT
    private var glyphColor by mutableStateOf(OverlayStyle.CURRENT_STROKE)
    private var frameColor by mutableStateOf(Color(GlyphSettings.DEFAULT_FRAME_COLOR))
    private var canvasBg by mutableStateOf(OverlayStyle.DRAW_BG)
    private var stockBg by mutableStateOf(OverlayStyle.STOCK_SLOT_BG)
    private var shadowEnabled by mutableStateOf(GlyphSettings.DEFAULT_SHADOW_ENABLED)
    private var shadowColor by mutableStateOf(Color(GlyphSettings.DEFAULT_SHADOW_COLOR))

    private fun reloadSettings() {
        scaleLimit = GlyphSettings.scaleLimit(this)
        glyphColor = Color(GlyphSettings.glyphColor(this))
        frameColor = Color(GlyphSettings.frameColor(this))
        shadowEnabled = GlyphSettings.shadowEnabled(this)
        shadowColor = Color(GlyphSettings.shadowColor(this))
        // 中央キャンバス：色味(EEEEFF)は固定、不透明度だけユーザー指定
        val a = (GlyphSettings.canvasAlpha(this) * 255 / 100).coerceIn(0, 255)
        canvasBg = Color(0xEE, 0xEE, 0xFF, a)
        // 5枚ストック枠：白ベース、不透明度は中央枠と独立（100%=透過なしまで可）
        val sa = (GlyphSettings.stockAlpha(this) * 255 / 100).coerceIn(0, 255)
        stockBg = Color(0xFF, 0xFF, 0xFF, sa)
        // 下限が現在倍率より上に変更されていたら100%へ戻す
        if (scalePct != 100 && scalePct < scaleLimit) snapTo100()
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        savedOwner.performRestore()
        reloadSettings()
        startForegroundNotifWithRetry()

        root = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@OverlayService)
            setViewTreeViewModelStoreOwner(vmOwner)
            setViewTreeSavedStateRegistryOwner(savedOwner)
            setContent {
                MaterialTheme {
                    Surface(color = Color.Transparent, tonalElevation = 0.dp, shadowElevation = 0.dp) {
                        OverlayUI()
                    }
                }
            }
        }

        // 初期は閉：当たり判定を最小に
        lp = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") LayoutParams.TYPE_PHONE,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START // 左上固定
            x = 0
            y = overlayY
            alpha = 1f
        }
        wm.addView(root, lp)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        vmStore.clear()
        runCatching { wm.removeView(root) }
        root = null
        setOverlayRunning(false)          // 保険で確実に落とす
        notifyOverlayState(false)         // 最終通知
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    private fun startForegroundNotifWithRetry() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Glyphdrawer overlay",
                    NotificationManager.IMPORTANCE_MIN
                ).apply { enableLights(false); enableVibration(false); setShowBadge(false) }
            )
        }
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("Overlay 稼働中")
            .setOngoing(true)
            .build()

        fun tryStart() {
            if (fgsStarted) return
            try {
                val type =
                    if (Build.VERSION.SDK_INT >= 34)
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    else 0
                ServiceCompat.startForeground(this, NOTIF_ID, notif, type)
                fgsStarted = true
                setOverlayRunning(true)   // 前景開始が通ったら記録
            } catch (_: Throwable) {
                if (++fgsTry <= 10) handler.postDelayed({ tryStart() }, 100L) else stopSelf()
            }
        }
        tryStart()
    }

    /** 終了（前景停止→self停止） */
    private fun endApp() {
        setOverlayRunning(false)          // まず記録を落とす
        notifyOverlayState(false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** メニューへ“状態変化”を通知 */
    private fun notifyOverlayState(running: Boolean) {
        val i = Intent(ACTION_OVERLAY_STATE)
            .setPackage(packageName)
            .putExtra(EXTRA_RUNNING, running)
        sendBroadcast(i)
    }

    /** 100%かつキャンバス表示中だけ MATCH_PARENT／それ以外は WRAP_CONTENT */
    private fun setWindowWidth(matchParent: Boolean) {
        lp.width = if (matchParent) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT
        lp.gravity = Gravity.TOP or Gravity.START
        root?.let { wm.updateViewLayout(it, lp) }
    }

    /** ★倍率を1段階下げる（5%刻み）。下限を割ったら100%へ戻す */
    private fun cycleScale() {
        val next = scalePct - 5
        if (next < scaleLimit) snapTo100() else scalePct = next
    }

    /** ★100%へ復帰：横位置を左端へ戻し、以後は上下スライドのみ */
    private fun snapTo100() {
        scalePct = 100
        overlayX = 0
        lp.x = 0
        root?.let { wm.updateViewLayout(it, lp) }
    }

    // ---------------- UI ----------------
    @Composable
    private fun OverlayUI() {
        var current by remember { mutableStateOf(emptyList<Offset>()) }
        var canvasSize by remember { mutableStateOf(IntSize.Zero) }

        // 表示可否
        val showPanel = isOpen
        val showCanvas = isOpen && !canvasClosedByLimit

        // ウインドウ幅はキャンバスの可視状態と倍率に同期（縮小時はWRAP_CONTENTで自由移動可）
        LaunchedEffect(showCanvas, scalePct) { setWindowWidth(showCanvas && scalePct == 100) }
        // OPEN時に設定を読み直し／CLOSE時にストックを必ず初期化
        LaunchedEffect(isOpen) {
            if (isOpen) {
                reloadSettings()
            } else {
                stocks.clear()
                canvasClosedByLimit = false
                current = emptyList()
            }
        }

        Column(
            modifier = Modifier
                .background(OverlayStyle.PANEL_BG)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            // ==== ヘッダ：左寄せ。ドラッグで位置移動 ============================
            // 100%時: 上下スライドのみ／縮小時(95%以下): 自由移動
            Row(
                modifier = Modifier.pointerInput(scalePct == 100) {
                    if (scalePct == 100) {
                        detectVerticalDragGestures { _, dy -> moveOverlayBy(0f, dy) }
                    } else {
                        detectDragGestures { change, drag ->
                            change.consume()
                            moveOverlayBy(drag.x, drag.y)
                        }
                    }
                },
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // OPEN/CLOSE トグル（灰 or 緑の“円”）
                DotToggleButton(
                    isOpen = isOpen,
                    onToggle = {
                        isOpen = !isOpen
                        current = emptyList() // トグル時は入力クリア
                        if (!isOpen) canvasClosedByLimit = false
                    }
                )

                if (showPanel) {
                    // 戻る（CLR相当）→ ⏪
                    EmojiButton("⏪") {
                        if (stocks.isNotEmpty()) {
                            stocks.removeAt(stocks.lastIndex)   // removeLast()はminSdk26でlintエラーになるため
                            if (stocks.size < STOCK_MAX) canvasClosedByLimit = false
                        }
                    }
                    // ★ 倍率ボタン：タップごとに 100→95→90→…→下限→100 と巡回
                    RoundButton(onClick = { cycleScale() }) {
                        Text("$scalePct", fontSize = 12.sp, textAlign = TextAlign.Center)
                    }
                    // 終わる → ❌（前景通知除去→Self停止）
                    EmojiButton("❌") { endApp() }
                }
            }

            // 5枚パネル（OPENで出る／CLOSEで消える／5枚到達でも消えない）
            if (showPanel) {
                Spacer(Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    repeat(STOCK_MAX) { i ->
                        val stroke = stocks.getOrNull(i)
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .background(stockBg)   // ★不透明度は独立設定（既定22%）
                        ) { if (stroke != null) Thumbnail(stroke) }
                    }
                }
            }

            // 中央キャンバス（OPENで出る／CLOSEで消える／5枚到達で閉じる）
            if (showCanvas) {
                Spacer(Modifier.height(8.dp))
                // ★ 倍率に応じた実寸幅（100%時は従来のfillMaxWidthと同じ実効幅になる）
                val dm = resources.displayMetrics
                val screenWdp = dm.widthPixels / dm.density
                val canvasWdp = (screenWdp * scalePct / 100f - 24f).coerceAtLeast(120f)
                Box(
                    modifier = Modifier
                        .width(canvasWdp.dp)
                        .aspectRatio(OverlayStyle.CANVAS_ASPECT)
                        .border(width = 2.dp, color = frameColor)  // ★外枠色（設定・既定は赤）
                        .background(canvasBg)                      // ★中央の不透明度（設定）
                        .onSizeChanged { canvasSize = it }
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = { p -> current = listOf(p) },
                                onDrag = { change, _ -> current = current + change.position },
                                onDragEnd = {
                                    if (current.isNotEmpty() && canvasSize.width > 0 && canvasSize.height > 0) {
                                        // ★ キャンバスサイズも一緒に保存
                                        stocks.add(
                                            Stroke(
                                                points = current,
                                                canvasW = canvasSize.width.toFloat(),
                                                canvasH = canvasSize.height.toFloat()
                                            )
                                        )
                                        current = emptyList()
                                        if (stocks.size >= STOCK_MAX) {
                                            // 5枚到達：キャンバスだけ閉じる（パネルは開いたまま）
                                            canvasClosedByLimit = true
                                        }
                                    } else {
                                        current = emptyList()
                                    }
                                }
                            )
                        }
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        // ★ シャドウ：本線と同形を右下に3pxズラして先に描く（背景がほぼ白のとき白飛び防止）
                        if (shadowEnabled) {
                            current.windowed(2) { (s, e) ->
                                drawLine(
                                    color = shadowColor,
                                    start = Offset(s.x + OverlayStyle.SHADOW_OFFSET, s.y + OverlayStyle.SHADOW_OFFSET),
                                    end = Offset(e.x + OverlayStyle.SHADOW_OFFSET, e.y + OverlayStyle.SHADOW_OFFSET),
                                    strokeWidth = OverlayStyle.CURRENT_STROKE_WIDTH
                                )
                            }
                        }
                        current.windowed(2) { (s, e) ->
                            drawLine(
                                color = glyphColor,   // ★グリフ色（設定・既定はオレンジ）
                                start = s, end = e,
                                strokeWidth = OverlayStyle.CURRENT_STROKE_WIDTH
                            )
                        }
                    }
                }
            }
        }
    }

    // ---- 共通UIパーツ -------------------------------------------------------

    /** 汎用：丸ボタン（中身は任意） */
    @Composable
    private fun RoundButton(
        onClick: () -> Unit,
        modifier: Modifier = Modifier,
        content: @Composable BoxScope.() -> Unit
    ) {
        Button(
            onClick = onClick,
            contentPadding = PaddingValues(0.dp),
            shape = CircleShape,
            modifier = modifier.size(OverlayStyle.BtnSize),
            elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp)
        ) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
                content = content
            )
        }
    }

    /** OPEN/CLOSE表示：テキストではなくCanvasの円で描画（グリフズレ防止） */
    @Composable
    private fun DotToggleButton(
        isOpen: Boolean,
        onToggle: () -> Unit,
    ) {
        val dotColor = if (isOpen) OverlayStyle.CLOSE_DOT else OverlayStyle.OPEN_DOT
        RoundButton(onClick = onToggle) {
            Canvas(modifier = Modifier.size(OverlayStyle.DotSize)) {
                drawCircle(color = dotColor)
            }
        }
    }

    /** ⏪／❌ の丸ボタン */
    @Composable
    private fun EmojiButton(emoji: String, onClick: () -> Unit) {
        RoundButton(onClick = onClick) {
            Text(emoji, fontSize = OverlayStyle.EmojiSize, textAlign = TextAlign.Center)
        }
    }

    // サムネ（原寸基準・左上アンカー・拡大しない）
    @Composable
    private fun Thumbnail(stroke: Stroke) {
        Canvas(Modifier.fillMaxSize()) {
            val dstW = size.width - OverlayStyle.THUMB_PAD * 2
            val dstH = size.height - OverlayStyle.THUMB_PAD * 2
            if (dstW <= 0f || dstH <= 0f || stroke.points.size < 2) return@Canvas

            // キャンバス→サムネの縮尺。拡大は禁止（=1を上限）
            val scale = min(1f, min(dstW / stroke.canvasW, dstH / stroke.canvasH))
            val offX = OverlayStyle.THUMB_PAD
            val offY = OverlayStyle.THUMB_PAD

            // 位置も大きさも「元キャンバス基準」を維持（＝左上アンカー）
            // ★ シャドウ：サムネ側も同じ形を右下に3pxズラして先に描く
            if (shadowEnabled) {
                stroke.points.windowed(2) { (s, e) ->
                    drawLine(
                        color = shadowColor,
                        start = Offset(s.x * scale + offX + OverlayStyle.SHADOW_OFFSET, s.y * scale + offY + OverlayStyle.SHADOW_OFFSET),
                        end = Offset(e.x * scale + offX + OverlayStyle.SHADOW_OFFSET, e.y * scale + offY + OverlayStyle.SHADOW_OFFSET),
                        strokeWidth = OverlayStyle.THUMB_STROKE_WIDTH
                    )
                }
            }
            stroke.points.windowed(2) { (s, e) ->
                drawLine(
                    color = glyphColor,   // ★サムネの線もグリフ色設定に連動
                    start = Offset(s.x * scale + offX, s.y * scale + offY),
                    end = Offset(e.x * scale + offX, e.y * scale + offY),
                    strokeWidth = OverlayStyle.THUMB_STROKE_WIDTH
                )
            }
        }
    }

    // オーバーレイ位置移動
    // 100%時: dx=0で呼ばれ上下のみ／縮小時: 自由移動（画面内にクランプ）
    private fun moveOverlayBy(dx: Float, dy: Float) {
        overlayX = (overlayX + dx.toInt()).coerceIn(0, overlayMaxX())
        overlayY = (overlayY + dy.toInt()).coerceIn(overlayMinY(), overlayMaxY())
        lp.x = overlayX
        lp.y = overlayY
        lp.gravity = Gravity.TOP or Gravity.START
        root?.let { wm.updateViewLayout(it, lp) }
    }

    private fun overlayMaxX(): Int {
        val dm = resources.displayMetrics
        return max(0, dm.widthPixels - (root?.width ?: 0))
    }

    private fun overlayMinY(): Int = 0
    private fun overlayMaxY(): Int {
        val dm = resources.displayMetrics
        val margin = (60 * dm.density).toInt()
        return max(0, dm.heightPixels - margin)
    }
}
