package gg.klyro.mapper.ui

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * 应用语言管理：默认简体中文（zh-CN），也支持切换为 English / Português。
 */
object Lang {
    const val ZH = "zh-CN"
    const val EN = "en"
    const val PT = "pt-BR"
    private const val KEY = "language"

    /** 当前已生效语言代码（供 [tr] 读取）。 */
    @Volatile var code: String = ZH
        private set

    val isZh: Boolean get() = code == ZH
    val isPt: Boolean get() = code == PT

    fun current(context: Context): String =
        context.getSharedPreferences("main", Context.MODE_PRIVATE).getString(KEY, ZH) ?: ZH

    fun init(context: Context) {
        code = current(context)
    }

    fun set(context: Context, langCode: String) {
        code = langCode
        context.getSharedPreferences("main", Context.MODE_PRIVATE).edit().putString(KEY, langCode).apply()
    }

    /** 按所选语言包装 Context（在 attachBaseContext 中使用）。 */
    fun wrap(base: Context): Context {
        val selected = current(base)
        code = selected
        val locale = when (selected) {
            PT -> Locale.forLanguageTag("pt-BR")
            EN -> Locale.ENGLISH
            else -> Locale.SIMPLIFIED_CHINESE
        }
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }
}

/** 代码内联多语言文案：支持简体中文（默认）、英文与巴西葡萄牙语。 */
fun tr(en: String, pt: String, zh: String = en): String = when (Lang.code) {
    Lang.ZH -> zh
    Lang.PT -> pt
    else -> en
}
