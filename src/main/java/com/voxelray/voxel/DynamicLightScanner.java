package com.voxelray.voxel;

import com.voxelray.config.VoxelRayConfig;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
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
 * [BETA / EXPERIMENTAL] Scans a configurable N x N chunk window (default 4x4 chunks) around the player
 * for light-emitting blocks and held/glowing entities, assigning each a radius based on its light
 * emission level and a source-accurate RGB color for raytraced, stackable dynamic lighting.
 */
public final class DynamicLightScanner {
    public static final int MAX_LIGHTS = 24;

    private static final class LightEntry {
        final float x, y, z, radius;
        final float r, g, b;
        final double distSqr;

        LightEntry(float x, float y, float z, float radius, float r, float g, float b, double distSqr) {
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

    private final List<LightEntry> cachedBlockLights = new ArrayList<>(64);
    private final float[] posRadBuf = new float[MAX_LIGHTS * 4];
    private final float[] colBuf = new float[MAX_LIGHTS * 3];
    private int activeCount = 0;

    private int lastCenterCx = Integer.MIN_VALUE;
    private int lastCenterCz = Integer.MIN_VALUE;
    private int lastSpan = -1;
    private int tickCounter = 0;
    private boolean dirty = true;

    public void markDirty() {
        dirty = true;
    }

    public void updateBlockLights(ClientLevel level, int playerChunkX, int playerChunkZ, Vec3 playerPos) {
        int span = Math.max(2, VoxelRayConfig.CLIENT.dynamicLightChunkRadius.get());
        boolean moved = (playerChunkX != lastCenterCx) || (playerChunkZ != lastCenterCz) || (span != lastSpan);
        if (!moved && !dirty && (++tickCounter % 8 != 0)) {
            return;
        }

        lastCenterCx = playerChunkX;
        lastCenterCz = playerChunkZ;
        lastSpan = span;
        dirty = false;
        cachedBlockLights.clear();

        int halfLow = span / 2;
        int minCx = playerChunkX - halfLow;
        int maxCx = minCx + span - 1;
        int minCz = playerChunkZ - halfLow;
        int maxCz = minCz + span - 1;

        int minY = Math.max(level.getMinBuildHeight(), (int) Math.floor(playerPos.y) - 24);
        int maxY = Math.min(level.getMaxBuildHeight() - 1, (int) Math.floor(playerPos.y) + 24);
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
                                float wyf = wy + 0.5f;
                                float wz = baseZ + lz + 0.5f;
                                double dx = wx - playerPos.x;
                                double dy = wyf - playerPos.y;
                                double dz = wz - playerPos.z;
                                double d2 = dx * dx + dy * dy + dz * dz;
                                float radius = Math.max(3.5f, emit * 1.15f);
                                classifyBlockColor(st, rgb);
                                cachedBlockLights.add(new LightEntry(wx, wyf, wz, radius, rgb[0], rgb[1], rgb[2], d2));
                            }
                        }
                    }
                }
            }
        }
    }

    public int prepareFrameLights(ClientLevel level, Vec3 camPos, float partialTick) {
        List<LightEntry> all = new ArrayList<>(cachedBlockLights.size() + 8);
        for (LightEntry e : cachedBlockLights) {
            double dx = e.x - camPos.x;
            double dy = e.y - camPos.y;
            double dz = e.z - camPos.z;
            all.add(new LightEntry(e.x, e.y, e.z, e.radius, e.r, e.g, e.b, dx * dx + dy * dy + dz * dz));
        }

        // Also include dynamic light-emitting entities & held light items (torches, lanterns, lava buckets, etc.)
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
                float radius = Math.max(4.0f, emit * 1.10f);
                all.add(new LightEntry(
                        (float) p.x, (float) (p.y + ent.getBbHeight() * 0.65f), (float) p.z,
                        radius, rgb[0], rgb[1], rgb[2], d2));
            }
        }

        all.sort(Comparator.comparingDouble(l -> l.distSqr));
        activeCount = Math.min(MAX_LIGHTS, all.size());
        for (int i = 0; i < activeCount; i++) {
            LightEntry l = all.get(i);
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
            rgb[0] = 1.0f; rgb[1] = 0.58f; rgb[2] = 0.20f;
            return 13;
        }
        String id = BuiltInRegistries.ENTITY_TYPE.getKey(ent.getType()).getPath();
        if (id.contains("blaze") || id.contains("magma")) {
            rgb[0] = 1.0f; rgb[1] = 0.62f; rgb[2] = 0.22f;
            return 12;
        }
        if (id.contains("glow_squid") || id.contains("allay")) {
            rgb[0] = 0.35f; rgb[1] = 0.95f; rgb[2] = 1.0f;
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
            rgb[0] = 1.0f; rgb[1] = 0.52f; rgb[2] = 0.16f;
            return 14;
        }
        if (item == Items.GLOW_INK_SAC || item == Items.PRISMARINE_CRYSTALS) {
            rgb[0] = 0.40f; rgb[1] = 0.95f; rgb[2] = 1.0f;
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
            rgb[0] = 0.28f; rgb[1] = 0.88f; rgb[2] = 1.0f; // Soul cyan
        } else if (path.contains("sea_lantern") || path.contains("conduit") || path.contains("prismarine")) {
            rgb[0] = 0.55f; rgb[1] = 0.94f; rgb[2] = 1.0f; // Aqua sea glow
        } else if (path.contains("redstone")) {
            rgb[0] = 1.0f; rgb[1] = 0.24f; rgb[2] = 0.18f; // Crimson redstone
        } else if (path.contains("amethyst") || path.contains("crying_obsidian") || path.contains("portal") || path.contains("end_rod")) {
            rgb[0] = 0.84f; rgb[1] = 0.58f; rgb[2] = 1.0f; // Violet/end glow
        } else if (path.contains("verdant_froglight") || path.contains("glow_lichen")) {
            rgb[0] = 0.58f; rgb[1] = 1.0f; rgb[2] = 0.65f; // Soft emerald glow
        } else if (b == Blocks.LAVA || path.contains("magma") || path.contains("campfire") || path.contains("fire")) {
            rgb[0] = 1.0f; rgb[1] = 0.48f; rgb[2] = 0.14f; // Deep fiery orange
        } else {
            // Torches, lanterns, glowstone, shroomlight, jack-o-lantern, candles: warm golden amber
            rgb[0] = 1.0f; rgb[1] = 0.74f; rgb[2] = 0.36f;
        }
    }

    public float[] getPosRadBuffer() { return posRadBuf; }
    public float[] getColBuffer() { return colBuf; }
    public int getActiveCount() { return activeCount; }

    public void clear() {
        cachedBlockLights.clear();
        activeCount = 0;
        lastCenterCx = lastCenterCz = Integer.MIN_VALUE;
        dirty = true;
    }
}
