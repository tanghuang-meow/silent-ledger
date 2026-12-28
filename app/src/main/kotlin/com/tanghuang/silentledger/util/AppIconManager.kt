package com.tanghuang.silentledger.util

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.DrawableRes
import com.tanghuang.silentledger.R

enum class AppIconOption(
    val labelZh: String,
    val subtitleZh: String,
    val aliasClassName: String,
    @param:DrawableRes val previewRes: Int,
) {
    HAPPY(
        labelZh = "歪头元气",
        subtitleZh = "默认",
        aliasClassName = "com.tanghuang.silentledger.MainActivityAliasHappy",
        previewRes = R.drawable.icon_preview_happy,
    ),
    SMILE(
        labelZh = "温柔微笑",
        subtitleZh = "近景",
        aliasClassName = "com.tanghuang.silentledger.MainActivityAliasSmile",
        previewRes = R.drawable.icon_preview_smile,
    ),
    POUT(
        labelZh = "委屈鼓嘴",
        subtitleZh = "超支警示",
        aliasClassName = "com.tanghuang.silentledger.MainActivityAliasPout",
        previewRes = R.drawable.icon_preview_pout,
    ),
}

object AppIconManager {

    fun currentIcon(context: Context): AppIconOption {
        val pm = context.packageManager
        return AppIconOption.entries.firstOrNull { option ->
            pm.getComponentEnabledSetting(ComponentName(context, option.aliasClassName)) ==
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } ?: AppIconOption.HAPPY
    }

    fun switchIcon(context: Context, target: AppIconOption) {
        val pm = context.packageManager
        // Enable target alias FIRST so the app is never left without a launcher entry
        pm.setComponentEnabledSetting(
            ComponentName(context, target.aliasClassName),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP,
        )
        AppIconOption.entries
            .filter { it != target }
            .forEach { other ->
                pm.setComponentEnabledSetting(
                    ComponentName(context, other.aliasClassName),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }
    }
}
