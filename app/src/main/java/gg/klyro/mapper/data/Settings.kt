package gg.klyro.mapper.data

import android.content.Context

/** 激活方式：直连 Root（默认主方式）或无线调试 ADB（备选）。 */
enum class ActivationMethod { Root, WirelessDebugging }

/** 应用通用设置。 */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("main", Context.MODE_PRIVATE)

    var activationMethod: ActivationMethod
        get() = ActivationMethod.entries.getOrElse(prefs.getInt(KEY_ACTIVATION, 0)) { ActivationMethod.Root }
        set(value) = prefs.edit().putInt(KEY_ACTIVATION, value.ordinal).apply()

    private companion object {
        const val KEY_ACTIVATION = "activation_method"
    }
}
