# Longview

A client-side level-of-detail (LOD) terrain mod for Minecraft 26.3 on Fabric.

Longview remembers every chunk your client has ever been sent and keeps drawing it after it
unloads, out to hundreds of chunks. Nearby it is block-for-block identical to real chunks; with
distance it switches to progressively coarser versions that are still built from the real block
models, textures, biome tints and lighting, so it reads as one very long render distance rather
than as a separate "LOD layer".

## What it does

- **Remembers terrain.** Chunks are captured as they arrive (and again when they change or
  unload) into a compact per-world store under `longview/` in the game directory. Seven detail
  levels are kept: level 0 is one voxel per block, each further level halves the resolution.
- **Shows it immediately.** On joining a world or server the stored terrain is drawn from disk
  with a mesh-builder pool sized to your CPU, coarse levels first, so the landscape is there
  within moments instead of arriving at the server's chunk-sending pace. Freshly received chunks
  stay LOD-drawn until the game has finished building their real meshes.
- **Detail follows the picture, not a fixed ring.** A level is used only while its voxels stay
  below a set size *on screen* (3 pixels by default). The test uses the projection actually in
  effect, so zooming in — spyglass, a zoom mod, anything that narrows the field of view — pulls
  finer levels into the visible cone, down to full block resolution, and releases them again when
  you zoom out. Refinement is progressive and gap-free: a tile stays on screen until all the
  finer tiles that replace it are ready.
- **Hands over cleanly.** Close to the player, LOD tiles are drawn chunk by chunk and leave out
  exactly the chunks the regular renderer is showing.

## How it stays out of other mods' way

Longview does not bring its own shaders, framebuffers or OpenGL calls. LOD tiles are submitted
through the game's rendering abstraction, with the game's own terrain pipelines, inside the game's
own terrain render passes, using the game's own uniforms, atlas, lightmap and fog. To the rest of
the renderer they are just more chunk sections. Consequences:

- It runs on both the OpenGL and the Vulkan backend.
- Anything that replaces the vanilla terrain pipelines (Iris does, and so does Vitrail) applies to
  LOD terrain as well, because that is all LOD terrain is.
- Clouds, weather, entities and translucency depth-test against LOD terrain normally, since it is
  in the same depth buffer with the same projection. Cloud mods need nothing special.
- Fog: only the "render distance" fog band is moved out to the LOD distance, and only if nothing
  else has already moved it further. Weather, water, lava, blindness and biome fog are untouched.
  Set `extendFog` to `false` to leave fog entirely to another mod.
- The mod is four small mixins: far plane, render-distance fog, a block-change notification, and
  the terrain draw hook (which wraps, rather than replaces, the vanilla calls).

## Requirements

Minecraft 26.3, Fabric Loader 0.19+, Fabric API, Java 25. Client only; nothing is needed on the
server.

## Settings

`config/longview.json`, or in game with `/longview`:

| Setting | Default | Meaning |
| --- | --- | --- |
| `enabled` | `true` | Draw LOD terrain. Capturing continues while off. `/longview on`, `/longview off` |
| `lodDistanceChunks` | `256` | How far LOD terrain is drawn. `/longview distance <chunks>` |
| `pixelsPerVoxel` | `3.0` | Largest on-screen size of a LOD voxel before the next finer level is used. 2 is sharper and heavier, 4 is lighter. `/longview quality <pixels>` |
| `meshThreads` | `0` | Mesh builder threads; 0 = CPU cores minus two |
| `meshMemoryMb` | `0` | Budget for cached LOD meshes; 0 = a quarter of the game's memory, 256 MiB to 2 GiB |
| `extendFog` | `true` | Move render-distance fog out to the LOD distance |
| `caveCulling` | `true` | Skip unlit cave surfaces below sea level |
| `handoffDelayTicks` | `40` | How long a new chunk stays LOD-drawn while its real mesh is built |
| `captureDelayTicks` | `20` | Delay before capturing a new chunk, so its lighting has settled |

`/longview` on its own prints what is currently drawn, cached and stored.

## Limits

- A client can only show what it has been sent. On a server, terrain you have never been near is
  not there until you visit it once; after that it is remembered for good.
- LOD terrain has no block entities (chests, signs, banners) and no entities.
- Distant water is not depth-sorted against other distant water.

## Building

```
./gradlew build                 # jar in build/libs, runs the unit tests
./gradlew runClientGameTest     # launches a real client and takes comparison screenshots
```

Building needs JDK 25.

## Layout

- `dev.longview.core` — voxel tiles, the LOD pyramid, storage and tile selection. No Minecraft
  types; covered by unit tests.
- `dev.longview.client` — chunk capture, mesh building with the game's block and fluid
  tessellators, and drawing.
- `dev.longview.mixin` — the four hooks into the game.
