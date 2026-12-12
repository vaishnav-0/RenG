package com.rohittp.reng

import com.rohittp.reng.internal.canonicalFloat

/**
 * Names one configured style as a frame's water mask (ADR 0098): where the ground is water, so that
 * [WaterTreatment] and [Specular] can style the ocean apart from the land.
 *
 * **The mask is a style, rasterised per ground tile.** [style] indexes the renderer's Style Set
 * (`RendererConfiguration.basemapStyle` followed by `additionalBasemapStyles`), exactly as
 * [BasemapSelection.style] does. For every ground tile RenG draws, it rasterises that style over the
 * same tile, reduces it to one channel at [resolution] texels a side, and hands the result to the
 * ground's fragment stage. Because it is the same tiling and the same rasteriser as the basemap, the
 * coastline lands where a vector basemap of the same data would draw it, at every zoom, and it lands
 * there under a raster (satellite) basemap too.
 *
 * **What the style should draw.** Water in white on a black (or transparent) background: the mask
 * value of a texel is the brightest of the rendered tile's premultiplied red, green and blue,
 * box-averaged down to [resolution], so `0` is land, `1` is water and an antialiased coastline keeps
 * its intermediate values. A one-layer style over a water-polygon source is what this is for; a full
 * basemap style would work and would waste the rasteriser's time.
 *
 * **A mask nothing reads costs nothing.** RenG acquires the style and rasterises its tiles only for
 * a frame that draws its basemap and carries a [FramePlan.water] treatment or a
 * [Lighting.specular] term. A missing mask tile -- a tile the style could not be rasterised for --
 * draws that tile as dry land and reports [DiagnosticCode.WATER_MASK_INCOMPLETE]; it never fails the
 * frame. The style document itself and the resources it names up front (sources, TileJSON) are
 * acquired with the frame's other styles and fail it on the terms an ADR 0086 blend target does.
 *
 * @property style The configured style index drawn as the mask. It must differ from the frame's
 *   primary style and from a blend's `toStyle`.
 * @property resolution The mask's side in texels per ground tile: one of [SUPPORTED_RESOLUTIONS],
 *   [DEFAULT_RESOLUTION] unless asked otherwise. A mask tile is one byte per texel on the GPU, so the
 *   default costs 16 KiB a tile.
 */
@kotlinx.serialization.Serializable(with = WaterMaskSerializer::class)
public class WaterMask(
    style: Int,
    resolution: Int = DEFAULT_RESOLUTION,
) {
    public val style: Int
    public val resolution: Int

    init {
        require(style >= 0) { "style must be non-negative" }
        require(resolution in SUPPORTED_RESOLUTIONS) {
            "resolution must be one of ${SUPPORTED_RESOLUTIONS.sorted()}"
        }
        this.style = style
        this.resolution = resolution
    }

    override fun equals(other: Any?): Boolean =
        other is WaterMask && style == other.style && resolution == other.resolution

    override fun hashCode(): Int = 31 * style + resolution

    override fun toString(): String = "WaterMask(style=$style, resolution=$resolution)"

    public companion object {
        /**
         * 128 texels a side: 16 KiB a tile, a sixty-fourth of a 512-pixel colour tile. A texel spans
         * about four of a tile's pixels, and linear filtering between texels -- which carry the 256
         * render's antialiased coverage -- keeps the coastline a smooth ramp rather than a staircase.
         */
        public const val DEFAULT_RESOLUTION: Int = 128

        /**
         * The resolutions a mask may ask for. Powers of two up to 256, because the mask is rasterised
         * at 256 -- the smallest tile the basemap engine draws -- and box-averaged down by a whole
         * factor, which is what keeps an antialiased coastline's coverage exact.
         */
        public val SUPPORTED_RESOLUTIONS: Set<Int> = setOf(32, 64, 128, 256)
    }
}

/**
 * Recolours water in one frame's ground (ADR 0098): a dark-teal satellite ocean drawn vivid blue,
 * with as much of the imagery's own shading as [detail] keeps and, on a terrain frame, a lighter
 * colour over shallow water ([shallows], ADR 0107).
 *
 * **Styling, not lighting.** It applies with or without [FramePlan.lighting], before the light, and
 * [Lighting.fadeZooms] does not fade it.
 *
 * ## The formula
 *
 * For a premultiplied ground colour `c` with alpha `a`, a water mask value `m` in `0..1`, and -- on a
 * frame whose ground is displaced by a DEM -- the water's depth `d` in metres below sea level:
 *
 * ```
 * Y     = 0.2126 c.r + 0.7152 c.g + 0.0722 c.b
 * tint' = shallows == null || no DEM ? tint : mix(shallows, tint, smoothstep(0, shallows.depthMetres, d))
 * water = min(tint' * mix(a, 2 * Y, detail), a)
 * drawn = mix(c.rgb, water, strength * m)
 * ```
 *
 * At the default [detail] of `1` this is ADR 0098's formula exactly: `2` makes a mid-grey texel
 * (`Y = 0.5`) come out at exactly the tint, so darker water stays darker than the tint and brighter
 * water saturates toward it. At `0` the imagery's luminance is ignored and the water is the flat tint,
 * so relief baked into a satellite ocean (ridges, trenches) disappears; in between it is kept in
 * proportion. The clamp against `a` keeps the colour a valid premultiplied one. `Y` is taken from the
 * stored (sRGB-encoded) values, as every other ground term is.
 *
 * **Requires a water mask.** A frame whose [BasemapSelection.waterMask] is `null` draws exactly as if
 * this were `null`, and so does a frame that draws no basemap.
 *
 * @property red The tint's red channel, straight, from `0` to `1`. With [shallows], the colour of
 *   water at least [WaterShallows.depthMetres] deep.
 * @property green The tint's green channel, from `0` to `1`.
 * @property blue The tint's blue channel, from `0` to `1`.
 * @property strength How much of the tinted colour replaces the original over full water, from `0`
 *   (none: the frame is drawn as without a treatment) to `1`.
 * @property detail How much of the imagery's own luminance modulates the tint, from `0` (a flat colour)
 *   to `1` (ADR 0098's `2Y`, the default).
 * @property shallows A colour for shallow water, blended toward the tint with depth; read only where
 *   the ground is displaced by a DEM, and ignored on every other frame and tile.
 */
