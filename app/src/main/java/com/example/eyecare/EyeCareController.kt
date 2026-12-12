package com.example.eyecare

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings

/**
 * 控制系统级护眼模式（Night Display / 护眼模式）。
 *
 * 原理：直接读写 Settings.Secure 里的系统护眼键，由系统在显示合成前做颜色矩阵变换，
 * 属于真正的硬件级蓝光过滤。需要 WRITE_SECURE_SETTINGS 权限（adb 授予，无需 root）。
 *
 * 各厂商对键名和色温取值做了魔改，本类：
 *   1. 内置候选表自动探测（AOSP/华为/小米/OPPO/vivo）；
 *   2. 支持高级设置里手动覆盖键名与色温范围；
 *   3. UI 层统一用 0~100 的"暖度"，内部做归一化映射。
 */
object EyeCareController {

    /** 一个厂商的护眼键配置 */
    data class Profile(
        val name: String,
        /** 开关键名候选，按优先级排序 */
        val activatedKeys: List<String>,
        /** 色温键名候选，按优先级排序 */
        val temperatureKeys: List<String>,
        /** 色温"最暖"对应的原始值 */
        val tempMin: Int,
        /** 色温"最冷/默认"对应的原始值 */
        val tempMax: Int,
    )

    /** 探测结果：实际命中的键 + 所用 profile */
    data class Resolved(
        val profile: Profile,
        val activatedKey: String,
        val temperatureKey: String,
    ) {
        val displayName: String get() = profile.name
    }

    /** 已知厂商候选表，顺序即探测优先级 */
    private val KNOWN_PROFILES = listOf(
        Profile(
            name = "AOSP / Pixel（原生安卓）",
            activatedKeys = listOf("night_display_activated"),
            temperatureKeys = listOf("night_display_color_temperature"),
            tempMin = 2600,
            tempMax = 6500,
        ),
        Profile(
            name = "华为 / 鸿蒙 EMUI",
            activatedKeys = listOf(
                "hw_night_mode",
                "hw_eye_care_mode",
                "hw_eyecare",
                "huawei_eye_care",
            ),
            temperatureKeys = listOf(
                "hw_night_color_temperature",
                "hw_color_temperature",
                "hw_eye_care_temperature",
            ),
            tempMin = 0,
            tempMax = 100,
        ),
        Profile(
            name = "小米 MIUI / 澎湃 HyperOS",
            activatedKeys = listOf(
                "night_mode",
                "screen_night_mode",
                "miui_night_mode",
            ),
            temperatureKeys = listOf(
                "screen_night_temperature",
                "night_temperature",
                "miui_night_temperature",
            ),
            tempMin = 0,
            tempMax = 100,
        ),
        Profile(
            name = "OPPO ColorOS / 一加",
            activatedKeys = listOf(
                "oppo_night_mode",
                "night_display_activated",
            ),
            temperatureKeys = listOf(
                "oppo_night_temperature",
                "night_display_color_temperature",
            ),
            tempMin = 0,
            tempMax = 100,
        ),
        Profile(
            name = "vivo OriginOS / iQOO",
            activatedKeys = listOf(
                "vivo_night_mode",
                "night_display_activated",
            ),
            temperatureKeys = listOf(
                "vivo_night_temperature",
                "night_display_color_temperature",
            ),
            tempMin = 0,
            tempMax = 100,
        ),
    )

    // ---------------- 探测 ----------------

    /** 自动探测：依次尝试各 profile 的候选键，返回第一个能读到有效值的 */
    fun detect(context: Context): Resolved? {
        val cr = context.contentResolver
        for (profile in KNOWN_PROFILES) {
            val actKey = profile.activatedKeys.firstOrNull { k ->
                Settings.Secure.getString(cr, k) != null
            } ?: continue
            val tempKey = profile.temperatureKeys.firstOrNull { k ->
                Settings.Secure.getString(cr, k) != null
            } ?: continue
            return Resolved(profile, actKey, tempKey)
        }
        return null
    }

