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

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        savedOwner.performRestore()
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

    /** キャンバス表示中だけ MATCH_PARENT／それ以外は WRAP_CONTENT */
    private fun setWindowWidth(canvasVisible: Boolean) {
        lp.width = if (canvasVisible) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT
        lp.gravity = Gravity.TOP or Gravity.START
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

        // ウインドウ幅はキャンバスの可視状態に同期
        LaunchedEffect(showCanvas) { setWindowWidth(showCanvas) }
        // CLOSE時にストックを必ず初期化
        LaunchedEffect(isOpen) {
            if (!isOpen) {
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
            // ==== ヘッダ：左寄せ。上下ドラッグで位置移動 =======================
            Row(
                modifier = Modifier.pointerInput(Unit) {
                    detectVerticalDragGestures { _, dy -> moveOverlayBy(dy) }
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
                            stocks.removeLast()
                            if (stocks.size < STOCK_MAX) canvasClosedByLimit = false
                        }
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
                                .background(OverlayStyle.STOCK_SLOT_BG)
                        ) { if (stroke != null) Thumbnail(stroke) }
                    }
                }
            }

            // 中央キャンバス（OPENで出る／CLOSEで消える／5枚到達で閉じる）
            if (showCanvas) {
                Spacer(Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(OverlayStyle.CANVAS_ASPECT)
                        .border(width = 2.dp, color = Color.Red)   // ★赤い枠線を追加
                        .background(OverlayStyle.DRAW_BG)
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
                        current.windowed(2) { (s, e) ->
                            drawLine(
                                color = OverlayStyle.CURRENT_STROKE,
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
            stroke.points.windowed(2) { (s, e) ->
                drawLine(
                    color = OverlayStyle.STOCK_STROKE,
                    start = Offset(s.x * scale + offX, s.y * scale + offY),
                    end = Offset(e.x * scale + offX, e.y * scale + offY),
                    strokeWidth = OverlayStyle.THUMB_STROKE_WIDTH
                )
            }
        }
    }

    // オーバーレイ位置移動（左固定のまま）
    private fun moveOverlayBy(dy: Float) {
        overlayY = (overlayY + dy.toInt()).coerceIn(overlayMinY(), overlayMaxY())
        lp.y = overlayY
        lp.gravity = Gravity.TOP or Gravity.START
        root?.let { wm.updateViewLayout(it, lp) }
    }

    private fun overlayMinY(): Int = 0
    private fun overlayMaxY(): Int {
        val dm = resources.displayMetrics
        val margin = (60 * dm.density).toInt()
        return max(0, dm.heightPixels - margin)
    }
}
