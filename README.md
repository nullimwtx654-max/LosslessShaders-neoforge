# VoxelRay (NeoForge 1.21.1)

Standalone 1/9th-resolution, 64-tree ray-traced shadows and ACES color grading for NeoForge on Minecraft 1.21.1. Designed to run alongside Sodium.

## Use version 7

**Use VoxelRay 1.0.7.** Later builds (1.0.8–1.0.10) are not recommended. Stick with **1.0.7** for the most stable experience.

## Install

1. Install **NeoForge 21.1.248** for Minecraft **1.21.1**.
2. (Optional but recommended) Install **Sodium** for 1.21.1.
3. Download the **VoxelRay 1.0.7** JAR and drop it into your `mods` folder.
4. Launch the game. Tune shadows and color in **Options → VoxelRay**.

## Build from source

Requires JDK 21.

```bash
gradle build --no-daemon
```

The JAR is written to `build/libs/`.

## License

MIT — see `LICENSE` if present, otherwise treat the source as MIT-licensed.
