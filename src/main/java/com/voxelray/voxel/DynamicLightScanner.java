package com.voxelray.voxel;

import com.voxelray.config.VoxelRayConfig;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Clean from-scratch Dynamic Light scanner:
 * Scans the configured N x N chunk window (default 4x4 chunks) around the player every 2 ticks
 * so placed/broken torches & lanterns update immediately with zero ghost light.
 */
public final class DynamicLightScanner {
    public static final int MAX_LIGHTS = 24;

    private static final class LightSource {
        final float x, y, z, radius;
        final float r, g, b;
        final double distSqr;

        LightSource(float x, float y, float z, float radius, float r, float g, float b, double distSqr) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.radius = radius;
            this.r = r;
            this.g = g;
            this.b = b;
            this.distSqr = distSqr;
        }
    }

    private final List<LightSource> blockLights = new ArrayList<>(64);
    private final float[] posRadBuf = new float[MAX_LIGHTS * 4];
    private final float[] colBuf = new float[MAX_LIGHTS * 3];
    private int activeCount = 0;
    private int tickCounter = 0;

    public void updateBlockLights(ClientLevel level, int playerChunkX, int playerChunkZ, Vec3 playerPos) {
        // Rescan every 2 ticks (0.1s) so placing/breaking any torch or lantern updates immediately!
        if (++tickCounter % 2 != 0) {
            return;
        }

        blockLights.clear();
        int span = Math.max(2, VoxelRayConfig.CLIENT.dynamicLightChunkRadius.get());
        int halfLow = span / 2;
        int minCx = playerChunkX - halfLow;
        int maxCx = minCx + span - 1;
        int minCz = playerChunkZ - halfLow;
        int maxCz = minCz + span - 1;

        int minY = Math.max(level.getMinBuildHeight(), (int) Math.floor(playerPos.y) - 20);
        int maxY = Math.min(level.getMaxBuildHeight() - 1, (int) Math.floor(playerPos.y) + 20);
        int minSec = Math.max(level.getMinSection(), minY >> 4);
        int maxSec = Math.min(level.getMaxSection() - 1, maxY >> 4);

        float[] rgb = new float[3];
        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                LevelChunk chunk = (LevelChunk) level.getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk == null) continue;
                LevelChunkSection[] sections = chunk.getSections();
                for (int sy = minSec; sy <= maxSec; sy++) {
                    int sIdx = sy - level.getMinSection();
                    if (sIdx < 0 || sIdx >= sections.length) continue;
                    LevelChunkSection sec = sections[sIdx];
                    if (sec == null || sec.hasOnlyAir()) continue;
                    int baseY = sy << 4;
                    int baseX = cx << 4;
                    int baseZ = cz << 4;
                    for (int ly = 0; ly < 16; ly++) {
                        int wy = baseY + ly;
                        if (wy < minY || wy > maxY) continue;
                        for (int lz = 0; lz < 16; lz++) {
                            for (int lx = 0; lx < 16; lx++) {
                                BlockState st = sec.getBlockState(lx, ly, lz);
                                if (st.isAir()) continue;
                                int emit = st.getLightEmission();
                                if (emit <= 2) continue;
                                float wx = baseX + lx + 0.5f;
                                // Slightly elevate floor torches so light rays clear the floor cleanly
                                float wyf = wy + 0.62f;
                                float wz = baseZ + lz + 0.5f;
                                double dx = wx - playerPos.x;
                                double dy = wyf - playerPos.y;
                                double dz = wz - playerPos.z;
                                float radius = Math.max(4.5f, emit * 1.15f);
                                classifyBlockColor(st, rgb);
                                blockLights.add(new LightSource(wx, wyf, wz, radius, rgb[0], rgb[1], rgb[2],
                                        dx * dx + dy * dy + dz * dz));
                            }
                        }
                    }
                }
            }
        }
    }

    public int prepareFrameLights(ClientLevel level, Vec3 camPos, float partialTick) {
        List<LightSource> all = new ArrayList<>(blockLights.size() + 8);
        for (LightSource s : blockLights) {
            double dx = s.x - camPos.x;
            double dy = s.y - camPos.y;
            double dz = s.z - camPos.z;
            all.add(new LightSource(s.x, s.y, s.z, s.radius, s.r, s.g, s.b, dx * dx + dy * dy + dz * dz));
        }

        // Dynamic light-emitting entities & held light items (torches, lanterns, lava buckets, blaze rods)
        int span = Math.max(2, VoxelRayConfig.CLIENT.dynamicLightChunkRadius.get());
        double maxEntDist = (span * 0.5 + 0.5) * 16.0;
        double maxEntDist2 = maxEntDist * maxEntDist;
        float[] rgb = new float[3];
        for (Entity ent : level.entitiesForRendering()) {
            if (!ent.isAlive()) continue;
            double d2 = ent.distanceToSqr(camPos);
            if (d2 > maxEntDist2) continue;
            int emit = getEntityLightEmission(ent, rgb);
            if (emit > 2) {
                Vec3 p = ent.getPosition(partialTick);
                float radius = Math.max(4.5f, emit * 1.10f);
                all.add(new LightSource(
                        (float) p.x, (float) (p.y + ent.getBbHeight() * 0.68f), (float) p.z,
                        radius, rgb[0], rgb[1], rgb[2], d2));
            }
        }

        all.sort(Comparator.comparingDouble(l -> l.distSqr));
        activeCount = Math.min(MAX_LIGHTS, all.size());
        for (int i = 0; i < activeCount; i++) {
            LightSource l = all.get(i);
            posRadBuf[i * 4] = l.x;
            posRadBuf[i * 4 + 1] = l.y;
            posRadBuf[i * 4 + 2] = l.z;
            posRadBuf[i * 4 + 3] = l.radius;
            colBuf[i * 3] = l.r;
            colBuf[i * 3 + 1] = l.g;
            colBuf[i * 3 + 2] = l.b;
        }
        return activeCount;
    }

    private static int getEntityLightEmission(Entity ent, float[] rgb) {
        if (ent.isOnFire()) {
            rgb[0] = 1.0f; rgb[1] = 0.55f; rgb[2] = 0.18f;
            return 13;
        }
        String id = BuiltInRegistries.ENTITY_TYPE.getKey(ent.getType()).getPath();
        if (id.contains("blaze") || id.contains("magma")) {
            rgb[0] = 1.0f; rgb[1] = 0.60f; rgb[2] = 0.20f;
            return 12;
        }
        if (id.contains("glow_squid") || id.contains("allay")) {
            rgb[0] = 0.30f; rgb[1] = 0.95f; rgb[2] = 1.0f;
            return 9;
        }
        if (ent instanceof LivingEntity le) {
            int m = getItemLightEmission(le.getMainHandItem(), rgb);
            if (m > 0) return m;
            return getItemLightEmission(le.getOffhandItem(), rgb);
        }
        return 0;
    }

    private static int getItemLightEmission(ItemStack stack, float[] rgb) {
        if (stack.isEmpty()) return 0;
        Item item = stack.getItem();
        if (item == Items.LAVA_BUCKET || item == Items.BLAZE_ROD || item == Items.BLAZE_POWDER) {
            rgb[0] = 1.0f; rgb[1] = 0.50f; rgb[2] = 0.15f;
            return 14;
        }
        if (item == Items.GLOW_INK_SAC || item == Items.PRISMARINE_CRYSTALS) {
            rgb[0] = 0.35f; rgb[1] = 0.95f; rgb[2] = 1.0f;
            return 9;
        }
        if (item instanceof BlockItem bi) {
            BlockState st = bi.getBlock().defaultBlockState();
            int emit = st.getLightEmission();
            if (emit > 2) {
                classifyBlockColor(st, rgb);
                return emit;
            }
        }
        return 0;
    }

    private static void classifyBlockColor(BlockState state, float[] rgb) {
        Block b = state.getBlock();
        String path = BuiltInRegistries.BLOCK.getKey(b).getPath();
        if (path.contains("soul")) {
            rgb[0] = 0.22f; rgb[1] = 0.88f; rgb[2] = 1.0f;
        } else if (path.contains("sea_lantern") || path.contains("conduit") || path.contains("prismarine")) {
            rgb[0] = 0.50f; rgb[1] = 0.94f; rgb[2] = 1.0f;
        } else if (path.contains("redstone")) {
            rgb[0] = 1.0f; rgb[1] = 0.22f; rgb[2] = 0.16f;
        } else if (path.contains("amethyst") || path.contains("crying_obsidian") || path.contains("portal") || path.contains("end_rod")) {
            rgb[0] = 0.85f; rgb[1] = 0.54f; rgb[2] = 1.0f;
        } else if (path.contains("verdant_froglight") || path.contains("glow_lichen")) {
            rgb[0] = 0.52f; rgb[1] = 1.0f; rgb[2] = 0.62f;
        } else if (b == Blocks.LAVA || path.contains("magma") || path.contains("campfire") || path.contains("fire")) {
            rgb[0] = 1.0f; rgb[1] = 0.46f; rgb[2] = 0.12f;
        } else {
            rgb[0] = 1.0f; rgb[1] = 0.72f; rgb[2] = 0.34f;
        }
    }

    public float[] getPosRadBuffer() { return posRadBuf; }
    public float[] getColBuffer() { return colBuf; }
    public int getActiveCount() { return activeCount; }

    public void clear() {
        blockLights.clear();
        activeCount = 0;
    }
}
