package ai.opencode.feature.composer.modelpicker

import ai.opencode.feature.composer.R
import ai.opencode.server.model.OpenCodeModel
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp

internal object ModelMark {
    private val families = mapOf(
        "deepseek" to R.drawable.model_deepseek,
        "muse-ember" to R.drawable.model_ember,
        "subq-savant" to R.drawable.model_savant,
        "big-pickle" to R.drawable.model_pickle,
        "flint" to R.drawable.model_flint,
        "tidepool" to R.drawable.model_tidepool,
        "hy4" to R.drawable.model_hy4,
        "iceman" to R.drawable.model_iceman,
        "nemotron" to R.drawable.model_nemotron,
        "mimo" to R.drawable.model_mimo,
        "gpt" to R.drawable.model_openai,
        "codex" to R.drawable.model_openai,
        "claude" to R.drawable.model_claude,
        "gemini" to R.drawable.model_gemini,
        "qwen" to R.drawable.model_qwen,
        "glm" to R.drawable.model_glm,
    )
    private val providers = mapOf(
        "deepseek" to R.drawable.model_deepseek,
        "openai" to R.drawable.model_openai,
        "anthropic" to R.drawable.model_claude,
        "google" to R.drawable.model_gemini,
        "google-vertex" to R.drawable.model_gemini,
        "alibaba" to R.drawable.model_qwen,
        "zai" to R.drawable.model_glm,
        "zhipuai" to R.drawable.model_glm,
        "nvidia" to R.drawable.model_nemotron,
        "xiaomi" to R.drawable.model_mimo,
        "opencode" to R.drawable.model_zen,
        "opencode-go" to R.drawable.model_zen,
    )

    fun drawable(provider: String, canonical: String?, key: String?, apiID: String?): Int? {
        for (id in listOfNotNull(key, apiID)) {
            val family = id.substringAfterLast('/').lowercase()
            val match = families.entries.firstOrNull { (prefix, _) ->
                family == prefix || family.startsWith("$prefix-") || family.startsWith("$prefix.")
            }
            if (match != null) return match.value
        }
        return listOfNotNull(canonical, provider, provider.removePrefix("console-"))
            .firstNotNullOfOrNull { providers[it.lowercase()] }
    }
}

@Composable
internal fun OnePickerModelMark(
    model: OpenCodeModel?,
    provider: String,
    size: Dp,
    tint: Color,
    modelKey: String? = model?.key,
) {
    val drawable = remember(provider, model, modelKey) {
        ModelMark.drawable(provider, model?.canonicalProviderID, modelKey, model?.modelID)
    }
    if (drawable != null) {
        Image(painterResource(drawable), contentDescription = null, modifier = Modifier.size(size))
    } else {
        OnePickerProviderMark(provider, canonical = model?.canonicalProviderID, size = size, tint = tint)
    }
}
