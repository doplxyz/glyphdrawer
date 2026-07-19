package net.glyph.drawer

import android.content.Context

/**
 * ユーザー設定の保存/読出し（MainActivity と OverlayService の共有窓口）
 * - 倍率下限（%）
 * - グリフ色（なぞり線）
 * - 外枠色
 * - 中央キャンバスの不透明度（%）
 */
object GlyphSettings {

    private const val PREF = "overlay_settings_pref"
    private const val KEY_SCALE_LIMIT    = "scale_limit_pct"
    private const val KEY_GLYPH_COLOR    = "glyph_color_argb"
    private const val KEY_FRAME_COLOR    = "frame_color_argb"
    private const val KEY_CANVAS_ALPHA   = "canvas_alpha_pct"
    private const val KEY_STOCK_ALPHA    = "stock_alpha_pct"
    private const val KEY_SHADOW_ENABLED = "shadow_enabled"
    private const val KEY_SHADOW_COLOR   = "shadow_color_argb"

    // ===== 既定値（従来のハードコード値と同じ見た目） =====
    const val DEFAULT_SCALE_LIMIT    = 50
    const val DEFAULT_GLYPH_COLOR    = 0xFFF57C00.toInt()  // オレンジ（従来の CURRENT_STROKE）
    const val DEFAULT_FRAME_COLOR    = 0xFFFF0000.toInt()  // 赤（従来の border 色）
    const val DEFAULT_CANVAS_ALPHA   = 12                  // ≒従来の α0x1E(30/255)
    const val DEFAULT_STOCK_ALPHA    = 22                  // ≒従来の α0x37(55/255)
    const val DEFAULT_SHADOW_ENABLED = false               // 既定はOFF（従来の見た目を維持）
    const val DEFAULT_SHADOW_COLOR   = 0xFF000000.toInt()  // 黒（白飛び対策の既定色）

    // ===== タップで巡回する選択肢 =====
    val SCALE_LIMIT_CHOICES = listOf(50, 55, 60, 65, 70, 75, 80, 85, 90, 95)
    val CANVAS_ALPHA_CHOICES = listOf(0, 5, 10, 12, 15, 20, 25, 30, 40, 50)
    // 5枚ストック枠は透過なし(100%)まで選べる
    val STOCK_ALPHA_CHOICES = listOf(0, 10, 20, 22, 30, 40, 50, 60, 75, 90, 100)

    /** 色パレット（日本語名 / 英語名 / ARGB） */
    data class PaletteColor(val ja: String, val en: String, val argb: Int)
    val PALETTE = listOf(
        PaletteColor("橙", "Orange", 0xFFF57C00.toInt()),
        PaletteColor("赤", "Red",    0xFFFF0000.toInt()),
        PaletteColor("緑", "Green",  0xFF2E7D32.toInt()),
        PaletteColor("青", "Blue",   0xFF1565C0.toInt()),
        PaletteColor("黄", "Yellow", 0xFFFDD835.toInt()),
        PaletteColor("紫", "Purple", 0xFF8E24AA.toInt()),
        PaletteColor("白", "White",  0xFFFFFFFF.toInt()),
        PaletteColor("黒", "Black",  0xFF000000.toInt()),
    )

    fun paletteNameOf(argb: Int): PaletteColor =
        PALETTE.firstOrNull { it.argb == argb } ?: PaletteColor("?", "?", argb)

    /** リスト内の現在値の次を返す（末尾なら先頭へ。リスト外なら先頭） */
    fun <T> next(choices: List<T>, current: T): T {
        val i = choices.indexOf(current)
        return if (i < 0) choices.first() else choices[(i + 1) % choices.size]
    }

    // ===== 読出し =====
    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun scaleLimit(ctx: Context): Int      = sp(ctx).getInt(KEY_SCALE_LIMIT, DEFAULT_SCALE_LIMIT)
    fun glyphColor(ctx: Context): Int      = sp(ctx).getInt(KEY_GLYPH_COLOR, DEFAULT_GLYPH_COLOR)
    fun frameColor(ctx: Context): Int      = sp(ctx).getInt(KEY_FRAME_COLOR, DEFAULT_FRAME_COLOR)
    fun canvasAlpha(ctx: Context): Int     = sp(ctx).getInt(KEY_CANVAS_ALPHA, DEFAULT_CANVAS_ALPHA)
    fun stockAlpha(ctx: Context): Int      = sp(ctx).getInt(KEY_STOCK_ALPHA, DEFAULT_STOCK_ALPHA)
    fun shadowEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_SHADOW_ENABLED, DEFAULT_SHADOW_ENABLED)
    fun shadowColor(ctx: Context): Int     = sp(ctx).getInt(KEY_SHADOW_COLOR, DEFAULT_SHADOW_COLOR)

    // ===== 保存 =====
    fun setScaleLimit(ctx: Context, v: Int)  = sp(ctx).edit().putInt(KEY_SCALE_LIMIT, v).apply()
    fun setGlyphColor(ctx: Context, v: Int)  = sp(ctx).edit().putInt(KEY_GLYPH_COLOR, v).apply()
    fun setFrameColor(ctx: Context, v: Int)  = sp(ctx).edit().putInt(KEY_FRAME_COLOR, v).apply()
    fun setCanvasAlpha(ctx: Context, v: Int) = sp(ctx).edit().putInt(KEY_CANVAS_ALPHA, v).apply()
    fun setStockAlpha(ctx: Context, v: Int)  = sp(ctx).edit().putInt(KEY_STOCK_ALPHA, v).apply()
    fun setShadowEnabled(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(KEY_SHADOW_ENABLED, v).apply()
    fun setShadowColor(ctx: Context, v: Int)       = sp(ctx).edit().putInt(KEY_SHADOW_COLOR, v).apply()
}