@kotlinx.serialization.Serializable(with = WaterTreatmentSerializer::class)
public class WaterTreatment(
    red: Float,
    green: Float,
    blue: Float,
    strength: Float = 1f,
    detail: Float = DEFAULT_DETAIL,
    shallows: WaterShallows? = null,
) {
    public val red: Float
    public val green: Float
    public val blue: Float
    public val strength: Float
    public val detail: Float
    public val shallows: WaterShallows?

    init {
        val validatedRed = canonicalFloat(red, "red")
        val validatedGreen = canonicalFloat(green, "green")
        val validatedBlue = canonicalFloat(blue, "blue")
        require(validatedRed in 0f..1f && validatedGreen in 0f..1f && validatedBlue in 0f..1f) {
            "water tint channels must be between zero and one"
        }
        val validatedStrength = canonicalFloat(strength, "strength")
        require(validatedStrength in 0f..1f) { "strength must be between zero and one" }
        val validatedDetail = canonicalFloat(detail, "detail")
        require(validatedDetail in 0f..1f) { "detail must be between zero and one" }
        this.red = validatedRed
        this.green = validatedGreen
        this.blue = validatedBlue
        this.strength = validatedStrength
        this.detail = validatedDetail
        this.shallows = shallows
    }

    override fun equals(other: Any?): Boolean =
        other is WaterTreatment &&
            red == other.red &&
            green == other.green &&
            blue == other.blue &&
            strength == other.strength &&
            detail == other.detail &&
            shallows == other.shallows

    override fun hashCode(): Int {
        var result = red.hashCode()
        result = 31 * result + green.hashCode()
        result = 31 * result + blue.hashCode()
        result = 31 * result + strength.hashCode()
        result = 31 * result + detail.hashCode()
        result = 31 * result + (shallows?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "WaterTreatment(red=$red, green=$green, blue=$blue, strength=$strength, detail=$detail, shallows=$shallows)"

    public companion object {
        /** ADR 0098's `2Y`: the imagery's luminance modulates the tint in full. */
        public const val DEFAULT_DETAIL: Float = 1f
    }
}

/**
 * The colour of shallow water (ADR 0107): a [WaterTreatment]'s tint is replaced by this colour at sea
 * level and returns to the tint at [depthMetres] below it, along a smoothstep -- a continental shelf
 * drawn light cyan against a deep blue ocean, the way a colour-relief bathymetry layer draws it.
 *
 * **Read from the frame's DEM, so only on terrain.** The depth is the ground's own decoded elevation,
 * before `FramePlan.terrainFloorMetres` and before any exaggeration, taken per ground vertex and
 * interpolated across the cell -- so a frame that floors its sea flat still colours it by depth. A
 * frame, or a tile, drawn without a DEM has no depth and draws the plain tint.
 *
 * @property red The shallow colour's red channel, straight, from `0` to `1`.
 * @property green The shallow colour's green channel, from `0` to `1`.
 * @property blue The shallow colour's blue channel, from `0` to `1`.
 * @property depthMetres The depth, positive metres below sea level, by which the water is the tint.
 */
@kotlinx.serialization.Serializable(with = WaterShallowsSerializer::class)
public class WaterShallows(
    red: Float,
    green: Float,
    blue: Float,
    depthMetres: Float,
) {
    public val red: Float
    public val green: Float
    public val blue: Float
    public val depthMetres: Float

    init {
        val validatedRed = canonicalFloat(red, "red")
        val validatedGreen = canonicalFloat(green, "green")
        val validatedBlue = canonicalFloat(blue, "blue")
        require(validatedRed in 0f..1f && validatedGreen in 0f..1f && validatedBlue in 0f..1f) {
            "shallow water channels must be between zero and one"
        }
        val validatedDepth = canonicalFloat(depthMetres, "depthMetres")
        require(validatedDepth > 0f) { "depthMetres must be positive" }
        this.red = validatedRed
        this.green = validatedGreen
        this.blue = validatedBlue
        this.depthMetres = validatedDepth
    }

    override fun equals(other: Any?): Boolean =
        other is WaterShallows &&
            red == other.red &&
            green == other.green &&
            blue == other.blue &&
            depthMetres == other.depthMetres

    override fun hashCode(): Int {
        var result = red.hashCode()
        result = 31 * result + green.hashCode()
        result = 31 * result + blue.hashCode()
        result = 31 * result + depthMetres.hashCode()
        return result
    }

    override fun toString(): String =
        "WaterShallows(red=$red, green=$green, blue=$blue, depthMetres=$depthMetres)"
}
