# Screenshots

Taken by the client test (`./gradlew runClientGameTest`) with software rendering at 854x480.

- `rd4-vanilla-only.png`, `rd4-with-longview.png`: standing on the shore with a render distance
  of 4 chunks, without and with the mod.
- `rd2-from-above-with-longview.png`: 137 blocks above the sea with a render distance of 2. The
  game itself draws nothing at all from here; everything visible is LOD terrain.
- `rd2-zoomed-in.png`: the same spot with the field of view narrowed to 30 degrees. The terrain
  in view has been rebuilt at full block detail.
- `iris-test-pack-vanilla-only.png`, `iris-test-pack-with-longview.png`: Sodium and Iris with a
  minimal test shader pack that paints terrain red and water green, without and with the mod.
  LOD terrain and water get the same treatment as real chunks.
