package io.github.tinmachine.eidolon

import com.meta.spatial.runtime.PanelConfigOptions
import com.meta.spatial.runtime.AlphaMode
import com.meta.spatial.runtime.BlendFactor
import com.meta.spatial.runtime.LayerAlphaBlend
import com.meta.spatial.runtime.LayerConfig
import com.meta.spatial.runtime.PanelShapeLayerBlendType
import com.meta.spatial.toolkit.PanelStyleOptions

internal fun PanelConfigOptions.enableClientAlpha() {
    alphaMode = AlphaMode.PREMULTIPLIED
    enableTransparent = true
    forceSceneTexture = true
    layerConfig = LayerConfig(alphaBlend = LayerAlphaBlend(
        BlendFactor.ONE, BlendFactor.ONE_MINUS_SOURCE_ALPHA,
        BlendFactor.ONE, BlendFactor.ONE_MINUS_SOURCE_ALPHA,
    ))
    layerBlendType = PanelShapeLayerBlendType.ALPHA_BLEND
}

internal object ClientAlphaPanelStyle : PanelStyleOptions() {
    override fun applyTo(options: PanelConfigOptions) {
        super.applyTo(options)
        options.enableClientAlpha()
    }
}
