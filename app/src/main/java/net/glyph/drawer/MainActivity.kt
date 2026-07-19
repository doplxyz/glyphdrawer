package net.glyph.drawer

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.verticalScroll   // ★これを追加
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import net.glyph.drawer.overlay.OverlayService
import androidx.compose.ui.graphics.Color
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import androidx.compose.ui.graphics.luminance


class MainActivity : ComponentActivity() {

    // Android 13+ 通知許可（前景サービスの通知表示のため。一度だけ要求）
    private val requestNotifPerm =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* no-op */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33) {
            requestNotifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MenuScreen()
                }
            }
        }
    }
}

// ===== メニュー項目の分類 =====
// ボタンID
private enum class MenuId {
    PERMS, OPEN, MINIMIZE, ABOUT, END,
    SCALE_LIMIT, GLYPH_COLOR, FRAME_COLOR, CANVAS_ALPHA, STOCK_ALPHA,
    SHADOW_ENABLED, SHADOW_COLOR
}

// ★ 常にメインメニューに含まれる必須項目（設定へは仕舞えない）
private val FixedMenuIds = listOf(MenuId.OPEN, MenuId.MINIMIZE, MenuId.END)

// ★ メインメニューの既定表示（初回起動時はこれだけが表示される）
private val MainDefaultOrder = FixedMenuIds

// ★「設定」に仕舞える項目の既定順（設定画面での表示順。並び替えは不要）
private val SettingsDefaultOrder = listOf(
    MenuId.SCALE_LIMIT,    // 倍率下限
    MenuId.GLYPH_COLOR,    // グリフ色
    MenuId.SHADOW_ENABLED, // なぞり線シャドウ ON/OFF
    MenuId.SHADOW_COLOR,   // シャドウ色
    MenuId.FRAME_COLOR,    // 外枠色
    MenuId.CANVAS_ALPHA,   // 中央枠色
    MenuId.STOCK_ALPHA,    // グリフ5枚枠色
    MenuId.PERMS,          // 権限を開く
    MenuId.ABOUT           // このアプリについて / ライセンス
)

// ===== メインメニューの並び順の保存/復元 =====
// ★ メインメニューに表示中の項目（固定3項目＋任意で表に出した設定項目）はドラッグで並び替え可能。
//    「設定」に仕舞われている項目は並び替え不要（☆タップで表に追加するだけ）。
private const val MENU_ORDER_PREF = "menu_order_pref"
private const val MAIN_ORDER_KEY  = "main_order_v1"

// 保存：カンマ区切り
private fun saveMainOrder(ctx: android.content.Context, order: List<MenuId>) {
    val joined = order.joinToString(",") { it.name }
    val sp = ctx.getSharedPreferences(MENU_ORDER_PREF, android.content.Context.MODE_PRIVATE)
    sp.edit().putString(MAIN_ORDER_KEY, joined).apply()
}

// 復元：未知値は除外。固定3項目が欠けていたら先頭に補完
private fun loadMainOrder(ctx: android.content.Context): List<MenuId> {
    val sp = ctx.getSharedPreferences(MENU_ORDER_PREF, android.content.Context.MODE_PRIVATE)
    val s = sp.getString(MAIN_ORDER_KEY, null) ?: return MainDefaultOrder
    val parsed = s.split(",")
        .mapNotNull { runCatching { MenuId.valueOf(it) }.getOrNull() }
        .distinct()
    val missingFixed = FixedMenuIds.filter { it !in parsed }
    return missingFixed + parsed
}

