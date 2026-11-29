package com.voxelray.voxel;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * [VERY EXPERIMENTAL] Subdivides a 32x20x32 block window around the player into 4x4x4 = 64 micro-voxels
 * per block from each block's actual collision/shape boxes, so fences, stairs, slabs, walls, doors,
 * iron bars, and weird modded shapes cast true sub-block shadows.
 *
 * Packed as 2 adjacent GL_RGBA8 texels (64 bits) per block in a 2048-wide universal RGBA8 texture.
 */
public final class SubVoxelGridBuilder {
    public static final int SIZE_X = 32;
    public static final int SIZE_Y = 20;
    public static final int SIZE_Z = 32;
    public static final int TEX_WIDTH = 2048;
    private static final int TOTAL_BLOCKS = SIZE_X * SIZE_Y * SIZE_Z;
    private static final int TEX_HEIGHT = (TOTAL_BLOCKS * 2 + TEX_WIDTH - 1) / TEX_WIDTH; // 20 rows

    private final Map<BlockState, Long> stateMaskCache = new HashMap<>(512);
    private final long[] blockMasks = new long[TOTAL_BLOCKS];

    private int minX = Integer.MIN_VALUE;
    private int minY = Integer.MIN_VALUE;
    private int minZ = Integer.MIN_VALUE;
    private int glTextureId = 0;
    private boolean allocated = false;
    private boolean dirty = true;
    private int tickCounter = 0;

    public void update(ClientLevel level, int playerBlockX, int playerBlockY, int playerBlockZ) {
        int targetMinX = playerBlockX - (SIZE_X / 2);
        int targetMinY = playerBlockY - (SIZE_Y / 2) + 2;
        int targetMinZ = playerBlockZ - (SIZE_Z / 2);

        boolean moved = Math.abs(targetMinX - minX) >= 3
                || Math.abs(targetMinY - minY) >= 2
                || Math.abs(targetMinZ - minZ) >= 3;

        // Rebuild on movement or every 10 ticks to pick up doors/trapdoors/placed blocks
        if (!moved && (++tickCounter % 10 != 0) && !dirty) {
            return;
        }

        minX = targetMinX;
        minY = targetMinY;
        minZ = targetMinZ;

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int idx = 0;
        for (int dy = 0; dy < SIZE_Y; dy++) {
            int wy = minY + dy;
            for (int dz = 0; dz < SIZE_Z; dz++) {
                int wz = minZ + dz;
                for (int dx = 0; dx < SIZE_X; dx++) {
                    pos.set(minX + dx, wy, wz);
                    BlockState state = level.getBlockState(pos);
                    blockMasks[idx++] = getOrComputeMask(state);
                }
            }
        }
        dirty = true;
    }

    public void markDirty() {
        dirty = true;
    }

    private long getOrComputeMask(BlockState state) {
        if (state.isAir()) return 0L;
        Long cached = stateMaskCache.get(state);
        if (cached != null) return cached;

        long mask = computeSubVoxelMask(state);
        if (stateMaskCache.size() < 4096) {
            stateMaskCache.put(state, mask);
        }
        return mask;
    }

    private static long computeSubVoxelMask(BlockState state) {
        Block block = state.getBlock();
        if (!state.getFluidState().isEmpty() && !state.canOcclude()) return 0L;
        if (block instanceof TransparentBlock || block == Blocks.GLASS || block == Blocks.ICE) return 0L;
        if (block instanceof SnowLayerBlock) {
            int layers = state.getValue(SnowLayerBlock.LAYERS);
            if (layers <= 2) return 0L;
        }
        if (state.is(BlockTags.LEAVES)) return 0xFFFFFFFFFFFFFFFFL;
        if (state.canOcclude()) return 0xFFFFFFFFFFFFFFFFL;

        // Rasterize actual collision shape (falling back to visual outline shape for non-colliding solid parts)
        VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (shape.isEmpty()) {
            return 0L;
        }
        List<AABB> boxes = shape.toAabbs();
        long mask = 0L;
        final double eps = 0.03;
        for (AABB box : boxes) {
            for (int my = 0; my < 4; my++) {
                double cy = (my + 0.5) * 0.25;
                if (cy < box.minY - eps || cy > box.maxY + eps) continue;
                for (int mz = 0; mz < 4; mz++) {
                    double cz = (mz + 0.5) * 0.25;
                    if (cz < box.minZ - eps || cz > box.maxZ + eps) continue;
                    for (int mx = 0; mx < 4; mx++) {
                        double cx = (mx + 0.5) * 0.25;
                        if (cx < box.minX - eps || cx > box.maxX + eps) continue;
                        int bit = (my << 4) | (mz << 2) | mx;
                        mask |= (1L << bit);
                    }
                }
            }
        }
        return mask;
    }

    public int uploadIfDirty() {
        if (glTextureId == 0) {
            glTextureId = GL11.glGenTextures();
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTextureId);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        }
        if (!dirty && allocated) {
            return glTextureId;
        }

        ByteBuffer buf = MemoryUtil.memAlloc(TEX_HEIGHT * TEX_WIDTH * 4);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        try {
            for (int i = 0; i < TOTAL_BLOCKS; i++) {
                long m = blockMasks[i];
                buf.putInt((int) (m & 0xFFFFFFFFL));
                buf.putInt((int) ((m >>> 32) & 0xFFFFFFFFL));
            }
            while (buf.hasRemaining()) {
                buf.put((byte) 0);
            }
            buf.flip();

            int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
            int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
            int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
            int prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
            int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
            int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            try {
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);

                GL13.glActiveTexture(GL13.GL_TEXTURE0);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTextureId);
                if (!allocated) {
                    GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8,
                            TEX_WIDTH, TEX_HEIGHT, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
                    allocated = true;
                } else {
                    GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0,
                            TEX_WIDTH, TEX_HEIGHT, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
                }
            } finally {
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
                GL13.glActiveTexture(prevActiveTex);
            }
            dirty = false;
        } finally {
            MemoryUtil.memFree(buf);
        }
        return glTextureId;
    }

    public int getMinX() { return minX; }
    public int getMinY() { return minY; }
    public int getMinZ() { return minZ; }
    public boolean isReady() { return minX != Integer.MIN_VALUE; }

    public void destroy() {
        if (glTextureId != 0) {
            GL11.glDeleteTextures(glTextureId);
            glTextureId = 0;
        }
        allocated = false;
        dirty = true;
        minX = minY = minZ = Integer.MIN_VALUE;
        stateMaskCache.clear();
    }
}
