package io.legado.features.media3

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.exoplayer.ExoPlayer

@OptIn(UnstableApi::class)
object VideoEnhanceHelper {

    enum class EnhanceMode(val id: Int, val title: String) {
        NONE(0, "关闭 (原画)"),
        AMD_CAS(1, "AMD CAS 纹理锐化 (影视加清)"),
        ANIME_4K(2, "Anime4K 线条重构 (动漫专刷)"),
        SHADOW_BOOST(3, "暗光提亮 (夜景细节修复)"),
        SMART_COMBO(4, "全能极清 (CAS 锐化 + 暗部提亮)"),
        LANCZOS_3(5, "Lanczos-3 平滑重采样 (抗锯齿)"),
        AMD_RCAS(6, "AMD RCAS 锐化（抑制噪点放大）");

        companion object {
            fun fromId(id: Int): EnhanceMode = entries.find { it.id == id } ?: NONE
        }
    }

    /** 为 ExoPlayer 挂载优化的画质增强管线。所有自定义效果保持输入帧尺寸。 */
    fun applyEnhanceMode(player: ExoPlayer, mode: EnhanceMode) {
        if (mode == EnhanceMode.NONE) return
        val effects: List<GlEffect> = when (mode) {
            EnhanceMode.NONE -> error("原画模式不应创建画面效果")
            EnhanceMode.AMD_CAS -> listOf(CasGlEffect(sharpness = 0.42f))
            EnhanceMode.ANIME_4K -> listOf(Anime4kGlEffect(strength = 1.1f))
            EnhanceMode.SHADOW_BOOST -> listOf(ShadowLiftGlEffect(gamma = 1.28f))
            EnhanceMode.SMART_COMBO -> listOf(
                CasGlEffect(sharpness = 0.36f),
                ShadowLiftGlEffect(gamma = 1.2f),
            )
            EnhanceMode.LANCZOS_3 -> listOf(Lanczos3GlEffect())
            EnhanceMode.AMD_RCAS -> listOf(
                FidelityFxSharpenEffect(FidelityFxSharpenEffect.Algorithm.RCAS, 0.42f)
            )
        }
        player.setVideoEffects(effects)
    }

    /** AMD FidelityFX CAS sharpen-only GLES 移植，输入和输出尺寸一致。 */
    class CasGlEffect(private val sharpness: Float = 0.65f) : GlEffect {
        init { require(sharpness.isFinite() && sharpness in 0f..1f) }

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            FidelityFxSharpenEffect(FidelityFxSharpenEffect.Algorithm.CAS, sharpness)
                .toGlShaderProgram(context, useHdr)
    }

    /** 轻量动漫线条增强：边缘方向锐化，平坦区域抑制噪点和光晕。 */
    class Anime4kGlEffect(private val strength: Float = 1.1f) : GlEffect {
        init { require(strength.isFinite() && strength in 0f..2f) }

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            Anime4kShaderProgram(useHdr, strength)
    }

    private class Anime4kShaderProgram(
        private val useHdr: Boolean,
        private val strength: Float,
    ) : BaseGlShaderProgram(useHdr, 1) {
        private var glProgram: GlProgram? = null

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            require(inputWidth > 0 && inputHeight > 0)
            glProgram = glProgram ?: GlProgram(VERTEX_SHADER, ANIME4K_FRAGMENT_SHADER)
            glProgram!!.use()
            glProgram!!.setFloatsUniform("uTexSize", floatArrayOf(inputWidth.toFloat(), inputHeight.toFloat()))
            glProgram!!.setFloatUniform("uStrength", strength)
            glProgram!!.setFloatUniform("uUseHdr", if (useHdr) 1f else 0f)
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            val program = checkNotNull(glProgram)
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setBufferAttribute(
                "aFramePosition", GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
            )
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        }

        override fun release() {
            try { super.release() } finally {
                try { glProgram?.delete() } finally { glProgram = null }
            }
        }

