# v1.1.0

## NEW

- addons can now describe blocks whose look lives in their block entity rather than their block state, through `BlockAppearanceResolver`. core draws the result with the real textures of the materials the block is dressed in.
- `BlockVolume.region` reads those block entities itself, so a ship or any other level-backed volume gets them with no extra work from the addon.
- `BlockVolume.of` takes per-block appearances, for addons that hold their block entities as saved tags.
- an appearance can be made of free faces - slopes, triangles, rotated bars - not just boxes, with the texture read from the flat face a bent one came from.
- an appearance can spin. it becomes its own animated node, sharing `maxSpinNodesPerObject` with animated attachments, which keep their share first.
- `BlockAppearanceResolver.resolve` has a live block entity form, for appearances that depend on state the saved tag does not carry.
- other browser scripts can follow an object exactly through `window.__bluemap3d`: `objectTransform(id)` gives its transform as drawn this frame, `onFrame` calls back right after objects move, and `apiVersion` is 1. see the readme.
- `SceneObject.angularVelocity` lets an object say it is turning steadily about a world axis. the browser then turns it smoothly every frame and glides onto each new sample, instead of stepping through samples half a second behind. the feed gains an optional `spin` per object and a `serverMs` when any object has one; objects without it are unchanged, and an older cached browser script just ignores both.

## CHANGED

- `BlockVolume` has a new `appearanceAt`, which is empty by default, so existing volumes and providers behave exactly as before.

## FIXED

- none.

## REMOVED

- none.
