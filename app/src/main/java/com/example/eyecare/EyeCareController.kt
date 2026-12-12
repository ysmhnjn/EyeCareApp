package com.example.eyecare

import android.Manifest
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log

/**
 * 控制系统级护眼模式（Night Display / 护眼模式）。
 *
 * 原理：直接读写系统设置表（Settings.System / Settings.Secure）里的护眼键，
 * 系统里的 EyeProtectionController 监听这些键变化后会调用显示引擎做颜色矩阵变换，
 * 属于真正的硬件级蓝光过滤。需要 WRITE_SECURE_SETTINGS 权限（adb 授予，无需 root）。
 *
 * 各厂商对键名、取值和所在设置表都做了魔改，本类：
 *   1. 内置候选表自动探测（AOSP/华为/小米/OPPO/vivo）；
 *   2. 支持高级设置里手动覆盖键名与色温范围；
 *   3. UI 层统一用 0~100 的"暖度"，内部做归一化映射。
 */
object EyeCareController {

    private const val TAG = "EyeCareDiag"

    /** 键所在的设置表 */
    enum class Store {
        /** Settings.Secure，AOSP 原生夜间显示用这个 */
        SECURE,
        /** Settings.System，华为鸿蒙护眼用这个 */
        SYSTEM,
    }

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
        /** 键所在的设置表 */
        val store: Store = Store.SECURE,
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
            // 实测（Mate 20 / 鸿蒙4 / HMA-AL00）：护眼键全在 Settings.System
            // eyes_protection_mode 是总开关；user_set_warm 是暖度，6=最冷，26=最暖
            activatedKeys = listOf("eyes_protection_mode"),
            temperatureKeys = listOf("user_set_warm"),
            tempMin = 26,
            tempMax = 6,
            store = Store.SYSTEM,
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

    /**
     * 自动探测：以「色温键」作为识别锚点，返回第一个命中的 profile。
     *
     * 注意不能要求开关键必须存在：鸿蒙在护眼关闭时会把 eyes_protection_mode 这个键
     * 直接从系统表里删掉（不是置 0），但 user_set_warm 会一直保留。所以这里只用
     * 色温键做识别，开关键缺失时取候选表里的第一个，写入时会被系统重新创建。
     */
    fun detect(context: Context): Resolved? {
        val cr = context.contentResolver
        for (profile in KNOWN_PROFILES) {
            val tempKey = profile.temperatureKeys.firstOrNull { k ->
                readString(cr, profile.store, k) != null
            } ?: continue
            val actKey = profile.activatedKeys.firstOrNull { k ->
                readString(cr, profile.store, k) != null
            } ?: profile.activatedKeys.first()
            return Resolved(profile, actKey, tempKey)
        }
        return null
    }

    /** 优先用手动覆盖，其次自动探测 */
    fun resolve(context: Context): Resolved? = manualResolved(context) ?: detect(context)

    // ---------------- 设置表读写 ----------------

    private fun readString(cr: ContentResolver, store: Store, key: String): String? = when (store) {
        Store.SECURE -> Settings.Secure.getString(cr, key)
        Store.SYSTEM -> Settings.System.getString(cr, key)
    }

    /**
     * 写 Settings.System。
     *
     * 鸿蒙对部分系统键（如 user_set_warm）做了键级限制：普通 App 调 putInt 会被
     * SettingsProvider 抛 IllegalArgumentException，但系统设置和 shell 可以写。
     * 这里依次尝试三条不同代码路径，返回成功的那条（失败则返回 null）：
     *   1. Settings.System.putInt —— 走 SettingsProvider.call()
     *   2. ContentResolver.insert —— 走 SettingsProvider.insert()
     *   3. ContentResolver.update —— 走 SettingsProvider.update()
     */
    private fun writeSystemMulti(cr: ContentResolver, key: String, value: Int): String? {
        try {
            if (Settings.System.putInt(cr, key, value)) return "putInt"
        } catch (e: Exception) {
            Log.d(TAG, "putInt($key) 失败: ${e.message}")
        }

        try {
            val cv = ContentValues().apply {
                put(Settings.NameValueTable.NAME, key)
                put(Settings.NameValueTable.VALUE, value.toString())
            }
            if (cr.insert(Settings.System.CONTENT_URI, cv) != null) return "insert"
        } catch (e: Exception) {
            Log.d(TAG, "insert($key) 失败: ${e.message}")
        }

        try {
            val cv = ContentValues().apply {
                put(Settings.NameValueTable.VALUE, value.toString())
            }
            if (cr.update(Settings.System.CONTENT_URI, cv, "name=?", arrayOf(key)) > 0) return "update"
        } catch (e: Exception) {
            Log.d(TAG, "update($key) 失败: ${e.message}")
        }
        return null
    }

    private fun writeInt(cr: ContentResolver, store: Store, key: String, value: Int): Boolean =
        when (store) {
            Store.SECURE -> Settings.Secure.putInt(cr, key, value)
            Store.SYSTEM -> {
                val via = writeSystemMulti(cr, key, value)
                Log.d(TAG, "写 system.$key=$value via=$via")
                via != null
            }
        }

    // ---------------- 读写 ----------------

    fun isActivated(context: Context, r: Resolved): Boolean {
        val v = readString(context.contentResolver, r.profile.store, r.activatedKey)
        return v == "1" || v.equals("true", ignoreCase = true)
    }

    fun setActivated(context: Context, r: Resolved, on: Boolean) {
        writeInt(context.contentResolver, r.profile.store, r.activatedKey, if (on) 1 else 0)
    }

    /** 读取色温，归一化到 0~100 的暖度（0=最冷，100=最暖） */
    fun getWarmth(context: Context, r: Resolved): Int {
        val raw = readString(context.contentResolver, r.profile.store, r.temperatureKey)
            ?.toIntOrNull() ?: return 0
        return rawToWarmth(raw, r.profile)
    }

    /** 设置暖度 0~100，写入厂商原始色温值；返回 false 表示系统拒绝写入 */
    fun setWarmth(context: Context, r: Resolved, warmth: Int): Boolean {
        val raw = warmthToRaw(warmth.coerceIn(0, 100), r.profile)
        return writeInt(context.contentResolver, r.profile.store, r.temperatureKey, raw)
    }

    fun getRawTemperature(context: Context, r: Resolved): String {
        return readString(context.contentResolver, r.profile.store, r.temperatureKey) ?: "—"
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
        // 手动配置不指定设置表，按开关键实际所在的表自动判定
        val store = if (Settings.System.getString(context.contentResolver, act) != null) {
            Store.SYSTEM
        } else {
            Store.SECURE
        }
        val p = Profile("手动配置", listOf(act), listOf(temp), min, max, store)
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
