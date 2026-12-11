# A frame may carry a public Lighting

ADR 0026 invented one light for models and kept it out of the public API, on the grounds that a lighting
API "drags in how many lights, in what units, whether lighting reaches stickers and geometries, and what
happens to the basemap ground" and deserved its own cycle. This is that cycle, prompted by a concrete look:
a "studio" globe, measured from a reference video, whose lit limb glows while the opposite limb darkens to
about 2.7:1, with limb darkening and a thin rim instead of an atmosphere halo. No hidden constant produces
it, and a globe-fixed light cannot.

`FramePlan` gains a trailing `lighting: Lighting? = null`. A `Lighting` names an anchor, an ambient and a
diffuse weight, a terminator softness, optional limb darkening, an optional rim and an optional fade range.
The anchor is sealed: `LightAnchor.Camera(direction)` is a view-space direction toward the light (`x` right,
`y` up, `z` toward the viewer), and `LightAnchor.Sun(subsolarLatitude, subsolarLongitude)` is a world-fixed
sun. Both are in from the start so that a day/night terminator never needs a second API.

**ADR 0026's constant becomes the default rather than being removed.** A frame without lighting draws exactly
what it drew before: the ground unlit, models under azimuth 335 and elevation 45 with ambient 0.35, and
`terrainShading` on its relief-gain path. Removing the constant would have changed every consumer's models
the day they upgraded, which is the silent break ADR 0026 was written to prevent. The guarantee is by
construction, not by tolerance: an unlit frame runs the very ground programs it ran before, and the model
shader's new diffuse uniform is handed `1 - ambient` evaluated in `Float`, as the shader used to evaluate it,
with a softness of zero at which the softened Lambert term is `max(N.L, 0)` to the bit.

**A camera anchor answers ADR 0026's objection to a globe-fixed light**, which was that it "would leave one
limb of the planet unlit and turn RenG's one light into a time of day nobody asked for". A light fixed to the
camera has no time of day: whatever the camera's latitude, longitude or bearing, the lit limb stays on the
same side of the screen, which is exactly what a studio shot wants. ADR 0026's other objection, that a
viewport-anchored light makes a *model's* shading swim as the camera orbits, still holds for a model pinned to
a place, and it is why the default stays world-anchored and the camera anchor is something a frame asks for.
A sun is the world-anchored reading taken to its astronomical end, and is likewise asked for.

The formula, for a premultiplied basemap texel `c` with alpha `a`, unit normal `N`, unit direction to the eye
`V` and unit direction to the light `L`:

```
d     = clamp((N.L + w) / (1 + w), 0, 1)                 w = terminatorSoftness
limb  = mix(1 - strength, 1, pow(max(N.V, 0), exponent))
rim   = rimColour * rimStrength * pow(1 - max(N.V, 0), rimExponent) * a
lit   = min(c.rgb * (ambient + diffuse * d) * limb + rim, a)
drawn = mix(c.rgb, lit, weight)
```

`N` is the sphere's normal on a globe and the map's up on a flat frame; with `terrainShading` the diffuse term
reads the terrain's normal instead, replacing the relief-gain path for that frame, while limb darkening and the
rim keep the geometric normal because they describe the silhouette. `V` is per fragment, from the true eye,
so a flat frame and a globe frame of the same camera light a patch alike where curvature is negligible -- the
consumer switches projection near zoom 6, and the readback suite holds the two within four levels there. The
whole evaluation is in view space: the vertex stage recovers each vertex's view-space position from its own
`gl_Position` through the inverse projection, which needs no new per-tile uniform and keeps the view direction
camera-relative at every zoom. A model is lit by the anchor, ambient, diffuse and softness alone.

**The fade.** `fadeZooms` fades the ground's lighting linearly to unlit as the frame's `Camera.zoom` goes from
its start to its end, the zoom a consumer switches projections at. At and beyond the end the ground runs its
unlit programs, so a faded-out frame is the unlit frame byte for byte rather than within a tolerance. Models
keep the light at every zoom; a model needs some light, and swapping it back to ADR 0026's mid-flight would be
a visible jump.

Each ground program has a lit twin derived from its source by a fixed rewrite -- three varyings appended to
the vertex stage, the fragment stage's `main` wrapped -- compiled on the first lit frame and never by a
renderer that draws none. The unlit sources are not edited, so the twins cannot drift from them.

Deliberately out of scope: depth (the globe still writes none unless terrain displaces it, ADR 0039),
specular highlights, and water masks. Specular wants to know where water is, and the planned route is a
second paired texture per tile, generalising ADR 0086's blend pairing, in the next cycle. Stickers and
geometries stay unlit, for ADR 0026's reasons.

**Known: intermittent globe edge coverage on the Apple Software Renderer.** While building this, a pitched
zoom-6 globe frame on Apple's software rasteriser intermittently drew no ground at the frame's left edge,
three sample pixels wide, leaving the clear colour. It is not the lighting: on one run the gap was in the lit
frame, on the next in the unlit (`lighting = null`) frame rendered just after a lit frame that covered those
pixels, and in other runs six alternating unlit and lit renders of the same camera all covered them; the M2
GPU never showed it. `LightingReadbackSuite`'s switch case therefore tolerates one sample in twenty without
ground and prints which frame lacked it. The cause, in globe ground coverage or tile residency, is not
investigated here.

**Amended by ADR 0098.** Specular highlights and water masks arrived in the next cycle as planned, but as a
mask style rasterised per tile rather than a second paired texture: `Lighting.specular` adds a Phong glint
that only water receives, and `FramePlan.water` tints water before this formula lights it. This ADR's fade
weighs the glint and not the tint.