// === 追加：サービス起動状態の読取 ============================
private fun loadOverlayRunning(ctx: android.content.Context): Boolean {
    val sp = ctx.getSharedPreferences("overlay_state_pref", android.content.Context.MODE_PRIVATE)
    return sp.getBoolean("running", false)
}
@Composable
fun MenuScreen() {                      // ← ctx引数を廃止
    val ctx = LocalContext.current      // ← ここで取得して以後そのまま使う
    // 既存の状態群（例）
    // → 置換（起動時点で永続値を反映）
    var running by remember {
        mutableStateOf(loadOverlayRunning(ctx))
    }
    var canOverlay by remember { mutableStateOf(false) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current

    // ★ メインメニューの並び順：起動時に復元 → 状態に保持（ドラッグで入替え、ドロップ時に自動保存）
    var mainOrder by remember { mutableStateOf(loadMainOrder(ctx)) }
    // ★「設定」画面を開いているか
    var showSettings by remember { mutableStateOf(false) }

    // ★ About/License ダイアログ表示フラグ
    var showAbout by remember { mutableStateOf(false) }

    // ★ オーバーレイ設定（タップで巡回 → 即保存。サービスはパネルOPEN時に読み直す）
    var scaleLimit    by remember { mutableStateOf(GlyphSettings.scaleLimit(ctx)) }
    var glyphColor    by remember { mutableStateOf(GlyphSettings.glyphColor(ctx)) }
    var frameColor    by remember { mutableStateOf(GlyphSettings.frameColor(ctx)) }
    var canvasAlpha   by remember { mutableStateOf(GlyphSettings.canvasAlpha(ctx)) }
    var stockAlpha    by remember { mutableStateOf(GlyphSettings.stockAlpha(ctx)) }
    var shadowEnabled by remember { mutableStateOf(GlyphSettings.shadowEnabled(ctx)) }
    var shadowColor   by remember { mutableStateOf(GlyphSettings.shadowColor(ctx)) }

    // ★「設定」を開いている間は端末の「戻る」でメインメニューへ復帰
    androidx.activity.compose.BackHandler(enabled = showSettings) { showSettings = false }

    // === 既存：権限・復帰のDisposableEffectなど（あなたの元コードを残す） ===
    DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, ev ->
            if (ev == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                canOverlay = android.provider.Settings.canDrawOverlays(ctx)
                running = loadOverlayRunning(ctx)   // ★ 追加：復帰時も同期
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    // === 既存：OverlayService 停止通知の受信（ContextCompat.registerReceiver版） ===
    DisposableEffect(Unit) {
        val action = "net.glyph.drawer.OVERLAY_STATE"
        val filter = android.content.IntentFilter(action)
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                if (intent?.action == action) {
                    running = intent.getBooleanExtra("running", false)
                }
            }
        }
        val flags = if (android.os.Build.VERSION.SDK_INT >= 33)
            android.content.Context.RECEIVER_NOT_EXPORTED else 0
        androidx.core.content.ContextCompat.registerReceiver(ctx, receiver, filter, flags)
        onDispose { runCatching { ctx.unregisterReceiver(receiver) } }
    }

    // ====== UI ===============================================================
    // ダイアログ表示
    if (showAbout) {
        AboutDialog(onDismiss = { showAbout = false })
    }

    // ボタンの挙動・見た目はメイン/設定どちらの画面でも共通
    val labelOf: (MenuId) -> String = { id ->
        menuLabel(id, scaleLimit, glyphColor, frameColor, canvasAlpha, stockAlpha, shadowEnabled, shadowColor)
    }
    val tintOf: (MenuId) -> Int? = { id ->
        when (id) {
            MenuId.GLYPH_COLOR  -> glyphColor
            MenuId.FRAME_COLOR  -> frameColor
            MenuId.SHADOW_COLOR -> shadowColor
            else                -> null
        }
    }
    val isEnabled: (MenuId) -> Boolean = { id ->
        when (id) {
            MenuId.OPEN -> canOverlay && !running
            MenuId.END  -> running
            else        -> true
        }
    }
    val onMenuClick: (MenuId) -> Unit = { id ->
        when (id) {
            MenuId.PERMS -> {
                requestOverlayPermission(ctx)
            }
            MenuId.OPEN -> {
                startOverlayService(ctx)
                running = true
            }
            MenuId.MINIMIZE -> {
                minimizeApp(ctx)
            }
            MenuId.ABOUT -> {
                // ★ About / License ダイアログを開く
                showAbout = true
            }
            MenuId.END -> {
                stopOverlayFromMenu(ctx)
                running = false
            }
            // ★ 設定系：タップで選択肢を巡回 → 即保存
            MenuId.SCALE_LIMIT -> {
                scaleLimit = GlyphSettings.next(GlyphSettings.SCALE_LIMIT_CHOICES, scaleLimit)
                GlyphSettings.setScaleLimit(ctx, scaleLimit)
            }
            MenuId.GLYPH_COLOR -> {
                val cur = GlyphSettings.paletteNameOf(glyphColor)
                glyphColor = GlyphSettings.next(GlyphSettings.PALETTE, cur).argb
                GlyphSettings.setGlyphColor(ctx, glyphColor)
            }
            MenuId.FRAME_COLOR -> {
                val cur = GlyphSettings.paletteNameOf(frameColor)
                frameColor = GlyphSettings.next(GlyphSettings.PALETTE, cur).argb
                GlyphSettings.setFrameColor(ctx, frameColor)
            }
            MenuId.CANVAS_ALPHA -> {
                canvasAlpha = GlyphSettings.next(GlyphSettings.CANVAS_ALPHA_CHOICES, canvasAlpha)
                GlyphSettings.setCanvasAlpha(ctx, canvasAlpha)
            }
            MenuId.STOCK_ALPHA -> {
                stockAlpha = GlyphSettings.next(GlyphSettings.STOCK_ALPHA_CHOICES, stockAlpha)
                GlyphSettings.setStockAlpha(ctx, stockAlpha)
            }
            // ★ なぞり線シャドウ：ON/OFFはタップで反転、色は巡回。ともに即保存
            MenuId.SHADOW_ENABLED -> {
                shadowEnabled = !shadowEnabled
                GlyphSettings.setShadowEnabled(ctx, shadowEnabled)
            }
            MenuId.SHADOW_COLOR -> {
                val cur = GlyphSettings.paletteNameOf(shadowColor)
                shadowColor = GlyphSettings.next(GlyphSettings.PALETTE, cur).argb
                GlyphSettings.setShadowColor(ctx, shadowColor)
            }
        }
    }

    // 画面中央（縦横とも）にメニュー一式を配置
    Box(Modifier.fillMaxSize().padding(16.dp)) {
        if (showSettings) {
            SettingsContent(
                modifier = Modifier.align(Alignment.Center),
                hiddenItems = SettingsDefaultOrder.filter { it !in mainOrder },
                labelOf = labelOf,
                tintOf = tintOf,
                isEnabled = isEnabled,
                onClick = onMenuClick,
                onAddToMain = { id ->
                    mainOrder = mainOrder + id
                    saveMainOrder(ctx, mainOrder)
                },
                onBack = { showSettings = false }
            )
        } else {
            MainMenuContent(
                modifier = Modifier.align(Alignment.Center),
                running = running,
                order = mainOrder,
                labelOf = labelOf,
                tintOf = tintOf,
                isEnabled = isEnabled,
                onClick = onMenuClick,
                onReorder = { from, to ->
                    mainOrder = mainOrder.toMutableList().apply { add(to, removeAt(from)) }
                },
                onReorderSaved = { saveMainOrder(ctx, mainOrder) },
                onRemoveFromMain = { id ->
                    if (id !in FixedMenuIds) {
                        mainOrder = mainOrder - id
                        saveMainOrder(ctx, mainOrder)
                    }
                },
                onOpenSettings = { showSettings = true }
            )
        }
    }
}

