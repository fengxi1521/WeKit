package com.xiao.feng.features.items.contacts

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.xiao.feng.R
import com.xiao.feng.featurepoints.abc.IResolveDex
import com.xiao.feng.featurepoints.dsl.dexConstructor
import com.xiao.feng.featurepoints.dsl.dexMethod
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.data.KvStore
import com.xiao.feng.ui.content.AlertDialogContent
import com.xiao.feng.ui.content.TextButton
import com.xiao.feng.ui.content.m3.BaseItemContainer
import com.xiao.feng.ui.content.m3.IntNumberPickerWidget
import com.xiao.feng.ui.content.m3.SegmentedColumn
import com.xiao.feng.ui.utils.showComposeDialog
import com.xiao.feng.utils.HookParam
import kotlin.math.roundToInt

object RoundAvatars : ClickableFeature(), IResolveDex {

    override val technicalId = "圆角头像"
    override val nameRes = R.string.feature_round_avatars_name
    override val categoryIds = listOf(FeatureCategoryIds.CONTACTS_GROUPS, FeatureCategoryIds.BEAUTIFY)
    override val descriptionRes = R.string.feature_round_avatars_description

    private const val KEY_ROUND_AVATAR = "round_avatar_radius_factor"

    private val ctorAvatarCreate by dexConstructor()
    private val methodAvatarModify by dexMethod()

    private val radiusFactor: Float
        get() = KvStore.getFloatOrDef(KEY_ROUND_AVATAR, 0.5f).coerceIn(0.1f, 0.5f)

    /** 用户在这里设置的自定义弧度; 功能未开启时返回 null (调用方继续用宿主给的弧度)。 */
    fun configuredRadiusFactor(): Float? = if (isEnabled) radiusFactor else null

    override fun onEnable() {
        CustomLocalFriendAvatars.methodConversationAvatar.hookBefore {
            setFloatArg(2, radiusFactor)
        }

        ctorAvatarCreate.hookBefore {
            setFloatArg(2, radiusFactor)
        }

        if (!methodAvatarModify.isPlaceholder) {
            methodAvatarModify.hookBefore {
                setFloatArg(3, radiusFactor)
            }
        }

        notifyCustomContactAvatarChanged()
    }

    override fun onDisable() {
        notifyCustomContactAvatarChanged()
    }


    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var percent by remember { mutableIntStateOf((radiusFactor * 100).roundToInt()) }

            AlertDialogContent(
                title = { Text(stringResource(R.string.feature_round_avatars_name)) },
                text = {
                    SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                        item {
                            BaseItemContainer {
                                IntNumberPickerWidget(
                                    title = stringResource(R.string.contacts_round_avatar_radius),
                                    value = percent,
                                    startInt = 10,
                                    endInt = 50,
                                    stepSize = 1,
                                    valueSuffix = "%",
                                    onValueChange = {
                                        percent = it
                                        KvStore.putFloat(KEY_ROUND_AVATAR, it / 100f)
                                        notifyCustomContactAvatarChanged()
                                    },
                                )
                            }
                        }
                    }
                },
                dismissButton = {
                    TextButton(onDismiss) { Text(stringResource(R.string.dialog_close)) }
                },
            )
        }
    }

    private fun HookParam.setFloatArg(index: Int, value: Float) {
        if (index in args.indices) args[index] = value
    }

    private fun notifyCustomContactAvatarChanged() {
        runCatching {
            if (CustomLocalFriendAvatars.isActive) {
                CustomLocalFriendAvatars.onRoundAvatarConfigChanged()
            }
        }
    }
}
