package io.legado.app.help.config

import io.legado.app.constant.PreferKey

/**
 * 全局「默认生图模型」。
 *
 * 文字模型通过 function calling 调用 generate_image 工具时，若未显式传 modelId，
 * 工具会读这里的默认模型，而不是盲选第一个。这样用户能明确指定用哪个生图模型。
 */
object AiImageModelSettings {

    fun defaultImageModelId(): String? =
        AppConfigStore.getString(PreferKey.aiDefaultImageModelId)?.takeIf { it.isNotBlank() }

    fun setDefaultImageModelId(id: String?) {
        AppConfigStore.putString(PreferKey.aiDefaultImageModelId, id?.takeIf { it.isNotBlank() })
    }
}