// ===== メイン画面：固定3項目 + 任意で表に出した設定項目（ドラッグで並び替え可） + 「設定」への入口 =====
@Composable
private fun MainMenuContent(
    modifier: Modifier = Modifier,
    running: Boolean,
    order: List<MenuId>,
    labelOf: (MenuId) -> String,
    tintOf: (MenuId) -> Int?,
    isEnabled: (MenuId) -> Boolean,
    onClick: (MenuId) -> Unit,
    onReorder: (from: Int, to: Int) -> Unit,
    onReorderSaved: () -> Unit,
    onRemoveFromMain: (MenuId) -> Unit,
    onOpenSettings: () -> Unit
) {
    val listState = rememberLazyListState()
    val reorderState = rememberReorderableLazyListState(listState) { from, to ->
        onReorder(from.index, to.index)
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // 状態インジケータ
        Text(if (running) "常駐: 起動中" else "常駐: 停止中")
        Spacer(Modifier.height(12.dp))

        // ★ メニュー本体：☰ハンドルでドラッグ並び替え → ドロップした瞬間に自動保存
        LazyColumn(
            state = listState,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .widthIn(min = 280.dp, max = 380.dp)
                .weight(1f, fill = false)
        ) {
            items(order, key = { it.name }) { id ->
                ReorderableItem(reorderState, key = id.name) { isDragging ->
                    Surface(
                        shadowElevation = if (isDragging) 6.dp else 0.dp,
                        color = Color.Transparent
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            // ≡ ドラッグハンドル
                            IconButton(
                                onClick = {},
                                modifier = Modifier.draggableHandle(
                                    onDragStopped = onReorderSaved
                                )
                            ) {
                                Text("☰", fontSize = 20.sp)
                            }
                            MenuButton(
                                label = labelOf(id),
                                tint = tintOf(id),
                                enabled = isEnabled(id),
                                modifier = Modifier.weight(1f),
                                onClick = { onClick(id) }
                            )
                            // ★ 設定由来の項目のみ：タップで「設定」へ戻す
                            if (id !in FixedMenuIds) {
                                IconButton(onClick = { onRemoveFromMain(id) }) {
                                    Text("★", fontSize = 20.sp)
                                }
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onOpenSettings,
            modifier = Modifier
                .widthIn(min = 280.dp, max = 380.dp)
                .fillMaxWidth()
                .heightIn(min = 48.dp)
        ) {
            Text("設定 / Setting")
        }
    }
}

// ===== 設定画面：仕舞われた項目を一覧表示（並び替え不要）・☆タップで表(メインメニュー)へ追加 =====
@Composable
private fun SettingsContent(
    modifier: Modifier = Modifier,
    hiddenItems: List<MenuId>,
    labelOf: (MenuId) -> String,
    tintOf: (MenuId) -> Int?,
    isEnabled: (MenuId) -> Boolean,
    onClick: (MenuId) -> Unit,
    onAddToMain: (MenuId) -> Unit,
    onBack: () -> Unit
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.widthIn(min = 280.dp, max = 380.dp)
        ) {
            TextButton(onClick = onBack) { Text("← 戻る / Back") }
        }
        Text("設定 / Setting")
        Spacer(Modifier.height(12.dp))

        if (hiddenItems.isEmpty()) {
            Text("表に表示していない項目はありません / Nothing hidden")
        }

        // ★ ☆タップ：表(メインメニュー)に追加（即保存）。この一覧自体は並び替え不要
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .widthIn(min = 280.dp, max = 380.dp)
                .weight(1f, fill = false)
        ) {
            items(hiddenItems, key = { it.name }) { id ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    MenuButton(
                        label = labelOf(id),
                        tint = tintOf(id),
                        enabled = isEnabled(id),
                        modifier = Modifier.weight(1f),
                        onClick = { onClick(id) }
                    )
                    IconButton(onClick = { onAddToMain(id) }) {
                        Text("☆", fontSize = 20.sp)
                    }
                }
            }
        }
    }
}

