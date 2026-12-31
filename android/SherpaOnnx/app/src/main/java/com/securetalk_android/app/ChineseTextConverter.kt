package com.securetalk_android.app

import android.os.Build
import java.lang.reflect.Method

/**
 * Uses Android's built-in ICU transliterator to normalize Chinese UI output to
 * Traditional Chinese. ICU transliteration is available from Android N; older
 * devices use a small built-in fallback table for common app/ASR characters.
 */
object ChineseTextConverter {
    private val transliterator: Any? by lazy { createTransliterator() }
    private val conversionMethod: Method? by lazy {
        transliterator?.javaClass?.methods?.firstOrNull { method ->
            method.name in setOf("transliterate", "transform") &&
                    method.parameterTypes.contentEquals(arrayOf(String::class.java))
        }
    }
    private val fallbackMap: Map<Char, Char> by lazy { createFallbackMap() }

    fun toTraditional(text: String): String {
        if (text.isBlank()) return text
        val converter = transliterator
        val method = conversionMethod
        if (converter != null && method != null) {
            val converted = runCatching { method.invoke(converter, text) as? String }.getOrNull()
            if (converted != null) return converted
        }
        return text.map { fallbackMap[it] ?: it }.joinToString("")
    }

    private fun createTransliterator(): Any? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
        val transliteratorClass = runCatching { Class.forName("android.icu.text.Transliterator") }.getOrNull()
            ?: return null
        val getInstance = transliteratorClass.methods.firstOrNull {
            it.name == "getInstance" && it.parameterTypes.contentEquals(arrayOf(String::class.java))
        } ?: return null

        return listOf("Simplified-Traditional", "Hans-Hant", "Any-Hant")
            .firstNotNullOfOrNull { id -> runCatching { getInstance.invoke(null, id) }.getOrNull() }
    }

    private fun createFallbackMap(): Map<Char, Char> {
        return mapOf(
            '语' to '語', '话' to '話', '说' to '說', '听' to '聽', '转' to '轉', '译' to '譯',
            '线' to '線', '离' to '離', '实' to '實', '时' to '時', '频' to '頻', '选' to '選',
            '择' to '擇', '开' to '開', '处' to '處', '错' to '錯', '误' to '誤', '无' to '無',
            '录' to '錄', '麦' to '麥', '权' to '權', '务' to '務', '备' to '備', '隐' to '隱',
            '私' to '私', '准' to '準', '总' to '總', '结' to '結', '复' to '複', '对' to '對',
            '双' to '雙', '单' to '單', '个' to '個', '数' to '數', '后' to '後', '显' to '顯',
            '这' to '這', '里' to '裡', '载' to '載', '发' to '發', '产' to '產', '识' to '識',
            '别' to '別', '为' to '為', '从' to '從', '与' to '與', '汉' to '漢', '广' to '廣',
            '国' to '國', '体' to '體', '间' to '間', '长' to '長', '门' to '門', '问' to '問',
            '题' to '題', '进' to '進', '过' to '過', '还' to '還', '种' to '種', '当' to '當',
            '让' to '讓', '会' to '會', '应' to '應', '请' to '請', '点' to '點', '击' to '擊',
            '机' to '機', '标' to '標', '记' to '記', '导' to '導', '云' to '雲', '办' to '辦',
            '览' to '覽', '页' to '頁', '块' to '塊', '户' to '戶', '远' to '遠', '边' to '邊',
            '达' to '達', '类' to '類', '条' to '條', '压' to '壓', '师' to '師', '历' to '歷',
            '库' to '庫', '网' to '網', '众' to '眾', '万' to '萬',
        )
    }
}

