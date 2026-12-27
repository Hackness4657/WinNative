package com.winlator.cmod.runtime.display

import android.content.Context
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.preference.PreferenceManager
import com.winlator.cmod.runtime.input.ime.ChineseDeliveryMode
import com.winlator.cmod.runtime.input.ime.GameControlKey
import com.winlator.cmod.runtime.input.ime.ZhuyinInputBarOverlay
import com.winlator.cmod.shared.theme.WinNativeTheme

object ZhuyinOverlayHost {
    interface Callback {
        fun onSendText(text: String, deliveryMode: ChineseDeliveryMode, pressEnter: Boolean)
        fun onGameControlKey(key: GameControlKey)
        fun onDismiss()
    }

    @JvmStatic
    fun attach(
        view: ComposeView,
        context: Context,
        callback: Callback,
    ) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val initialDelivery =
            ChineseDeliveryMode.fromPref(prefs.getString(ChineseDeliveryMode.PREF_KEY, null))
        val initialSendEnter = prefs.getBoolean(ChineseDeliveryMode.PREF_SEND_ENTER, false)
        val initialBuiltin = prefs.getBoolean(ChineseDeliveryMode.PREF_BUILTIN_ZHUYIN, false)

        view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        view.setContent {
            WinNativeTheme(
                colorScheme =
                    darkColorScheme(
                        primary = Color(0xFF1A9FFF),
                        background = Color(0xFF18181D),
                        surface = Color(0xFF1C1C2A),
                    ),
            ) {
                ZhuyinInputBarOverlay(
                    initialDeliveryMode = initialDelivery,
                    initialSendEnter = initialSendEnter,
                    initialBuiltinZhuyin = initialBuiltin,
                    onDeliveryModeChanged = { mode ->
                        prefs.edit().putString(ChineseDeliveryMode.PREF_KEY, mode.prefValue).apply()
                    },
                    onSendEnterChanged = { enabled ->
                        prefs.edit().putBoolean(ChineseDeliveryMode.PREF_SEND_ENTER, enabled).apply()
                    },
                    onBuiltinZhuyinChanged = { enabled ->
                        prefs.edit().putBoolean(ChineseDeliveryMode.PREF_BUILTIN_ZHUYIN, enabled).apply()
                    },
                    onSendText = { text, mode, pressEnter ->
                        callback.onSendText(text, mode, pressEnter)
                    },
                    onGameControlKey = { key -> callback.onGameControlKey(key) },
                    onDismiss = { callback.onDismiss() },
                )
            }
        }
    }
}
