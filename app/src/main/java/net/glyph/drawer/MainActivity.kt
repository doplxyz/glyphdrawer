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
import androidx.compose.foundation.verticalScroll   // ★これを追加
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import net.glyph.drawer.overlay.OverlayService
import androidx.compose.ui.graphics.Color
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

// ===== メニュー順序の保存/復元 =====
private const val MENU_ORDER_PREF = "menu_order_pref"
private const val MENU_ORDER_KEY  = "menu_order_v2"   // ★項目追加に伴い既定順を刷新（v1は破棄）

// ボタンID
// ★ 追加: SCALE_LIMIT（倍率下限）/ GLYPH_COLOR / FRAME_COLOR / CANVAS_ALPHA（オーバーレイ設定）
private enum class MenuId { PERMS, OPEN, MINIMIZE, ABOUT, END, SCALE_LIMIT, GLYPH_COLOR, FRAME_COLOR, CANVAS_ALPHA }

// 既定順（上→下）
private val DefaultOrder = listOf(
    MenuId.OPEN,         // 手書きパネルを展開
    MenuId.MINIMIZE,     // 設定画面最小化
    MenuId.SCALE_LIMIT,  // 倍率下限
    MenuId.GLYPH_COLOR,  // グリフ色
    MenuId.FRAME_COLOR,  // 外枠色
    MenuId.CANVAS_ALPHA, // 中央枠色（不透明度）
    MenuId.END,          // 常駐終了
    MenuId.PERMS,        // 権限を開く
    MenuId.ABOUT         // このアプリについて / ライセンス
)

// 保存：カンマ区切り
private fun saveMenuOrder(ctx: android.content.Context, order: List<MenuId>) {
    val joined = order.joinToString(",") { it.name }
    val sp = ctx.getSharedPreferences(MENU_ORDER_PREF, android.content.Context.MODE_PRIVATE)
    sp.edit().putString(MENU_ORDER_KEY, joined).apply()
}

// 復元：未知値は既定にフォールバック
private fun loadMenuOrder(ctx: android.content.Context): List<MenuId> {
    val sp = ctx.getSharedPreferences(MENU_ORDER_PREF, android.content.Context.MODE_PRIVATE)
    val s = sp.getString(MENU_ORDER_KEY, null) ?: return DefaultOrder
    val parsed = s.split(",").mapNotNull { runCatching { MenuId.valueOf(it) }.getOrNull() }
    // 既定と差異があっても「既定の集合」に射影して順序だけ尊重
    val canonical = DefaultOrder.toSet()
    val compact = parsed.filter { it in canonical }.distinct()
    val missing = DefaultOrder.filter { it !in compact }
    return (compact + missing).take(DefaultOrder.size)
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

    // ★ 並び順：起動時に復元 → 状態に保持
    var order by remember { mutableStateOf(loadMenuOrder(ctx)) }
    var editMode by remember { mutableStateOf(false) }

    // ★ About/License ダイアログ表示フラグ
    var showAbout by remember { mutableStateOf(false) }

    // ★ オーバーレイ設定（タップで巡回 → 即保存。サービスはパネルOPEN時に読み直す）
    var scaleLimit  by remember { mutableStateOf(GlyphSettings.scaleLimit(ctx)) }
    var glyphColor  by remember { mutableStateOf(GlyphSettings.glyphColor(ctx)) }
    var frameColor  by remember { mutableStateOf(GlyphSettings.frameColor(ctx)) }
    var canvasAlpha by remember { mutableStateOf(GlyphSettings.canvasAlpha(ctx)) }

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

    Column(Modifier.padding(16.dp)) {
        // 上段：編集モードのトグル＋保存ボタン
        Box(Modifier.fillMaxSize()) {
            // 画面中央に幅制限つきコンテナ（狭画面でも文字が切れにくい）
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .widthIn(min = 280.dp, max = 380.dp)
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // 上段：編集トグルと保存ボタン（中央）
                // 上段：編集トグル（1ボタン）— OFF時に自動保存／色で状態表示
                val isEditing = editMode
                val container = if (isEditing) Color(0xFF2E7D32) else Color(0xFFA5D6A7) // 濃緑 / 薄緑
                val content   = if (isEditing) Color.White else Color.Black

                Button(
                    onClick = {
                        if (isEditing) {
                            // 編集終了：保存して通常へ
                            saveMenuOrder(ctx, order)
                            editMode = false
                        } else {
                            // 編集開始
                            editMode = true
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = container,
                        contentColor = content
                    )
                ) {
                    Text("メニュー並び替え / Menu layout change", maxLines = 1)
                }

                // 状態インジケータ
                Text(if (running) "常駐: 起動中" else "常駐: 停止中")

                // ボタン群（縦並び・中央）
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    order.forEachIndexed { idx, id ->
                        MenuButton(
                            label = menuLabel(id, scaleLimit, glyphColor, frameColor, canvasAlpha),
                            tint = when (id) {
                                MenuId.GLYPH_COLOR -> glyphColor
                                MenuId.FRAME_COLOR -> frameColor
                                else               -> null
                            },
                            enabled = when (id) {
                                MenuId.OPEN -> canOverlay && !running
                                MenuId.END  -> running
                                else        -> true
                            },
                            editMode = editMode,
                            canMoveUp = idx > 0,
                            canMoveDown = idx < order.lastIndex,
                            onMoveUp = {
                                if (idx > 0) order = order.toMutableList().apply {
                                    add(idx - 1, removeAt(idx))
                                }
                            },
                            onMoveDown = {
                                if (idx < order.lastIndex) order = order.toMutableList().apply {
                                    add(idx + 1, removeAt(idx))
                                }
                            },
                            onClick = {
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
                                }
                            }
                        )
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
    canvasAlpha: Int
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
}

// === ここから差し替え（MenuButton の全文定義）============================
@Composable
private fun MenuButton(
    label: String,
    tint: Int?,               // 色設定ボタンは現在色をボタン背景で見せる（null=通常色）
    enabled: Boolean,
    editMode: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        if (editMode) {
            Column(
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                androidx.compose.material3.IconButton(onClick = onMoveUp, enabled = canMoveUp) {
                    Text("⬆️")
                }
                androidx.compose.material3.IconButton(onClick = onMoveDown, enabled = canMoveDown) {
                    Text("⏬️")
                }
            }
        }
        val btnColors = if (tint != null) {
            val bg = Color(tint)
            val fg = if (bg.luminance() > 0.5f) Color.Black else Color.White
            ButtonDefaults.buttonColors(containerColor = bg, contentColor = fg)
        } else {
            ButtonDefaults.buttonColors()
        }
        androidx.compose.material3.Button(
            onClick = onClick,
            enabled = enabled,
            colors = btnColors,
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp) // 親指で押しやすい高さ
        ) {
            Text(
                label,
                maxLines = 2,            // 日英併記でも省略しにくく
                textAlign = TextAlign.Center
            )
        }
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
                Text("© 2025 GlyphDrawer Project. All rights reserved.")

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

                Text("※上記のほか、本アプリの Gradle 依存関係に含まれる")
                Text("AndroidX / Jetpack / Google ライブラリの多くがApache License 2.0 の下で配布されています。")
                Text("Apache License, Version 2.0 の全文は次を参照してください:")
                Text("https://www.apache.org/licenses/LICENSE-2.0")
            }
        }
    )
}