# A camera may choose its lens

Every RenG frame has looked through one lens: a 45 degree vertical field of view, focal length
`FOCAL_LENGTH_SCALE = 1 + sqrt(2) = 1 / tan(22.5 degrees)`. The app is matching a reference whose camera
is about 60 degrees (fitted 59.2 +/- 0.8 from its frames), and at a matched zoom the lens alone leaves
some 7 per cent of land, water and space in the wrong place. The lens has to be a camera property.

`Camera` gains a sixth constructor parameter, `verticalFieldOfViewDegrees: Double`, in
`MINIMUM_VERTICAL_FIELD_OF_VIEW_DEGREES..MAXIMUM_VERTICAL_FIELD_OF_VIEW_DEGREES` (10..120), with
`DEFAULT_VERTICAL_FIELD_OF_VIEW_DEGREES = 45.0`. The five-argument constructor stays, as a secondary
constructor meaning 45 degrees, so the binary ABI keeps the old signature and every existing caller
compiles and draws unchanged. The serialized camera gains `verticalFieldOfViewDegrees`, defaulted to 45 on
decode, so a stored plan reads as before.

## Zoom keeps its meaning

The camera stands `H * F / 2` logical pixels from its anchor (`H` the output height, `F = 1 / tan(fov / 2)`),
so one logical pixel on the anchor's plane is one output pixel whatever the lens. The ground scale at the
frame's centre is therefore the zoom's at every field of view: a wider lens stands closer and shows more
around the anchor, rather than shrinking the anchor. That is the only definition under which the app's
framing, label sizes and authored zooms keep their meaning when the lens changes, and it is what the
reference does (its L = 16.0 cos(lat) / 2^zoom Earth radii at 1080p is this relation at 60 degrees).

## One number, threaded

Nothing else in the renderer hardcodes the lens: ground and globe tile selection, the horizon, the
ground-filling pitch, labels, lines and culling all derive from the projection matrix or from
`pixelRayCoordinates`. So the change is to carry the focal length, not to revisit each consumer:

- `ResolvedFrameCamera` gains `focalLengthScale`, which `resolveMercatorCamera` and `resolveGlobeCamera`
  compute once from the camera (`focalLengthScale(fov)`);
- `cameraDistanceLogicalPixels`, `cameraProjectionMatrix` and `pixelRayCoordinates` take it, defaulting to
  `FOCAL_LENGTH_SCALE`; `physicalPixelGroundRay`, `physicalPixelGlobeRay` and the Mercator level-of-detail
  rows pass the resolved camera's;
- `Camera.maximumGroundFillingPitchDegrees(fov)` gives ADR 0067's ceiling for another lens:
  `MAXIMUM_GROUND_ANGLE_DEGREES - fov / 2`, 59.25 degrees at 60.

## The default lens is byte-identical

At exactly 45 degrees `focalLengthScale` returns the closed-form constant, not `1 / tan(22.5 degrees)`,
which differs in the last bits. Every matrix and ray at the default is therefore computed from the very
same doubles as before, and `hashCode` and `toString` add the lens only when it is not the default. The
readback case below draws the five-argument camera and an explicit 45 degree camera, before and after a
60 degree frame, and requires the same bytes.

## Tested

- `CameraLensTest`: the closed form; the five-argument camera equal to an explicit 45 (equality, hash,
  text, both resolved cameras); out-of-range lenses refused; the camera distance is `H / (2 tan(fov / 2))`;
  the anchor's ground scale is the zoom's at lenses 10 to 120, pitches 0 to 55, flat and globe, to 1e-4;
  the anchor lands at the frame centre; pixels round-trip through the ground at 30, 60 and 100 degrees;
  and the ground-filling ceiling at 60 degrees is where the top row starts to miss the ground.
- Globe frame readback case 8: a zoom-1 globe at 60 degrees is a smaller disc (about 104 px against 115)
  and agrees with the ray cast at its limb; a top-down flat frame is the same at both lenses within a line
  of edge pixels; a flat frame pitched 64 degrees is all ground at 45 degrees and, at 60, clears the rows
  the ray cast says look past 89.25 degrees.