        companion object {
            private const val ANIME4K_FRAGMENT_SHADER = """
                precision highp float;
                uniform sampler2D uTexSampler;
                uniform vec2 uTexSize;
                uniform float uStrength;
                uniform float uUseHdr;
                varying vec2 vTexCoords;

                float luma(vec3 color) {
                    return dot(color, vec3(0.2126, 0.7152, 0.0722));
                }

                vec3 samplePixel(vec2 offset) {
                    vec2 texel = 1.0 / uTexSize;
                    vec2 uv = clamp(vTexCoords + offset * texel, texel * 0.5, 1.0 - texel * 0.5);
                    return texture2D(uTexSampler, uv).rgb;
                }

                void main() {
                    vec4 source = texture2D(uTexSampler, vTexCoords);
                    if (uUseHdr > 0.5) { gl_FragColor = source; return; }
                    vec3 center = source.rgb;
                    vec3 top = samplePixel(vec2(0.0, -1.0));
                    vec3 bottom = samplePixel(vec2(0.0, 1.0));
                    vec3 left = samplePixel(vec2(-1.0, 0.0));
                    vec3 right = samplePixel(vec2(1.0, 0.0));
                    vec3 topLeft = samplePixel(vec2(-1.0, -1.0));
                    vec3 topRight = samplePixel(vec2(1.0, -1.0));
                    vec3 bottomLeft = samplePixel(vec2(-1.0, 1.0));
                    vec3 bottomRight = samplePixel(vec2(1.0, 1.0));

                    vec3 average = (top + bottom + left + right + topLeft + topRight + bottomLeft + bottomRight) * 0.125;
                    vec3 minColor = min(center, min(min(min(top, bottom), min(left, right)),
                        min(min(topLeft, topRight), min(bottomLeft, bottomRight))));
                    vec3 maxColor = max(center, max(max(max(top, bottom), max(left, right)),
                        max(max(topLeft, topRight), max(bottomLeft, bottomRight))));

                    float horizontal = abs(luma(right) - luma(left));
                    float vertical = abs(luma(bottom) - luma(top));
                    float diagonal = abs(luma(topRight) + luma(bottomLeft) - luma(topLeft) - luma(bottomRight)) * 0.5;
                    float edge = smoothstep(0.012, 0.12, max(max(horizontal, vertical), diagonal));
                    float variance = length(center - average);
                    float noiseGuard = 1.0 - smoothstep(0.02, 0.12, variance);
                    float edgeWeight = edge * (1.0 - noiseGuard * 0.55);

                    // Laplacian detail is less prone to bright halos than a raw directional boost.
                    vec3 detail = center - average;
                    vec3 enhanced = center + detail * (uStrength * edgeWeight);
                    enhanced = clamp(enhanced, minColor, maxColor);
                    gl_FragColor = vec4(mix(center, enhanced, edgeWeight), source.a);
                }
            """
        }
    }

    /** 暗部提亮：以亮度为目标重建 RGB，尽量保持原始色相和饱和度。 */
    class ShadowLiftGlEffect(private val gamma: Float = 1.28f) : GlEffect {
        init { require(gamma.isFinite() && gamma in 1f..2.5f) }

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            ShadowLiftShaderProgram(useHdr, gamma)
    }

    private class ShadowLiftShaderProgram(
        private val useHdr: Boolean,
        private val gamma: Float,
    ) : BaseGlShaderProgram(useHdr, 1) {
        private var glProgram: GlProgram? = null

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            require(inputWidth > 0 && inputHeight > 0)
            glProgram = glProgram ?: GlProgram(VERTEX_SHADER, SHADOW_LIFT_FRAGMENT_SHADER)
            glProgram!!.use()
            glProgram!!.setFloatUniform("uGamma", gamma)
            glProgram!!.setFloatUniform("uUseHdr", if (useHdr) 1f else 0f)
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            val program = checkNotNull(glProgram)
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setBufferAttribute(
                "aFramePosition", GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
            )
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        }

        override fun release() {
            try { super.release() } finally {
                try { glProgram?.delete() } finally { glProgram = null }
            }
        }

        companion object {
            private const val SHADOW_LIFT_FRAGMENT_SHADER = """
                precision highp float;
                uniform sampler2D uTexSampler;
                uniform float uGamma;
                uniform float uUseHdr;
                varying vec2 vTexCoords;

                void main() {
                    vec4 source = texture2D(uTexSampler, vTexCoords);
                    if (uUseHdr > 0.5) { gl_FragColor = source; return; }
                    vec3 rgb = max(source.rgb, vec3(0.0));
                    float sourceLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                    float shadowMask = 1.0 - smoothstep(0.035, 0.55, sourceLuma);
                    float liftedLuma = pow(max(sourceLuma, 0.001), 1.0 / uGamma);
                    float lift = max(liftedLuma - sourceLuma, 0.0) * shadowMask;
                    float scale = (sourceLuma + lift) / max(sourceLuma, 0.001);
                    vec3 lifted = rgb * scale;
                    // Add a small floor for crushed black while keeping chroma from colored shadows.
                    lifted = mix(rgb + vec3(lift), lifted, step(0.001, sourceLuma));
                    lifted = clamp(lifted, 0.0, 1.0);
                    gl_FragColor = vec4(lifted, source.a);
                }
            """
        }
    }

    /** Native-size Lanczos-3 reconstruction. It never changes the player video dimensions. */
    private class Lanczos3GlEffect : GlEffect {
        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            Lanczos3ShaderProgram(useHdr)
    }

    private class Lanczos3ShaderProgram(
        private val useHdr: Boolean,
    ) : BaseGlShaderProgram(useHdr, 1) {
        private var glProgram: GlProgram? = null

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            require(inputWidth > 0 && inputHeight > 0)
            glProgram = glProgram ?: GlProgram(LANCZOS3_VERTEX_SHADER, LANCZOS3_FRAGMENT_SHADER)
            glProgram!!.use()
            glProgram!!.setFloatsUniform("uTexel", floatArrayOf(1f / inputWidth, 1f / inputHeight))
            glProgram!!.setFloatUniform("uUseHdr", if (useHdr) 1f else 0f)
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            val program = checkNotNull(glProgram)
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setBufferAttribute(
                "aFramePosition", GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
            )
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        }

        override fun release() {
            try { super.release() } finally {
                try { glProgram?.delete() } finally { glProgram = null }
            }
        }

        companion object {
            private const val LANCZOS3_VERTEX_SHADER = """
                attribute vec4 aFramePosition;
                varying vec2 vTexCoords;
                void main() {
                    gl_Position = aFramePosition;
                    vTexCoords = aFramePosition.xy * 0.5 + 0.5;
                }
            """

            private const val LANCZOS3_FRAGMENT_SHADER = """
                precision highp float;
                uniform sampler2D uTexSampler;
                uniform vec2 uTexel;
                uniform float uUseHdr;
                varying vec2 vTexCoords;

                float sinc(float x) {
                    float ax = abs(x);
                    if (ax < 0.0001) return 1.0;
                    return sin(3.14159265 * x) / (3.14159265 * x);
                }

                float lanczos3(float x) {
                    float ax = abs(x);
                    if (ax >= 3.0) return 0.0;
                    return sinc(x) * sinc(x / 3.0);
                }

                vec3 sampleAt(vec2 offset) {
                    vec2 uv = clamp(vTexCoords + offset * uTexel, uTexel * 0.5, 1.0 - uTexel * 0.5);
                    return texture2D(uTexSampler, uv).rgb;
                }

                void main() {
                    vec4 source = texture2D(uTexSampler, vTexCoords);
                    if (uUseHdr > 0.5) { gl_FragColor = source; return; }
                    vec3 center = source.rgb;
                    vec3 reconstructed = vec3(0.0);
                    float totalWeight = 0.0;
                    vec3 minColor = center;
                    vec3 maxColor = center;

                    // Half-pixel taps avoid the identity weights of an integer-aligned kernel.
                    for (int y = -2; y <= 1; y++) {
                        for (int x = -2; x <= 1; x++) {
                            vec2 offset = vec2(float(x) + 0.5, float(y) + 0.5);
                            float weight = lanczos3(offset.x) * lanczos3(offset.y);
                            vec3 sample = sampleAt(offset);
                            reconstructed += sample * weight;
                            totalWeight += weight;
                            minColor = min(minColor, sample);
                            maxColor = max(maxColor, sample);
                        }
                    }

                    reconstructed /= max(totalWeight, 0.0001);
                    // Limit negative-lobe ringing to the local neighborhood, then blend gently.
                    reconstructed = clamp(reconstructed, minColor, maxColor);
                    float localContrast = length(center - (minColor + maxColor) * 0.5);
                    float blend = mix(0.32, 0.68, 1.0 - smoothstep(0.02, 0.18, localContrast));
                    gl_FragColor = vec4(mix(center, reconstructed, blend), source.a);
                }
            """
        }
    }

    private const val VERTEX_SHADER = """
        attribute vec4 aFramePosition;
        varying vec2 vTexCoords;
        void main() {
            gl_Position = aFramePosition;
            vTexCoords = aFramePosition.xy * 0.5 + 0.5;
        }
    """
}