// ラベル生成（設定系は現在値を埋め込む）
private fun menuLabel(
    id: MenuId,
    scaleLimit: Int,
    glyphColor: Int,
    frameColor: Int,
    canvasAlpha: Int,
    stockAlpha: Int,
    shadowEnabled: Boolean,
    shadowColor: Int
): String = when (id) {
    MenuId.PERMS        -> "権限を開く / Open permissions"
    MenuId.OPEN         -> "手書きパネルを展開 / Open overlay"
    MenuId.MINIMIZE     -> "設定画面最小化 / Minimize"
    MenuId.ABOUT        -> "このアプリについて / About & License"
    MenuId.END          -> "常駐終了 / End service"
    MenuId.SCALE_LIMIT  -> "倍率下限 ${scaleLimit}% / Min zoom ${scaleLimit}%"
    MenuId.GLYPH_COLOR  -> GlyphSettings.paletteNameOf(glyphColor)
        .let { "グリフ色 ${it.ja} / Glyph color: ${it.en}" }
    MenuId.FRAME_COLOR  -> GlyphSettings.paletteNameOf(frameColor)
        .let { "外枠色 ${it.ja} / Frame color: ${it.en}" }
    MenuId.CANVAS_ALPHA -> "中央枠色 ${canvasAlpha}% / Canvas opacity ${canvasAlpha}%"
    MenuId.STOCK_ALPHA  -> "グリフ5枚枠色 ${stockAlpha}% / Stock panel opacity ${stockAlpha}%"
    MenuId.SHADOW_ENABLED -> if (shadowEnabled) "なぞり線シャドウ ON / Stroke shadow ON"
                             else               "なぞり線シャドウ OFF / Stroke shadow OFF"
    MenuId.SHADOW_COLOR -> GlyphSettings.paletteNameOf(shadowColor)
        .let { "シャドウ色 ${it.ja} / Shadow color: ${it.en}" }
}

