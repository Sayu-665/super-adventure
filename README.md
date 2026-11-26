# Longview

A client-side level-of-detail (LOD) terrain mod for Minecraft 26.3 on Fabric.

Longview remembers every chunk your client has been sent and keeps drawing it after it unloads,
out to hundreds of chunks. Up close it is block-for-block what real chunks look like; with
distance it switches to progressively coarser versions that are still built from the real block
models, textures, biome tints and lighting, so it reads as one very long render distance rather
than as a separate "LOD layer".

| Render distance 4, without | Render distance 4, with Longview |
| --- | --- |
| ![vanilla only](docs/screenshots/rd4-vanilla-only.png) | ![with Longview](docs/screenshots/rd4-with-longview.png) |

More in [`docs/screenshots`](docs/screenshots): the same world from above at render distance 2,
the zoomed view, and an Iris shader pack shading real and LOD terrain alike.

## What it does

- **Remembers terrain.** Chunks are captured as they arrive (and again when they change or
  unload) into a compact per-world store under `longview/` in the game directory. Seven detail
  levels are kept: level 0 is one voxel per block, each further level halves the resolution.
- **Shows it immediately.** On joining a world or server the stored terrain is drawn from disk by
  a mesh-builder pool sized to your CPU, coarse levels first, so the landscape is there within
  moments instead of arriving at the server's chunk-sending pace. Freshly received chunks stay
  LOD-drawn until the game has finished building their real meshes.
- **Detail follows the picture, not a fixed ring.** A level is used only while its voxels stay
  below a set size *on screen* (3 pixels by default). The test uses the projection actually in
  effect, so zooming in (spyglass, a zoom mod, anything that narrows the field of view) pulls
  finer levels into the visible cone, down to full block resolution with every plant and
  see-through leaf, and releases them again when you zoom out. Refinement is progressive and
  gap-free: a tile stays on screen until all the finer tiles that replace it are ready.
- **Hands over cleanly.** Close to the player, LOD tiles are drawn chunk by chunk and leave out
  exactly the chunks the regular renderer is showing. Sodium's and vanilla's different culling
  rules are both followed.
- **Scales to the machine.** Builder threads follow the core count, and if the meshes on screen
  would not fit the memory budget, detail is eased off automatically until they do.

## How it stays out of other mods' way

Longview brings no shaders, framebuffers or graphics-API calls of its own. LOD tiles are
submitted through the game's rendering abstraction, with the game's own pipelines, inside the
game's own terrain render passes, using the game's own atlas, lightmap, fog and projection. To
the rest of the renderer they are more chunk sections. Consequences:

- It runs on both the OpenGL and the Vulkan backend.
- Clouds, weather, entities and translucency depth-test against LOD terrain normally, since it
  is in the same depth buffer with the same projection. Cloud mods need nothing special.
- Fog: only the "render distance" fog band is moved out to the LOD distance, and only if nothing
  else has already moved it further. Weather, water, lava, blindness and biome fog are
  untouched. Set `extendFog` to `false` to leave fog entirely to another mod.
- The mod is four small mixins: far plane, render-distance fog, a block-change notification, and
  the terrain draw hook, which wraps the vanilla calls rather than replacing them.

## What has been tested, and what has not

Everything below was run in a real client by the test in `src/gametest` (it explores an area,
shrinks the render distance, zooms, leaves and rejoins the world, and takes screenshots). The
machine it ran on has no GPU, so rendering used Mesa's software drivers: this checks correctness,
not frame rate.

| Setup | Result |
| --- | --- |
| Vanilla + Fabric API, OpenGL | Works. Also with improved transparency on. |
| Vanilla + Fabric API, Vulkan | Works. |
| Sodium 0.9.4-beta.2, OpenGL | Works, seamless handover at the render distance edge. |
| Sodium 0.9.2 + Iris 1.11.7, no pack | Works. |
| Sodium 0.9.2 + Iris 1.11.7, shader pack active | LOD terrain is shaded by the pack's terrain program and LOD water by its water program, the same as real chunks. Checked with a minimal test pack only (see limits). |
| Sodium 0.9.2 + Vitrail 0.13.0-beta, Vulkan, no pack | Works. |
| Sodium 0.9.2 + Vitrail 0.13.0-beta, Vulkan, pack loaded | Draws correctly, with the game's own shading rather than the pack's (see limits). |

Not tested: Better Clouds, fog control mods, zoom mods (zoom was exercised by lowering the field
of view, which is what they do), real shader packs, multiplayer servers, the Nether and the End,
and performance on real graphics hardware.

Two version notes that are not about this mod: Sodium 0.9.3 and newer currently refuse to load
with Iris 1.11.7, and Vitrail 0.13.0-beta fails to start with Sodium 0.9.3 and newer. Sodium 0.9.2
works with both.

## Limits

- A client can only show what it has been sent. On a server, terrain you have never been near is
  not there until you visit it once; after that it is remembered for good.
- LOD terrain has no block entities (chests, signs, banners) and no entities.
- Under shader packs: LOD terrain does not cast shadows, and it carries no per-block ids, so
  effects a pack keys on block identity (waving leaves, special water surfaces, emissive ores)
  will not appear on it. Under Vitrail with a pack loaded, LOD terrain is not re-shaded by the
  pack at all.
- Beyond full-detail range, plants and other small non-solid blocks are left out and leaves are
  drawn opaque.
- Distant water is not depth-sorted against other distant water.
- Meshes use the game's own vertex layout (28 bytes a vertex), which is what makes all of the
  above compatibility possible but is heavier than a purpose-built LOD format. Forest and ocean
  measured about 1.5 MiB per tile; the memory budget and automatic easing exist for this reason.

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
| `detailPixels` | `4.0` | On-screen size of one block from which plants and see-through leaves are drawn |
| `meshThreads` | `0` | Mesh builder threads; 0 = CPU cores minus two |
| `meshMemoryMb` | `0` | Budget for LOD meshes; 0 = a quarter of the game's memory, between 384 and 1536 MiB |
| `extendFog` | `true` | Move render-distance fog out to the LOD distance |
| `pipelines` | `auto` | `terrain`, `block`, or `auto` (block pipelines while an Iris shader pack is active) |
| `caveCulling` | `true` | Seal off unlit caves below sea level |
| `handoffDelayTicks` | `40` | How long a new chunk stays LOD-drawn while its real mesh is built |
| `captureDelayTicks` | `20` | Delay before capturing a new chunk, so its lighting has settled |

`/longview` on its own prints what is currently drawn, cached and stored.
`/longview reload` re-reads the config file.

## Building

```
./gradlew build                 # jar in build/libs, runs the unit tests
./gradlew runClientGameTest     # launches a real client and takes comparison screenshots
```

Building needs JDK 25. The client test accepts extra mods and options:

```
./gradlew runClientGameTest -PextraMods=/path/sodium.jar,/path/iris.jar -Dlongview.test.shaderpack=true
```

## Layout

- `dev.longview.core`: voxel tiles, the LOD pyramid, storage and tile selection. No Minecraft
  types; covered by unit tests.
- `dev.longview.client`: chunk capture, mesh building with the game's block and fluid
  tessellators, and drawing.
- `dev.longview.mixin`: the four hooks into the game.