    /** 优先用手动覆盖，其次自动探测 */
    fun resolve(context: Context): Resolved? = manualResolved(context) ?: detect(context)

    // ---------------- 读写 ----------------

    fun isActivated(context: Context, r: Resolved): Boolean {
        val v = Settings.Secure.getString(context.contentResolver, r.activatedKey)
        return v == "1" || v.equals("true", ignoreCase = true)
    }

    fun setActivated(context: Context, r: Resolved, on: Boolean) {
        Settings.Secure.putString(
            context.contentResolver, r.activatedKey, if (on) "1" else "0"
        )
    }

    /** 读取色温，归一化到 0~100 的暖度（0=最冷，100=最暖） */
    fun getWarmth(context: Context, r: Resolved): Int {
        val raw = Settings.Secure.getString(context.contentResolver, r.temperatureKey)
            ?.toIntOrNull() ?: return 0
        return rawToWarmth(raw, r.profile)
    }

    /** 设置暖度 0~100，写入厂商原始色温值 */
    fun setWarmth(context: Context, r: Resolved, warmth: Int) {
        val raw = warmthToRaw(warmth.coerceIn(0, 100), r.profile)
        Settings.Secure.putInt(context.contentResolver, r.temperatureKey, raw)
    }

    fun getRawTemperature(context: Context, r: Resolved): String {
        return Settings.Secure.getString(context.contentResolver, r.temperatureKey) ?: "—"
    }

    // ---------------- 归一化映射 ----------------
    // 约定：tempMin = 最暖对应的值，tempMax = 最冷对应的值。
    // 若某厂商是"值越大越暖"，用户在高级设置里把 min 填大、max 填小即可，公式同样成立。
    // warmth 0 -> 最冷(max)；warmth 100 -> 最暖(min)。

    private fun rawToWarmth(raw: Int, p: Profile): Int {
        val span = (p.tempMax - p.tempMin).toFloat()
        if (span == 0f) return 50
        val ratio = (raw - p.tempMin).toFloat() / span  // 0=最暖, 1=最冷
        return ((1f - ratio) * 100f).toInt().coerceIn(0, 100)
    }

    private fun warmthToRaw(warmth: Int, p: Profile): Int {
        val ratio = warmth / 100f  // 1 = 最暖
        val raw = p.tempMax - ratio * (p.tempMax - p.tempMin)
        return raw.toInt().coerceIn(
            minOf(p.tempMin, p.tempMax),
            maxOf(p.tempMin, p.tempMax)
        )
    }

    // ---------------- 手动覆盖 ----------------

    private const val PREFS = "eyecare_manual"
    private const val KEY_ACT = "manual_act"
    private const val KEY_TEMP = "manual_temp"
    private const val KEY_MIN = "manual_min"
    private const val KEY_MAX = "manual_max"

    fun manualResolved(context: Context): Resolved? {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val act = sp.getString(KEY_ACT, null)?.takeIf { it.isNotBlank() } ?: return null
        val temp = sp.getString(KEY_TEMP, null)?.takeIf { it.isNotBlank() } ?: return null
        val min = sp.getInt(KEY_MIN, 0)
        val max = sp.getInt(KEY_MAX, 100)
        val p = Profile("手动配置", listOf(act), listOf(temp), min, max)
        return Resolved(p, act, temp)
    }

    fun saveManual(context: Context, act: String, temp: String, min: Int, max: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ACT, act)
            .putString(KEY_TEMP, temp)
            .putInt(KEY_MIN, min)
            .putInt(KEY_MAX, max)
            .apply()
    }

    fun clearManual(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    // ---------------- 权限 ----------------

    fun hasSecurePermission(context: Context): Boolean {
        return context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
                PackageManager.PERMISSION_GRANTED
    }
}
