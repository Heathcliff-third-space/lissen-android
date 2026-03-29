package org.grakovne.lissen.lib.domain

import androidx.annotation.Keep
import com.squareup.moshi.JsonClass
import java.io.Serializable

@Keep
@JsonClass(generateAdapter = true)
data class SkipTimeConfig(
    val skipIntroSeconds: Int = 0,     // 跳过开头秒数
    val skipOutroSeconds: Int = 0      // 跳过结尾秒数
) : Serializable {
    companion object {
        val Default = SkipTimeConfig(0, 0)
    }
}