// === メニューボタン単体（並び替えは呼び出し側の≡ハンドルが担当） =========
@Composable
private fun MenuButton(
    label: String,
    tint: Int?,               // 色設定ボタンは現在色をボタン背景で見せる（null=通常色）
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val btnColors = if (tint != null) {
        val bg = Color(tint)
        val fg = if (bg.luminance() > 0.5f) Color.Black else Color.White
        ButtonDefaults.buttonColors(containerColor = bg, contentColor = fg)
    } else {
        ButtonDefaults.buttonColors()
    }
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = btnColors,
        modifier = modifier.heightIn(min = 48.dp) // 親指で押しやすい高さ
    ) {
        Text(
            label,
            maxLines = 2,            // 日英併記でも省略しにくく
            textAlign = TextAlign.Center
        )
    }
}


// 通知許可：Android 13+ は設定画面を開く（ランチャー未使用の簡易版）
private fun requestNotificationPermissionIfNeeded(ctx: android.content.Context) {
    if (android.os.Build.VERSION.SDK_INT >= 33) {
        val i = android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName)
        ctx.startActivity(i)
    }
}

// オーバーレイ許可：設定画面へ誘導
private fun requestOverlayPermission(ctx: android.content.Context) {
    val uri = android.net.Uri.parse("package:${ctx.packageName}")
    val i = android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri)
    i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    ctx.startActivity(i)
}

// 前景サービス起動（手書きパネル 展開）
private fun startOverlayService(ctx: android.content.Context) {
    val it = android.content.Intent(ctx, net.glyph.drawer.overlay.OverlayService::class.java)
    androidx.core.content.ContextCompat.startForegroundService(ctx, it)
}

// 画面最小化（優先：moveTaskToBack、保険：HOMEへ）
private fun minimizeApp(ctx: android.content.Context) {
    (ctx as? android.app.Activity)?.moveTaskToBack(true) ?: run {
        val home = android.content.Intent(android.content.Intent.ACTION_MAIN)
            .addCategory(android.content.Intent.CATEGORY_HOME)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(home)
    }
}

// 常駐終了（サービス停止）
private fun stopOverlayFromMenu(ctx: android.content.Context) {
    val it = android.content.Intent(ctx, net.glyph.drawer.overlay.OverlayService::class.java)
    ctx.stopService(it)
}

@Composable
private fun AboutDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("閉じる")
            }
        },
        title = {
            Text("このアプリについて / ライセンス")
        },
        text = {
            val scrollState = androidx.compose.foundation.rememberScrollState()

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 0.dp, max = 320.dp)
                    .verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("【アプリについて】")
                Text("アプリ名: GlyphDrawer")
                Text("バージョン: ${BuildConfig.VERSION_NAME}")   // ★ ハードコード廃止（ズレ防止）

                Spacer(Modifier.height(8.dp))

                Text("【権利表示】")
                Text("© 2025–2026 GlyphDrawer Project. All rights reserved.")

                Text("本アプリは、各種ゲーム等で用いられるグリフ／シンボル入力パターンの練習およびメモを目的としたツールです。")
                Text("本アプリは、特定の企業・団体・サービスとは無関係の、個人による非公式ツールとして提供されています。")

                Spacer(Modifier.height(8.dp))

                Text("【利用しているオープンソースソフトウェア】")
                Text("Android / AndroidX / Jetpack Compose / Material3 / Material Components")
                Text("Copyright (C) 2005–2025 The Android Open Source Project")
                Text("and other contributors.")
                Text("Licensed under the Apache License, Version 2.0.")

                Text("Kotlin standard library")
                Text("Copyright (C) JetBrains s.r.o.")
                Text("and Kotlin contributors.")
                Text("Licensed under the Apache License, Version 2.0.")

                Text("Reorderable (sh.calvin.reorderable)")
                Text("Copyright (c) 2023 Calvin Liang")
                Text("Licensed under the Apache License, Version 2.0.")

                Text("※上記のほか、本アプリの Gradle 依存関係に含まれる")
                Text("AndroidX / Jetpack / Google ライブラリの多くがApache License 2.0 の下で配布されています。")
                Text("Apache License, Version 2.0 の全文は次を参照してください:")
                Text("https://www.apache.org/licenses/LICENSE-2.0")
            }
        }
    )
}