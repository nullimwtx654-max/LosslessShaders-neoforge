use version 1.0.7 or 1.0.12

# Lossless Shaders (NeoForge 1.21.1)

Standalone native 1/9th-resolution, 64-tree ray-traced shadows, sub-voxel detail, and ACES color grading for NeoForge on Minecraft 1.21.1. Compatible with Sodium.

Source in this repo is currently **1.0.15** (full-res distance copy, gradient sky fog, crisp sub-voxels).

## Install

1. Install **NeoForge 21.1.248** for Minecraft **1.21.1**.
2. (Optional but recommended) Install **Sodium** for 1.21.1.
3. Use the JAR for the version you want (see top of this README).
4. Launch and tune in **Options → Lossless Shaders**.

## Build from source

Requires JDK 21.

```bash
gradle build --no-daemon
```

Output: `build/libs/`.

## License

MIT.
