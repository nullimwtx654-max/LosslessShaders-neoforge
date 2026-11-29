package com.voxelray.render;

import com.voxelray.VoxelRayMod;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

/**
 * Manages GLSL 330 core shader programs, RGBA8 shadow FBO, 1x1 smooth shadow-adaptation FBOs,
 * and scene copy FBO for VoxelRay (OpenLTW / Mali-G615 safe).
 */
public final class VoxelRayShaderProgram {
    public static final int MAX_MODEL_PARTS = 64;
    public static final int MAX_COMPLEX_BOXES = 48;

    private static final String FULLSCREEN_VERT = """
            #version 330 core
            layout(location = 0) in vec2 aPos;
            out vec2 vUv;
            void main() {
                vUv = aPos * 0.5 + 0.5;
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
            """;

    private static final String RAY_SHADOW_FRAG = """
            #version 330 core
            precision highp float;
            precision highp int;
            in vec2 vUv;
            out vec4 outShadow;

            uniform highp sampler2D u_SceneDepth;
            uniform highp sampler2D u_VoxelTree;
            uniform sampler2D u_SubVoxelGrid;
            uniform int u_EnableSubBlockVoxels;
            uniform ivec3 u_SubGridMin;
            uniform mat4 u_InvProjView;
            uniform vec3 u_CameraPos;
            uniform vec3 u_SunDir;
            uniform int u_PerAreaSun;
            uniform ivec3 u_GridMinBlock;
            uniform int u_GridDiameter;
            uniform int u_SectionHeight;
            uniform int u_MaxSteps;
            uniform int u_EnableDistanceFog;
            uniform float u_FogDistanceBlocks;
            uniform int u_IsNight;
            uniform int u_EarlyRayStop;
            uniform sampler2D u_RayGlassGrid;
            uniform int u_HasRayGlassGrid;
            uniform ivec3 u_RayGlassMin;

            // Experimental: Sun-targeted 3D posed model parts (oriented boxes: center, halfExtents, yawCos/yawSin/pitchSin/pitchCos)
            uniform int u_ModelPartCount;
            uniform vec3 u_ModelCenter[64];
            uniform vec3 u_ModelHalf[64];
            uniform vec2 u_ModelRot[64]; // (cosYaw, sinYaw)

            // Experimental (Non-Recommended): Targeted sub-voxel boxes for weird-shaped blocks
            uniform int u_SubBoxCount;
            uniform vec3 u_SubBoxMin[48];
            uniform vec3 u_SubBoxMax[48];
            // Debug mode uniforms
            uniform int u_DebugVoxelView;
            uniform int u_RayLockActive;
            uniform vec3 u_LockedCamPos;
            uniform mat4 u_LockedProjView;

            uint fetchU32(int idx32) {
                vec4 t = texelFetch(u_VoxelTree, ivec2(idx32 & 2047, idx32 >> 11), 0);
                uvec4 b = uvec4(t * 255.0 + 0.5);
                return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
            }

            uvec2 fetchNode(int index) {
                int base = index << 1;
                return uvec2(fetchU32(base), fetchU32(base + 1));
            }

            uint fetchSubU32(int idx32) {
                vec4 t = texelFetch(u_SubVoxelGrid, ivec2(idx32 & 2047, idx32 >> 11), 0);
                uvec4 b = uvec4(t * 255.0 + 0.5);
                return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
            }

            bool isSubVoxelOccupied(ivec3 microCell) {
                ivec3 blk = microCell >> 2;
                ivec3 rel = blk - u_SubGridMin;
                if (rel.x < 0 || rel.x >= 32 || rel.y < 0 || rel.y >= 20 || rel.z < 0 || rel.z >= 32) {
                    return false;
                }
                int bIdx = (rel.y * 32 + rel.z) * 32 + rel.x;
                int base = bIdx << 1;
                uvec2 mask = uvec2(fetchSubU32(base), fetchSubU32(base + 1));
                if (mask.x == 0u && mask.y == 0u) return false;
                ivec3 sub = microCell & 3;
                int bit = (sub.y << 4) | (sub.z << 2) | sub.x;
                return (bit < 32) ? (((mask.x >> uint(bit)) & 1u) != 0u)
                                  : (((mask.y >> uint(bit - 32)) & 1u) != 0u);
            }

            bool testBit64(uvec2 mask, int bit) {
                if (bit < 32) {
                    return ((mask.x >> uint(bit)) & 1u) != 0u;
                }
                return ((mask.y >> uint(bit - 32)) & 1u) != 0u;
            }

            int popcount32(uint v) {
                v = v - ((v >> 1u) & 0x55555555u);
                v = (v & 0x33333333u) + ((v >> 2u) & 0x33333333u);
                return int((((v + (v >> 4u)) & 0x0F0F0F0Fu) * 0x01010101u) >> 24u);
            }

            int popcountBelow(uvec2 mask, int bit) {
                if (bit == 0) return 0;
                if (bit < 32) {
                    uint m = (1u << uint(bit)) - 1u;
                    return popcount32(mask.x & m);
                }
                int low = popcount32(mask.x);
                int hiBit = bit - 32;
                uint m = (hiBit == 32) ? 0xFFFFFFFFu : ((1u << uint(hiBit)) - 1u);
                return low + popcount32(mask.y & m);
            }

            vec4 fetchRayGlass(ivec3 worldBlock) {
                if (u_HasRayGlassGrid == 0) return vec4(0.0);
                ivec3 rel = worldBlock - u_RayGlassMin;
                if (rel.x < 0 || rel.x >= 64 || rel.y < 0 || rel.y >= 32 || rel.z < 0 || rel.z >= 64) {
                    return vec4(0.0);
                }
                int idx = (rel.y * 64 + rel.z) * 64 + rel.x;
                return texelFetch(u_RayGlassGrid, ivec2(idx & 2047, idx >> 11), 0);
            }

            bool isVoxelOccupied(ivec3 worldBlock) {
                ivec3 rel = worldBlock - u_GridMinBlock;
                ivec3 sec = rel >> 4;
                if (sec.x < 0 || sec.x >= u_GridDiameter ||
                    sec.z < 0 || sec.z >= u_GridDiameter ||
                    sec.y < 0 || sec.y >= u_SectionHeight) {
                    return false;
                }
                int dirIdx = (sec.y * u_GridDiameter + sec.z) * u_GridDiameter + sec.x;
                uint leafBase = fetchNode(dirIdx).x;
                if (leafBase == 0xFFFFFFFFu) {
                    return false;
                }

                ivec3 local = rel & 15;
                ivec3 c = local >> 2;
                int cBit = (c.y << 4) | (c.z << 2) | c.x;
                uvec2 coarse = fetchNode(int(leafBase));
                if (!testBit64(coarse, cBit)) {
                    return false;
                }

                int leafSlot = int(leafBase) + 1 + popcountBelow(coarse, cBit);
                uvec2 leaf = fetchNode(leafSlot);
                ivec3 l = local & 3;
                int lBit = (l.y << 4) | (l.z << 2) | l.x;
                return testBit64(leaf, lBit);
            }

            bool intersectAABB(vec3 ro, vec3 rd, vec3 bmin, vec3 bmax, float maxDist) {
                vec3 inv = 1.0 / mix(rd, vec3(1e-5), lessThan(abs(rd), vec3(1e-5)));
                vec3 t0 = (bmin - ro) * inv;
                vec3 t1 = (bmax - ro) * inv;
                vec3 tmin = min(t0, t1);
                vec3 tmax = max(t0, t1);
                float tNear = max(max(tmin.x, tmin.y), tmin.z);
                float tFar = min(min(tmax.x, tmax.y), tmax.z);
                return tFar >= max(tNear, 0.001) && tNear < maxDist;
            }

            // Tests if a sun ray passes through an oriented 3D model part (yaw-rotated box)
            bool intersectOrientedModelPart(vec3 ro, vec3 rd, vec3 center, vec3 halfExt, vec2 rot) {
                vec3 rel = ro - center;
                float c = rot.x;
                float s = rot.y;
                // Rotate ray origin & direction into the model part's local space
                vec3 lro = vec3(rel.x * c + rel.z * s, rel.y, -rel.x * s + rel.z * c);
                vec3 lrd = vec3(rd.x * c + rd.z * s, rd.y, -rd.x * s + rd.z * c);
                return intersectAABB(lro, lrd, -halfExt, halfExt, 28.0);
            }

            void main() {
                float depth = texture(u_SceneDepth, vUv).r;
                // Skip sky (depth >= 0.9999) AND first-person hand / held items (depth < 0.08)
                if (depth >= 0.9999 || depth < 0.08) {
                    outShadow = vec4(1.0, 0.0, 1.0, 1.0);
                    return;
                }

                vec4 ndc = vec4(vUv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
                vec4 worldRel = u_InvProjView * ndc;
                if (abs(worldRel.w) < 1e-5) {
                    outShadow = vec4(1.0, 0.0, clamp(depth, 0.0, 1.0), 0.0);
                    return;
                }
                worldRel.xyz /= worldRel.w;
                vec3 worldPos = worldRel.xyz + u_CameraPos;

                vec3 dpdx = dFdx(worldPos);
                vec3 dpdy = dFdy(worldPos);
                float camDist = length(worldRel.xyz);

                // Ignore anything deep inside the fog (zero shadow work + zero far flickering!)
                float fogFade = 1.0;
                if (u_EnableDistanceFog == 1) {
                    if (camDist >= u_FogDistanceBlocks * 0.96) {
                        outShadow = vec4(1.0, 0.0, clamp(depth, 0.0, 1.0), 0.0);
                        return;
                    }
                    fogFade = 1.0 - smoothstep(u_FogDistanceBlocks * 0.62, u_FogDistanceBlocks * 0.96, camDist);
                }
                // Detect thin non-block foliage (tall grass, ferns, vines, flowers) where depth jumps sharply
                // across downscaled 2x2/3x3/4x4 blocks: ignore their noisy cross-quad normals so they don't
                // cause false self-shadowing or blurry halos in jungles/forests.
                float gradThreshold = 0.35 + camDist * 0.055;
                bool isThinFoliage = (length(dpdx) > gradThreshold) || (length(dpdy) > gradThreshold);
                vec3 normal = vec3(0.0, 1.0, 0.0);
                if (!isThinFoliage) {
                    vec3 rawN = cross(dpdx, dpdy);
                    float nLen = length(rawN);
                    if (nLen > 1e-5) {
                        vec3 candN = rawN / nLen;
                        if (dot(candN, -worldRel.xyz) < 0.0) {
                            candN = -candN;
                        }
                        float maxAxis = max(abs(candN.x), max(abs(candN.y), abs(candN.z)));
                        if (maxAxis < 0.88) {
                            isThinFoliage = true;
                        } else {
                            normal = candN;
                        }
                    }
                }

                vec3 dir;
                if (u_PerAreaSun == 1) {
                    vec2 areaOriginXZ = floor(worldPos.xz / 512.0) * 512.0 + 256.0;
                    vec3 areaSunPos = vec3(areaOriginXZ.x, 64.0, areaOriginXZ.y) + normalize(u_SunDir) * 600.0;
                    dir = normalize(areaSunPos - worldPos);
                } else {
                    dir = normalize(u_SunDir);
                }
                float ndotl = dot(normal, dir);

                // Ray state: 1.0 = unobstructed sunlight, 0.0 = attenuated/shadowed (non-stackable)
                // Thin non-block foliage (grass/ferns/vines) skips back-face cutoff so cross-quads never turn dark/blurry
                vec3 viewDir = worldRel.xyz / max(camDist, 1e-4);
                ivec3 selfBlock = ivec3(floor(worldPos - normal * 0.04));
                ivec3 behindBlock = ivec3(floor(worldPos + viewDir * 0.06));
                ivec3 frontBlock = ivec3(floor(worldPos - viewDir * 0.06));
                bool isSelfGlass = (u_HasRayGlassGrid == 1) && (
                    fetchRayGlass(selfBlock).a > 0.25 ||
                    fetchRayGlass(behindBlock).a > 0.25 ||
                    fetchRayGlass(frontBlock).a > 0.25
                );
                if (isSelfGlass) {
                    if (fetchRayGlass(behindBlock).a > 0.25) selfBlock = behindBlock;
                    else if (fetchRayGlass(frontBlock).a > 0.25) selfBlock = frontBlock;
                }

                float shadowVal = 1.0;
                if (u_IsNight == 1) {
                    // Nighttime: no sun, skip sun shadow tracing completely!
                    shadowVal = 1.0;
                } else if (!isThinFoliage && !isSelfGlass && ndotl <= 0.04) {
                    shadowVal = 0.0;
                } else {
                    float distBias = 0.06 + camDist * 0.002;
                    ivec3 startCell = selfBlock;
                    vec3 origRayPos = worldPos + normal * 0.025 + dir * 0.015;
                    // For glass / colored transparent blocks, trace from block center toward sun so ALL sides are lit when sunlit!
                    vec3 rayPos = isSelfGlass
                        ? (vec3(selfBlock) + vec3(0.5) + dir * 0.65)
                        : (worldPos + normal * distBias + dir * distBias);
                    ivec3 stepSign = ivec3(greaterThanEqual(dir, vec3(0.0))) * 2 - 1;
                    vec3 safeDir = mix(dir, vec3(stepSign) * 1e-5, lessThan(abs(dir), vec3(1e-5)));
                    vec3 invDir = 1.0 / safeDir;

                    // [VERY EXPERIMENTAL] Near-field 4x4x4 micro-voxel DDA (0.25-block resolution!)
                    bool hitMicro = false;
                    if (u_EnableSubBlockVoxels == 1) {
                        vec3 mPos = (worldPos + normal * 0.08 + dir * 0.06) * 4.0;
                        ivec3 mStart = ivec3(floor((worldPos - normal * 0.03) * 4.0));
                        ivec3 mCell = ivec3(floor(mPos));
                        ivec3 mMin = u_SubGridMin * 4;
                        ivec3 mMax = (u_SubGridMin + ivec3(32, 20, 32)) * 4;
                        bool startedInMicro = all(greaterThanEqual(mCell, mMin)) && all(lessThan(mCell, mMax));

                        if (startedInMicro) {
                            ivec3 mStep = stepSign;
                            vec3 mNext = vec3(mCell + max(mStep, ivec3(0)));
                            vec3 mTMax = (mNext - mPos) * invDir;
                            vec3 mTDelta = abs(invDir);

                            for (int mi = 0; mi < 96; mi++) {
                                if (any(lessThan(mCell, mMin)) || any(greaterThanEqual(mCell, mMax))) {
                                    break;
                                }
                                if ((mi > 0 || mCell != mStart) && isSubVoxelOccupied(mCell)) {
                                    shadowVal = 0.0;
                                    hitMicro = true;
                                    break;
                                }
                                if (mTMax.x < mTMax.y && mTMax.x < mTMax.z) {
                                    mCell.x += mStep.x;
                                    mTMax.x += mTDelta.x;
                                } else if (mTMax.y < mTMax.z) {
                                    mCell.y += mStep.y;
                                    mTMax.y += mTDelta.y;
                                } else {
                                    mCell.z += mStep.z;
                                    mTMax.z += mTDelta.z;
                                }
                            }
                            if (!hitMicro) {
                                rayPos = vec3(mCell) * 0.25 + vec3(0.125);
                                startCell = ivec3(floor(rayPos));
                            }
                        }
                    }

                    ivec3 gridMaxBlock = u_GridMinBlock + ivec3(u_GridDiameter * 16, u_SectionHeight * 16, u_GridDiameter * 16);

                    ivec3 cell = ivec3(floor(rayPos));
                    ivec3 stepDir = stepSign;
                    vec3 nextBoundary = vec3(cell + max(stepDir, ivec3(0)));
                    vec3 tMax = (nextBoundary - rayPos) * invDir;
                    vec3 tDelta = abs(invDir);

                    for (int i = 0; !hitMicro && i < u_MaxSteps; i++) {
                        if (any(lessThan(cell, u_GridMinBlock)) || any(greaterThanEqual(cell, gridMaxBlock))) {
                            break;
                        }
                        if ((i > 0 || cell != startCell) && isVoxelOccupied(cell)) {
                            shadowVal = 0.0;
                            break;
                        }
                        if (tMax.x < tMax.y && tMax.x < tMax.z) {
                            cell.x += stepDir.x;
                            tMax.x += tDelta.x;
                        } else if (tMax.y < tMax.z) {
                            cell.y += stepDir.y;
                            tMax.y += tDelta.y;
                        } else {
                            cell.z += stepDir.z;
                            tMax.z += tDelta.z;
                        }
                    }

                    // Experimental: Sun rays passing through posed 3D player/entity model parts & held items
                    if ((u_EarlyRayStop == 0 || shadowVal > 0.5) && u_ModelPartCount > 0) {
                        for (int m = 0; m < u_ModelPartCount; m++) {
                            if (intersectOrientedModelPart(origRayPos, dir, u_ModelCenter[m], u_ModelHalf[m], u_ModelRot[m])) {
                                if (u_EarlyRayStop == 1) {
                                    shadowVal = 0.0;
                                    break;
                                } else {
                                    shadowVal *= 0.25;
                                }
                            }
                        }
                    }

                    // Experimental (Non-Recommended): Targeted sun rays for weird-shaped sub-voxel blocks
                    if ((u_EarlyRayStop == 0 || shadowVal > 0.5) && u_SubBoxCount > 0) {
                        for (int b = 0; b < u_SubBoxCount; b++) {
                            if (intersectAABB(origRayPos, dir, u_SubBoxMin[b], u_SubBoxMax[b], 20.0)) {
                                if (u_EarlyRayStop == 1) {
                                    shadowVal = 0.0;
                                    break;
                                } else {
                                    shadowVal *= 0.25;
                                }
                            }
                        }
                    }
                }
                // If /debug ray lock is active, only apply shadows inside the locked 2nd camera's frustum!
                float debugViz = 0.0;
                if (u_RayLockActive == 1) {
                    vec4 lc = u_LockedProjView * vec4(worldPos - u_LockedCamPos, 1.0);
                    bool inLock = (lc.w > 0.05)
                        && (abs(lc.x) <= lc.w)
                        && (abs(lc.y) <= lc.w)
                        && (lc.z >= -lc.w && lc.z <= lc.w);
                    if (!inLock) {
                        shadowVal = 1.0;
                    } else {
                        vec2 lndc = abs(lc.xy / lc.w);
                        if (max(lndc.x, lndc.y) > 0.96) {
                            debugViz = 0.85; // Cyan frustum border of locked camera
                        }
                    }
                }

                // Debug Voxelization Overlay: show 1x1 64-tree voxel cells & 4x4x4 micro-voxel cells in world space!
                if (u_DebugVoxelView == 1) {
                    ivec3 curBlk = ivec3(floor(worldPos - normal * 0.03));
                    bool occ = isVoxelOccupied(curBlk);
                    vec3 f1 = fract(worldPos);
                    float edge1 = min(min(min(f1.x, 1.0 - f1.x), min(f1.y, 1.0 - f1.y)), min(f1.z, 1.0 - f1.z));
                    if (occ) {
                        debugViz = (edge1 < 0.06) ? 1.0 : 0.45;
                    }
                    if (u_EnableSubBlockVoxels == 1) {
                        ivec3 curMicro = ivec3(floor((worldPos - normal * 0.02) * 4.0));
                        if (isSubVoxelOccupied(curMicro)) {
                            vec3 f4 = fract(worldPos * 4.0);
                            float edge4 = min(min(min(f4.x, 1.0 - f4.x), min(f4.y, 1.0 - f4.y)), min(f4.z, 1.0 - f4.z));
                            debugViz = (edge4 < 0.12) ? 0.95 : 0.65;
                        }
                    }
                }

                // r = shadow, g = surfaceType (1.0 = solid, 0.6 = thin foliage, 0.0 = sky/hand), b = depth,
                // a = upwardNormal (normal mode) OR debugViz (when debug voxel/raylock active)
                shadowVal = mix(1.0, shadowVal, fogFade);
                float surfMask = (isThinFoliage ? 0.6 : 1.0) * step(0.02, fogFade);
                float upMask = (u_DebugVoxelView == 1 || u_RayLockActive == 1) ? debugViz : (isThinFoliage ? 0.0 : clamp(normal.y, 0.0, 1.0));
                outShadow = vec4(shadowVal, surfMask, clamp(depth, 0.0, 1.0), upMask);
            }
            """;

    // [BETA / EXPERIMENTAL] Clean from-scratch raytraced dynamic lighting:
    // Uses camera-pulled safeOrigin (worldPos - viewDir * eps) -> ZERO dFdx/dFdy oscillation, ZERO horizontal stripes!
    // Outputs RGB = raytraced stacked light, A = occluded shadow ratio (cancels vanilla light ONLY behind real occluders!).
    private static final String DYN_LIGHT_FRAG = """
            #version 330 core
            precision highp float;
            precision highp int;
            in vec2 vUv;
            out vec4 outDynLight;

            uniform highp sampler2D u_SceneDepth;
            uniform highp sampler2D u_VoxelTree;
            uniform mat4 u_InvProjView;
            uniform vec3 u_CameraPos;
            uniform ivec3 u_GridMinBlock;
            uniform int u_GridDiameter;
            uniform int u_SectionHeight;
            uniform int u_EarlyRayStop;

            uniform highp sampler2D u_DynLightListTex;
            uniform int u_DynLightCount;
            uniform float u_DynAreaHalfBlocks;

            float unpackS16(float loNorm, float hiNorm, float rng) {
                float lo = floor(loNorm * 255.0 + 0.5);
                float hi = floor(hiNorm * 255.0 + 0.5);
                float iv = lo + hi * 256.0;
                return (iv / 65535.0) * (2.0 * rng) - rng;
            }

            float unpackU16(float loNorm, float hiNorm, float maxV) {
                float lo = floor(loNorm * 255.0 + 0.5);
                float hi = floor(hiNorm * 255.0 + 0.5);
                float iv = lo + hi * 256.0;
                return (iv / 65535.0) * maxV;
            }

            uint fetchU32(int idx32) {
                vec4 t = texelFetch(u_VoxelTree, ivec2(idx32 & 2047, idx32 >> 11), 0);
                uvec4 b = uvec4(t * 255.0 + 0.5);
                return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
            }

            uvec2 fetchNode(int index) {
                int base = index << 1;
                return uvec2(fetchU32(base), fetchU32(base + 1));
            }

            bool testBit64(uvec2 mask, int bit) {
                if (bit < 32) return ((mask.x >> uint(bit)) & 1u) != 0u;
                return ((mask.y >> uint(bit - 32)) & 1u) != 0u;
            }

            int popcount32(uint v) {
                v = v - ((v >> 1u) & 0x55555555u);
                v = (v & 0x33333333u) + ((v >> 2u) & 0x33333333u);
                return int((((v + (v >> 4u)) & 0x0F0F0F0Fu) * 0x01010101u) >> 24u);
            }

            int popcountBelow(uvec2 mask, int bit) {
                if (bit == 0) return 0;
                if (bit < 32) {
                    uint m = (1u << uint(bit)) - 1u;
                    return popcount32(mask.x & m);
                }
                int low = popcount32(mask.x);
                int hiBit = bit - 32;
                uint m = (hiBit == 32) ? 0xFFFFFFFFu : ((1u << uint(hiBit)) - 1u);
                return low + popcount32(mask.y & m);
            }

            bool isVoxelOccupied(ivec3 worldBlock) {
                ivec3 rel = worldBlock - u_GridMinBlock;
                ivec3 sec = rel >> 4;
                if (sec.x < 0 || sec.x >= u_GridDiameter ||
                    sec.z < 0 || sec.z >= u_GridDiameter ||
                    sec.y < 0 || sec.y >= u_SectionHeight) {
                    return false;
                }
                int dirIdx = (sec.y * u_GridDiameter + sec.z) * u_GridDiameter + sec.x;
                uint leafBase = fetchNode(dirIdx).x;
                if (leafBase == 0xFFFFFFFFu) return false;
                ivec3 local = rel & 15;
                ivec3 c = local >> 2;
                int cBit = (c.y << 4) | (c.z << 2) | c.x;
                uvec2 coarse = fetchNode(int(leafBase));
                if (!testBit64(coarse, cBit)) return false;
                int leafSlot = int(leafBase) + 1 + popcountBelow(coarse, cBit);
                uvec2 leaf = fetchNode(leafSlot);
                ivec3 l = local & 3;
                int lBit = (l.y << 4) | (l.z << 2) | l.x;
                return testBit64(leaf, lBit);
            }

            void main() {
                float depth = texture(u_SceneDepth, vUv).r;
                if (depth >= 0.9999 || depth < 0.08 || u_DynLightCount <= 0) {
                    outDynLight = vec4(0.0, 0.0, 0.0, 0.0);
                    return;
                }
                vec4 ndc = vec4(vUv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
                vec4 worldRel = u_InvProjView * ndc;
                if (abs(worldRel.w) < 1e-5) {
                    outDynLight = vec4(0.0, 0.0, 0.0, 0.0);
                    return;
                }
                worldRel.xyz /= worldRel.w;
                float camDist = length(worldRel.xyz);
                vec3 viewDir = worldRel.xyz / max(camDist, 1e-4);
                vec3 worldPos = worldRel.xyz + u_CameraPos;

                float areaDist = max(abs(worldRel.x), abs(worldRel.z));
                float inArea = 1.0 - smoothstep(max(2.0, u_DynAreaHalfBlocks - 5.0), u_DynAreaHalfBlocks, areaDist);
                if (inArea <= 0.005) {
                    outDynLight = vec4(0.0, 0.0, 0.0, 0.0);
                    return;
                }

                // Pull ray origin strictly into OPEN AIR toward camera!
                // If Mali/OpenLTW depth quantization dips worldPos into the solid floor (y=63), nudge out along -viewDir
                // until guaranteed in open air — completely eliminates horizontal sawtooth floor-clipping stripes!
                vec3 safeOrigin = worldPos - viewDir * (0.08 + camDist * 0.003);
                for (int n = 0; n < 5; n++) {
                    if (!isVoxelOccupied(ivec3(floor(safeOrigin)))) break;
                    safeOrigin -= viewDir * 0.28;
                }
                // If standing right above a solid floor, keep a small vertical clearance so nearly-horizontal torch rays never graze the floor
                ivec3 origCell = ivec3(floor(safeOrigin));
                if (isVoxelOccupied(origCell - ivec3(0, 1, 0)) && fract(safeOrigin.y) < 0.18) {
                    safeOrigin.y = floor(safeOrigin.y) + 0.18;
                }
                ivec3 gridMaxBlock = u_GridMinBlock + ivec3(u_GridDiameter * 16, u_SectionHeight * 16, u_GridDiameter * 16);

                vec3 rayLight = vec3(0.0);
                float rawStrength = 0.0;
                float visStrength = 0.0;

                for (int li = 0; li < 24; li++) {
                    if (li >= u_DynLightCount) break;
                    int tx = li * 4;
                    vec4 t0 = texelFetch(u_DynLightListTex, ivec2(tx, 0), 0);
                    vec4 t1 = texelFetch(u_DynLightListTex, ivec2(tx + 1, 0), 0);
                    vec3 lCol = texelFetch(u_DynLightListTex, ivec2(tx + 2, 0), 0).rgb;
                    vec3 lRel = vec3(
                        unpackS16(t0.r, t0.g, 64.0),
                        unpackS16(t0.b, t0.a, 64.0),
                        unpackS16(t1.r, t1.g, 64.0)
                    );
                    float lRad = unpackU16(t1.b, t1.a, 32.0);
                    vec3 lPos = lRel + u_CameraPos;
                    vec3 toL = lPos - safeOrigin;
                    float dist = length(toL);
                    if (dist >= lRad || dist < 0.05) continue;

                    float atten = clamp(1.0 - dist / lRad, 0.0, 1.0);
                    float falloff = atten * atten;
                    rawStrength += falloff;

                    vec3 lDir = toL / dist;
                    ivec3 lightCell = ivec3(floor(lPos));
                    ivec3 cell = ivec3(floor(safeOrigin));
                    ivec3 stepDir = ivec3(greaterThanEqual(lDir, vec3(0.0))) * 2 - 1;
                    vec3 safeDir = mix(lDir, vec3(stepDir) * 1e-5, lessThan(abs(lDir), vec3(1e-5)));
                    vec3 invDir = 1.0 / safeDir;
                    vec3 tMax = (vec3(cell + max(stepDir, ivec3(0))) - safeOrigin) * invDir;
                    vec3 tDelta = abs(invDir);

                    float vis = 1.0;
                    float tCur = 0.0;
                    float maxT = dist - 0.18;
                    int maxSt = min(36, int(ceil(dist * 1.8)) + 2);
                    for (int s = 0; s < maxSt; s++) {
                        if (cell == lightCell || tCur >= maxT) break;
                        if (any(lessThan(cell, u_GridMinBlock)) || any(greaterThanEqual(cell, gridMaxBlock))) break;
                        if (tCur > 0.14 && isVoxelOccupied(cell)) {
                            if (u_EarlyRayStop == 1) {
                                vis = 0.0;
                                break;
                            } else {
                                vis *= 0.25;
                                if (vis < 0.05) { vis = 0.0; break; }
                            }
                        }
                        if (tMax.x < tMax.y && tMax.x < tMax.z) {
                            tCur = tMax.x;
                            cell.x += stepDir.x;
                            tMax.x += tDelta.x;
                        } else if (tMax.y < tMax.z) {
                            tCur = tMax.y;
                            cell.y += stepDir.y;
                            tMax.y += tDelta.y;
                        } else {
                            tCur = tMax.z;
                            cell.z += stepDir.z;
                            tMax.z += tDelta.z;
                        }
                    }

                    visStrength += falloff * vis;
                    if (vis > 0.01) {
                        rayLight += lCol * (falloff * vis);
                    }
                }

                // Occluded ratio: 0.0 outside light radii or when unobstructed; 1.0 ONLY when blocked by a real wall/block!
                float occluded = (rawStrength > 0.01)
                    ? clamp((rawStrength - visStrength) / rawStrength, 0.0, 1.0) * smoothstep(0.02, 0.18, rawStrength)
                    : 0.0;
                outDynLight = vec4(clamp(rayLight * 0.55 * inArea, 0.0, 1.0), occluded * inArea);
            }
            """;

    // Colored sunlight pass: tints & slightly dims sunlight rays passing through colored transparent blocks within 4 chunks
    private static final String COLORED_SUN_FRAG = """
            #version 330 core
            precision highp float;
            precision highp int;
            in vec2 vUv;
            out vec4 outColoredSun;

            uniform highp sampler2D u_SceneDepth;
            uniform highp sampler2D u_VoxelTree;
            uniform highp sampler2D u_ColoredGlassGrid;
            uniform ivec3 u_ColoredMin;
            uniform mat4 u_InvProjView;
            uniform vec3 u_CameraPos;
            uniform vec3 u_SunDir;
            uniform int u_PerAreaSun;
            uniform ivec3 u_GridMinBlock;
            uniform int u_GridDiameter;
            uniform int u_SectionHeight;

            uint fetchU32(int idx32) {
                vec4 t = texelFetch(u_VoxelTree, ivec2(idx32 & 2047, idx32 >> 11), 0);
                uvec4 b = uvec4(t * 255.0 + 0.5);
                return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
            }

            uvec2 fetchNode(int index) {
                int base = index << 1;
                return uvec2(fetchU32(base), fetchU32(base + 1));
            }

            bool testBit64(uvec2 mask, int bit) {
                if (bit < 32) return ((mask.x >> uint(bit)) & 1u) != 0u;
                return ((mask.y >> uint(bit - 32)) & 1u) != 0u;
            }

            int popcount32(uint v) {
                v = v - ((v >> 1u) & 0x55555555u);
                v = (v & 0x33333333u) + ((v >> 2u) & 0x33333333u);
                return int((((v + (v >> 4u)) & 0x0F0F0F0Fu) * 0x01010101u) >> 24u);
            }

            int popcountBelow(uvec2 mask, int bit) {
                if (bit == 0) return 0;
                if (bit < 32) {
                    uint m = (1u << uint(bit)) - 1u;
                    return popcount32(mask.x & m);
                }
                int low = popcount32(mask.x);
                int hiBit = bit - 32;
                uint m = (hiBit == 32) ? 0xFFFFFFFFu : ((1u << uint(hiBit)) - 1u);
                return low + popcount32(mask.y & m);
            }

            bool isVoxelOccupied(ivec3 worldBlock) {
                ivec3 rel = worldBlock - u_GridMinBlock;
                ivec3 sec = rel >> 4;
                if (sec.x < 0 || sec.x >= u_GridDiameter ||
                    sec.z < 0 || sec.z >= u_GridDiameter ||
                    sec.y < 0 || sec.y >= u_SectionHeight) {
                    return false;
                }
                int dirIdx = (sec.y * u_GridDiameter + sec.z) * u_GridDiameter + sec.x;
                uint leafBase = fetchNode(dirIdx).x;
                if (leafBase == 0xFFFFFFFFu) return false;
                ivec3 local = rel & 15;
                ivec3 c = local >> 2;
                int cBit = (c.y << 4) | (c.z << 2) | c.x;
                uvec2 coarse = fetchNode(int(leafBase));
                if (!testBit64(coarse, cBit)) return false;
                int leafSlot = int(leafBase) + 1 + popcountBelow(coarse, cBit);
                uvec2 leaf = fetchNode(leafSlot);
                ivec3 l = local & 3;
                int lBit = (l.y << 4) | (l.z << 2) | l.x;
                return testBit64(leaf, lBit);
            }

            vec4 fetchColoredGlass(ivec3 worldBlock) {
                ivec3 rel = worldBlock - u_ColoredMin;
                if (rel.x < 0 || rel.x >= 64 || rel.y < 0 || rel.y >= 32 || rel.z < 0 || rel.z >= 64) {
                    return vec4(0.0);
                }
                int idx = (rel.y * 64 + rel.z) * 64 + rel.x;
                return texelFetch(u_ColoredGlassGrid, ivec2(idx & 2047, idx >> 11), 0);
            }

            void main() {
                float depth = texture(u_SceneDepth, vUv).r;
                if (depth >= 0.9999 || depth < 0.08) {
                    outColoredSun = vec4(1.0, 1.0, 1.0, 0.0);
                    return;
                }
                vec4 ndc = vec4(vUv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
                vec4 worldRel = u_InvProjView * ndc;
                if (abs(worldRel.w) < 1e-5) {
                    outColoredSun = vec4(1.0, 1.0, 1.0, 0.0);
                    return;
                }
                worldRel.xyz /= worldRel.w;
                float camDist = length(worldRel.xyz);
                vec3 viewDir = worldRel.xyz / max(camDist, 1e-4);
                vec3 worldPos = worldRel.xyz + u_CameraPos;

                ivec3 surfaceBlockA = ivec3(floor(worldPos + viewDir * 0.06));
                ivec3 surfaceBlockB = ivec3(floor(worldPos - viewDir * 0.06));
                if (fetchColoredGlass(surfaceBlockA).a > 0.25 || fetchColoredGlass(surfaceBlockB).a > 0.25) {
                    outColoredSun = vec4(1.0, 1.0, 1.0, 0.0);
                    return;
                }

                vec3 dir;
                if (u_PerAreaSun == 1) {
                    vec2 areaOriginXZ = floor(worldPos.xz / 512.0) * 512.0 + 256.0;
                    vec3 areaSunPos = vec3(areaOriginXZ.x, 64.0, areaOriginXZ.y) + normalize(u_SunDir) * 600.0;
                    dir = normalize(areaSunPos - worldPos);
                } else {
                    dir = normalize(u_SunDir);
                }

                // Strictly view-independent ray origin along sun direction + open-air guard against depth quantization
                vec3 rPos = worldPos + vec3(0.0, 0.04, 0.0) + dir * 0.05;
                for (int n = 0; n < 4; n++) {
                    if (!isVoxelOccupied(ivec3(floor(rPos)))) break;
                    rPos += dir * 0.25;
                }
                ivec3 cell = ivec3(floor(rPos));
                ivec3 origCell = cell;
                ivec3 stepDir = ivec3(greaterThanEqual(dir, vec3(0.0))) * 2 - 1;
                vec3 safeDir = mix(dir, vec3(stepDir) * 1e-5, lessThan(abs(dir), vec3(1e-5)));
                vec3 invDir = 1.0 / safeDir;
                vec3 tMax = (vec3(cell + max(stepDir, ivec3(0))) - rPos) * invDir;
                vec3 tDelta = abs(invDir);

                ivec3 cMax = u_ColoredMin + ivec3(64, 32, 64);
                vec3 colorSum = vec3(0.0);
                float colorCount = 0.0;
                vec3 lastCol = vec3(-1.0);
                float tCur = 0.0;

                for (int s = 0; s < 56; s++) {
                    if (any(lessThan(cell, u_ColoredMin)) || any(greaterThanEqual(cell, cMax))) {
                        if (s > 0) break;
                    } else {
                        if (cell != origCell && tCur > 0.06 && isVoxelOccupied(cell)) {
                            colorCount = 0.0;
                            break;
                        }
                        vec4 cg = fetchColoredGlass(cell);
                        if (cg.a > 0.75) {
                            if (colorCount < 0.5 || length(cg.rgb - lastCol) > 0.12) {
                                colorSum += cg.rgb;
                                colorCount += 1.0;
                                lastCol = cg.rgb;
                            }
                        }
                    }
                    if (tMax.x < tMax.y && tMax.x < tMax.z) {
                        tCur = tMax.x;
                        cell.x += stepDir.x;
                        tMax.x += tDelta.x;
                    } else if (tMax.y < tMax.z) {
                        tCur = tMax.y;
                        cell.y += stepDir.y;
                        tMax.y += tDelta.y;
                    } else {
                        tCur = tMax.z;
                        cell.z += stepDir.z;
                        tMax.z += tDelta.z;
                    }
                }

                if (colorCount > 0.5) {
                    vec3 avgCol = colorSum / colorCount;
                    vec3 finalTint = mix(vec3(1.0), avgCol * 1.16, 0.78) * 0.86;
                    outColoredSun = vec4(clamp(finalTint, 0.0, 1.0), 1.0);
                } else {
                    outColoredSun = vec4(1.0, 1.0, 1.0, 0.0);
                }
            }
            """;

    private static final String ADAPT_FRAG = """
            #version 330 core
            precision highp float;
            precision highp int;
            in vec2 vUv;
            out vec4 outAdapt;

            uniform highp sampler2D u_ShadowMask;
            uniform sampler2D u_PrevAdapt;
            uniform int u_FirstFrame;

            void main() {
                float litCount = 0.0;
                float groundCount = 0.0;
                for (int y = 0; y < 6; y++) {
                    float fy = 0.08 + float(y) * (0.84 / 5.0);
                    for (int x = 0; x < 6; x++) {
                        float fx = 0.08 + float(x) * (0.84 / 5.0);
                        vec4 m = texture(u_ShadowMask, vec2(fx, fy));
                        if (m.g > 0.5) {
                            groundCount += 1.0;
                            if (m.r > 0.5) {
                                litCount += 1.0;
                            }
                        }
                    }
                }
                float litRatio = (groundCount > 0.5) ? (litCount / groundCount) : 1.0;
                float target = smoothstep(0.005, 0.08, litRatio);
                float prev = (u_FirstFrame == 1) ? target : texture(u_PrevAdapt, vec2(0.5)).r;
                float adapted = mix(prev, target, 0.06);
                outAdapt = vec4(adapted, litRatio, 0.0, 1.0);
            }
            """;

    private static final String COMPOSITE_GRADE_FRAG = """
            #version 330 core
            precision highp float;
            precision highp int;
            in vec2 vUv;
            out vec4 fragColor;

            uniform sampler2D u_SceneColor;
            uniform highp sampler2D u_ShadowMask;
            uniform sampler2D u_AdaptTex;
            uniform sampler2D u_DynLightTex;
            uniform int u_EnableDynamicLights;
            uniform sampler2D u_ColoredSunTex;
            uniform int u_HasColoredSun;
            uniform vec2 u_ShadowTexelSize;
            uniform vec2 u_ScreenTexelSize;

            // Dynamic biome + weather + time-of-day atmosphere
            uniform float u_ShadowStrength;
            uniform float u_AmbientBrightness;
            uniform float u_DayFactor;
            uniform float u_RainLevel;
            uniform vec3 u_DynamicLitTint;
            uniform vec3 u_DynamicShadowTint;
            uniform vec3 u_DynamicHazeColor;
            uniform vec2 u_SunScreenPos;
            uniform float u_SunVisible;

            // Fancy shader toggles
            uniform int u_SoftShadowBlur;
            uniform int u_EnableGodRays;
            uniform int u_EnableContactAo;
            uniform int u_EnableBloom;
            uniform int u_EnableAtmoHaze;
            uniform int u_EnableWetSheen;
            uniform int u_EnableSubtleDof;
            uniform int u_EnableVignette;
            uniform int u_EnableAces;
            uniform int u_DebugOverlayMode;

            uniform float u_Exposure;
            uniform float u_Contrast;
            uniform float u_Saturation;
            uniform float u_Vibrance;
            uniform float u_SunlitBrightness;
            uniform float u_ColorWarmth;

            vec3 acesFilmic(vec3 x) {
                return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
            }

            void main() {
                vec4 scene = texture(u_SceneColor, vUv);
                vec4 centerMask = texture(u_ShadowMask, vUv);
                vec3 color = scene.rgb;

                // Optional subtle distant horizon DOF softening (uses full-res screen texel size, never scales blurry!)
                if (u_EnableSubtleDof == 1 && centerMask.g > 0.85 && centerMask.b > 0.96) {
                    float dofAmt = smoothstep(0.96, 0.996, centerMask.b) * 0.40;
                    vec2 dStep = u_ScreenTexelSize * 1.5;
                    vec3 blurCol = (
                        texture(u_SceneColor, clamp(vUv + vec2( dStep.x,  dStep.y), vec2(0.001), vec2(0.999))).rgb +
                        texture(u_SceneColor, clamp(vUv + vec2(-dStep.x,  dStep.y), vec2(0.001), vec2(0.999))).rgb +
                        texture(u_SceneColor, clamp(vUv + vec2( dStep.x, -dStep.y), vec2(0.001), vec2(0.999))).rgb +
                        texture(u_SceneColor, clamp(vUv + vec2(-dStep.x, -dStep.y), vec2(0.001), vec2(0.999))).rgb
                    ) * 0.25;
                    color = mix(color, blurCol, dofAmt);
                }

                if (centerMask.g > 0.5) {
                    float adaptEnable = texture(u_AdaptTex, vec2(0.5)).r;
                    // Overcast rain softens direct sun shadows naturally
                    float weatherShadowMult = 1.0 - u_RainLevel * 0.60;
                    float effStrength = clamp(u_ShadowStrength * adaptEnable * weatherShadowMult, 0.0, 0.85);

                    vec2 offsets[4] = vec2[4](
                        vec2(-0.5, -0.5), vec2(0.5, -0.5),
                        vec2(-0.5,  0.5), vec2(0.5,  0.5)
                    );
                    float sumW = 0.0;
                    float sumS = 0.0;
                    float minS = 1.0;
                    float maxS = 0.0;
                    float depthDiffSum = 0.0;
                    for (int i = 0; i < 4; i++) {
                        vec2 suv = clamp(vUv + offsets[i] * u_ShadowTexelSize, vec2(0.001), vec2(0.999));
                        vec4 m = texture(u_ShadowMask, suv);
                        float dd = centerMask.b - m.b;
                        if (dd > 0.0025 && dd < 0.018 && m.g > 0.85) {
                            depthDiffSum += (dd - 0.0025);
                        }
                        float w = m.g * exp(-abs(dd) * 180.0);
                        sumS += m.r * w;
                        sumW += w;
                        minS = min(minS, m.r);
                        maxS = max(maxS, m.r);
                    }
                    float shadow = (sumW > 0.0001) ? (sumS / sumW) : centerMask.r;

                    // Optional edge-only blur where shadow and light meet (OFF by default)
                    if (u_SoftShadowBlur == 1 && (maxS - minS) > 0.12) {
                        float bSumS = 0.0;
                        float bSumW = 0.0;
                        for (int dy = -1; dy <= 1; dy++) {
                            for (int dx = -1; dx <= 1; dx++) {
                                vec2 buv = clamp(vUv + vec2(float(dx), float(dy)) * u_ShadowTexelSize * 1.35, vec2(0.001), vec2(0.999));
                                vec4 bm = texture(u_ShadowMask, buv);
                                float gw = (dx == 0 && dy == 0) ? 4.0 : ((dx == 0 || dy == 0) ? 2.0 : 1.0);
                                float dw = bm.g * exp(-abs(centerMask.b - bm.b) * 140.0) * gw;
                                bSumS += bm.r * dw;
                                bSumW += dw;
                            }
                        }
                        if (bSumW > 0.0001) {
                            shadow = bSumS / bSumW;
                        }
                    }

                    // Non-stackable contact AO in solid block corners/crevices (ignores thin grass/ferns/vines!)
                    float litMask = mix(1.0, shadow, u_DayFactor);
                    if (u_EnableContactAo == 1 && centerMask.g > 0.85) {
                        float ao = clamp(depthDiffSum * 16.0, 0.0, 0.24);
                        litMask = min(litMask, 1.0 - ao);
                    }

                    // Painterly Warm-Sun / Cool-Shadow art style:
                    // Luminous cool-tinted shadows + noticeably brighter, warmer sunlit areas
                    vec3 shaded = color * u_DynamicShadowTint * (1.0 - effStrength);
                    float sunBoost = mix(1.0, u_SunlitBrightness, u_DayFactor * (1.0 - u_RainLevel * 0.7));
                    vec3 lit = color * u_DynamicLitTint * sunBoost;
                    if (u_HasColoredSun == 1 && u_DayFactor > 0.05) {
                        // Depth-aware 4-tap bilateral upsampling so colored light stays crisp & never makes weird far shapes!
                        vec3 csAcc = vec3(0.0);
                        float csA = 0.0;
                        float csW = 0.0;
                        for (int ci = 0; ci < 4; ci++) {
                            vec2 cuv = clamp(vUv + offsets[ci] * u_ShadowTexelSize, vec2(0.001), vec2(0.999));
                            vec4 cm = texture(u_ShadowMask, cuv);
                            float cw = cm.g * exp(-abs(centerMask.b - cm.b) * 220.0);
                            vec4 cTap = texture(u_ColoredSunTex, cuv);
                            csAcc += cTap.rgb * (cTap.a * cw);
                            csA += cTap.a * cw;
                            csW += cw;
                        }
                        if (csW > 0.0001 && csA > 0.001) {
                            vec3 cTint = csAcc / csA;
                            float cBlend = clamp(csA / csW, 0.0, 1.0);
                            lit = mix(lit, lit * cTint, cBlend);
                        }
                    }
                    color = mix(shaded, lit, litMask);

                    // Soft 8-tap golden bloom specifically on LIT areas (sun-kissed highlights glow, shadows stay crisp!)
                    if (u_EnableBloom == 1 && u_DayFactor > 0.05) {
                        vec3 bAcc = vec3(0.0);
                        vec2 b1 = u_ScreenTexelSize * 2.0;
                        vec2 b2 = u_ScreenTexelSize * 3.5;
                        vec2 bOffs[8] = vec2[8](
                            vec2( b1.x,  b1.y), vec2(-b1.x,  b1.y), vec2( b1.x, -b1.y), vec2(-b1.x, -b1.y),
                            vec2( b2.x,  0.0 ), vec2(-b2.x,  0.0 ), vec2( 0.0 ,  b2.y), vec2( 0.0 , -b2.y)
                        );
                        for (int bi = 0; bi < 8; bi++) {
                            vec2 buv = clamp(vUv + bOffs[bi], vec2(0.001), vec2(0.999));
                            vec4 bm = texture(u_ShadowMask, buv);
                            float tapLit = (bm.g > 0.5) ? smoothstep(0.35, 0.85, bm.r) : 0.25;
                            vec3 sc = texture(u_SceneColor, buv).rgb;
                            float lum = dot(sc, vec3(0.2126, 0.7152, 0.0722));
                            float hi = smoothstep(0.42, 0.92, lum);
                            bAcc += sc * (hi * tapLit) * ((bi < 4) ? 1.0 : 0.65);
                        }
                        float litBloomGate = mix(0.25, 1.0, litMask) * u_DayFactor * (1.0 - u_RainLevel * 0.65);
                        color += (bAcc * (1.0 / 6.6)) * u_DynamicLitTint * (0.24 * litBloomGate);
                    }

                    // [BETA] Clean raytraced Dynamic Light:
                    // Cancels vanilla flat light ONLY on pixels actually occluded behind walls/blocks (dlSample.a),
                    // and adds crisp stackable colored light on unobstructed pixels (zero dark boxes, zero ghost light!).
                    if (u_EnableDynamicLights == 1) {
                        vec4 dlSample = texture(u_DynLightTex, vUv);
                        vec3 dynLight = dlSample.rgb * 1.82;
                        float occluded = dlSample.a;
                        float sunInView = u_DayFactor * adaptEnable;
                        float sunInViewDim = mix(1.0, 0.16, sunInView);
                        float pixelSunDim = mix(1.0, 0.35, litMask * u_DayFactor);
                        float shadowCancel = occluded * (1.0 - sunInView * 0.88) * (1.0 - litMask * u_DayFactor * 0.88);
                        vec3 baseScene = color;
                        color = mix(color, color * 0.14, shadowCancel);
                        color += (baseScene * 1.05 + vec3(0.10)) * dynLight * (sunInViewDim * pixelSunDim);
                    }

                    // Fancy: Rain wetness specular sheen on upward-facing ground surfaces
                    if (u_EnableWetSheen == 1 && u_RainLevel > 0.05) {
                        float sheen = centerMask.a * u_RainLevel * 0.16 * (1.0 - smoothstep(0.85, 0.99, centerMask.b));
                        color = mix(color, u_DynamicHazeColor * 1.15, sheen);
                    }
                }

                // Fancy: Volumetric screen-space sun shafts (God Rays)
                if (u_EnableGodRays == 1 && u_SunVisible > 0.01 && u_RainLevel < 0.85) {
                    vec2 delta = (vUv - u_SunScreenPos) * (1.0 / 6.0);
                    vec2 rayUv = vUv;
                    float shaft = 0.0;
                    float decay = 1.0;
                    for (int i = 0; i < 6; i++) {
                        rayUv -= delta;
                        if (rayUv.x < 0.0 || rayUv.x > 1.0 || rayUv.y < 0.0 || rayUv.y > 1.0) break;
                        vec4 sm = texture(u_ShadowMask, rayUv);
                        // Sky pixels (g < 0.5) emit strong sun shafts; sunlit air emits mild scatter
                        float sampleEmit = (sm.g < 0.5) ? 1.0 : (sm.r * 0.12);
                        shaft += sampleEmit * decay;
                        decay *= 0.82;
                    }
                    float distToSun = length(vUv - u_SunScreenPos);
                    float radial = exp(-distToSun * 2.4) * u_SunVisible * (1.0 - u_RainLevel);
                    color += u_DynamicLitTint * (shaft * 0.045 * radial);
                }

                // Subtle specular sky-glare bloom on ultra-bright sky/sun/torch pixels
                if (u_EnableBloom == 1 && centerMask.g <= 0.5) {
                    vec2 bStep = u_ScreenTexelSize * 2.0;
                    vec3 bAcc = max(texture(u_SceneColor, clamp(vUv + bStep, vec2(0.001), vec2(0.999))).rgb - vec3(0.86), vec3(0.0))
                              + max(texture(u_SceneColor, clamp(vUv - bStep, vec2(0.001), vec2(0.999))).rgb - vec3(0.86), vec3(0.0));
                    color += bAcc * 0.12;
                }

                // Subtle far-only atmospheric haze (never washes out near/mid terrain!)
                if (u_EnableAtmoHaze == 1 && centerMask.g > 0.5) {
                    float distFactor = smoothstep(0.992, 0.9992, centerMask.b);
                    float hazeAmt = (0.14 + u_RainLevel * 0.16) * distFactor;
                    color = mix(color, u_DynamicHazeColor, hazeAmt);
                }

                color *= u_AmbientBrightness * u_Exposure;
                color = mix(color, max((color - 0.5) * u_Contrast + 0.5, vec3(0.0)), 0.65);

                if (u_EnableAces == 1) {
                    color = mix(color, acesFilmic(color * 1.08), 0.34);
                }
                // Subtle painterly split-tone: crisp warm golden highlights & cool luminous shadows
                float splitLuma = dot(color, vec3(0.2126, 0.7152, 0.0722));
                vec3 splitTint = mix(vec3(0.97, 0.99, 1.03), vec3(1.03, 1.01, 0.96), smoothstep(0.25, 0.75, splitLuma));
                color *= splitTint;
                // Feel Color Temperature shift (-0.40 cool/horror -> +0.40 warm/golden)
                vec3 tempShift = vec3(1.0 + u_ColorWarmth * 0.35, 1.0 + u_ColorWarmth * 0.06, 1.0 - u_ColorWarmth * 0.38);
                color *= clamp(tempShift, vec3(0.65), vec3(1.35));

                float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));
                float maxC = max(color.r, max(color.g, color.b));
                float minC = min(color.r, min(color.g, color.b));
                float satAmount = clamp(mix(1.0, u_Saturation, 0.85) + u_Vibrance * 0.55 * (1.0 - (maxC - minC)), 0.90, 1.45);
                color = mix(vec3(luma), color, satAmount);

                if (u_EnableVignette == 1) {
                    vec2 vc = vUv - vec2(0.5);
                    float vig = 1.0 - dot(vc, vc) * 0.55;
                    color *= clamp(vig, 0.72, 1.0);
                }

                // Debug Voxelization / Locked Frustum visual overlay
                if (u_DebugOverlayMode == 1 && centerMask.g > 0.5 && centerMask.a > 0.05) {
                    vec3 voxCol = (centerMask.a > 0.90) ? vec3(0.15, 1.0, 0.85)
                                : (centerMask.a > 0.75) ? vec3(0.10, 0.90, 1.0)
                                : (centerMask.a > 0.55) ? vec3(1.0, 0.35, 0.85)
                                : vec3(0.10, 0.75, 0.45);
                    color = mix(color, voxCol, (centerMask.a > 0.80) ? 0.72 : 0.32);
                }

                fragColor = vec4(clamp(color, 0.0, 1.0), scene.a);
            }
            """;


    private static final String DEBUG_LINE_VERT = """
            #version 330 core
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aColor;
            uniform mat4 u_ProjView;
            out vec3 vColor;
            void main() {
                vColor = aColor;
                gl_Position = u_ProjView * vec4(aPos, 1.0);
            }
            """;

    private static final String DEBUG_LINE_FRAG = """
            #version 330 core
            in vec3 vColor;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(vColor, 1.0);
            }
            """;

    private int emptyVao = 0;
    private int lineVao = 0;
    private int lineVbo = 0;
    private int lineProgram = 0;
    private int quadVbo = 0;
    private int rayProgram = 0;
    private int dynLightProgram = 0;
    private int coloredSunProgram = 0;
    private int adaptProgram = 0;
    private int compositeProgram = 0;

    private int shadowFbo = 0;
    private int shadowTex = 0;
    private int dynLightFbo = 0;
    private int dynLightTex = 0;
    private int coloredSunFbo = 0;
    private int coloredSunTex = 0;
    private int sceneCopyFbo = 0;
    private int sceneCopyTex = 0;

    private final int[] adaptFbo = new int[2];
    private final int[] adaptTex = new int[2];
    private int adaptIndex = 0;
    private boolean adaptInitialized = false;

    private int cachedWidth = -1;
    private int cachedHeight = -1;
    private int cachedShadowW = -1;
    private int cachedShadowH = -1;

    public void ensureInitialized(int width, int height, int downscale) {
        if (emptyVao == 0) {
            emptyVao = GL30.glGenVertexArrays();
            quadVbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(emptyVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, quadVbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, new float[]{
                    -1.0f, -1.0f,
                     3.0f, -1.0f,
                    -1.0f,  3.0f
            }, GL15.GL_STATIC_DRAW);
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 0, 0L);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GL30.glBindVertexArray(0);
        }
        if (coloredSunProgram == 0) {
            coloredSunProgram = linkProgram(FULLSCREEN_VERT, COLORED_SUN_FRAG);
        }
        if (dynLightProgram == 0) {
            dynLightProgram = linkProgram(FULLSCREEN_VERT, DYN_LIGHT_FRAG);
        }
        if (rayProgram == 0) {
            rayProgram = linkProgram(FULLSCREEN_VERT, RAY_SHADOW_FRAG);
        }
        if (adaptProgram == 0) {
            adaptProgram = linkProgram(FULLSCREEN_VERT, ADAPT_FRAG);
        }
        if (compositeProgram == 0) {
            compositeProgram = linkProgram(FULLSCREEN_VERT, COMPOSITE_GRADE_FRAG);
        }
        if (lineProgram == 0) {
            lineProgram = linkProgram(DEBUG_LINE_VERT, DEBUG_LINE_FRAG);
        }
        if (lineVao == 0) {
            lineVao = GL30.glGenVertexArrays();
            lineVbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(lineVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, lineVbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, 512L * 6L * 4L, GL15.GL_DYNAMIC_DRAW);
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 24, 0L);
            GL20.glEnableVertexAttribArray(1);
            GL20.glVertexAttribPointer(1, 3, GL11.GL_FLOAT, false, 24, 12L);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GL30.glBindVertexArray(0);
        }

        if (adaptFbo[0] == 0) {
            for (int i = 0; i < 2; i++) {
                adaptTex[i] = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, adaptTex[i]);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, 1, 1, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);

                adaptFbo[i] = GL30.glGenFramebuffers();
                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, adaptFbo[i]);
                GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                        GL11.GL_TEXTURE_2D, adaptTex[i], 0);
            }
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            adaptInitialized = false;
        }

        int sw = Math.max(1, (width + downscale - 1) / downscale);
        int sh = Math.max(1, (height + downscale - 1) / downscale);

        if (width != cachedWidth || height != cachedHeight) {
            if (sceneCopyFbo != 0) GL30.glDeleteFramebuffers(sceneCopyFbo);
            if (sceneCopyTex != 0) GL11.glDeleteTextures(sceneCopyTex);
            sceneCopyTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, sceneCopyTex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

            sceneCopyFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, sceneCopyFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, sceneCopyTex, 0);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);

            cachedWidth = width;
            cachedHeight = height;
        }

        if (sw != cachedShadowW || sh != cachedShadowH) {
            if (shadowFbo != 0) GL30.glDeleteFramebuffers(shadowFbo);
            if (shadowTex != 0) GL11.glDeleteTextures(shadowTex);

            shadowTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, shadowTex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, sw, sh, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

            shadowFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, shadowFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, shadowTex, 0);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);

            if (dynLightFbo != 0) GL30.glDeleteFramebuffers(dynLightFbo);
            if (dynLightTex != 0) GL11.glDeleteTextures(dynLightTex);
            dynLightTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, dynLightTex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, sw, sh, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

            dynLightFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, dynLightFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, dynLightTex, 0);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);

            if (coloredSunFbo != 0) GL30.glDeleteFramebuffers(coloredSunFbo);
            if (coloredSunTex != 0) GL11.glDeleteTextures(coloredSunTex);
            coloredSunTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, coloredSunTex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, sw, sh, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

            coloredSunFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, coloredSunFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, coloredSunTex, 0);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);

            cachedShadowW = sw;
            cachedShadowH = sh;
            adaptInitialized = false;
        }
    }

    public int getEmptyVao() { return emptyVao; }
    public int getRayProgram() { return rayProgram; }
    public int getDynLightProgram() { return dynLightProgram; }
    public int getDynLightFbo() { return dynLightFbo; }
    public int getDynLightTex() { return dynLightTex; }
    public int getColoredSunProgram() { return coloredSunProgram; }
    public int getColoredSunFbo() { return coloredSunFbo; }
    public int getColoredSunTex() { return coloredSunTex; }
    public int getAdaptProgram() { return adaptProgram; }
    public int getCompositeProgram() { return compositeProgram; }
    public int getLineProgram() { return lineProgram; }
    public int getLineVao() { return lineVao; }
    public int getLineVbo() { return lineVbo; }
    public int getShadowFbo() { return shadowFbo; }
    public int getShadowTex() { return shadowTex; }
    public int getSceneCopyFbo() { return sceneCopyFbo; }
    public int getSceneCopyTex() { return sceneCopyTex; }
    public int getShadowWidth() { return cachedShadowW; }
    public int getShadowHeight() { return cachedShadowH; }

    public int getPrevAdaptTex() { return adaptTex[adaptIndex]; }
    public int getNextAdaptFbo() { return adaptFbo[1 - adaptIndex]; }
    public int getCurrentAdaptTex() { return adaptTex[1 - adaptIndex]; }
    public boolean isAdaptFirstFrame() { return !adaptInitialized; }
    public void advanceAdapt() {
        adaptIndex = 1 - adaptIndex;
        adaptInitialized = true;
    }

    private static int linkProgram(String vertSrc, String fragSrc) {
        int vs = compile(GL20.GL_VERTEX_SHADER, vertSrc);
        int fs = compile(GL20.GL_FRAGMENT_SHADER, fragSrc);
        if (vs == 0 || fs == 0) {
            if (vs != 0) GL20.glDeleteShader(vs);
            if (fs != 0) GL20.glDeleteShader(fs);
            return 0;
        }
        int prog = GL20.glCreateProgram();
        GL20.glAttachShader(prog, vs);
        GL20.glAttachShader(prog, fs);
        GL20.glLinkProgram(prog);
        GL20.glDeleteShader(vs);
        GL20.glDeleteShader(fs);
        if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
            VoxelRayMod.LOGGER.error("VoxelRay shader link error: {}", GL20.glGetProgramInfoLog(prog));
            GL20.glDeleteProgram(prog);
            return 0;
        }
        return prog;
    }

    private static int compile(int type, String src) {
        int id = GL20.glCreateShader(type);
        GL20.glShaderSource(id, src);
        GL20.glCompileShader(id);
        if (GL20.glGetShaderi(id, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            VoxelRayMod.LOGGER.error("VoxelRay shader compile error: {}", GL20.glGetShaderInfoLog(id));
            GL20.glDeleteShader(id);
            return 0;
        }
        return id;
    }

    public void destroy() {
        if (emptyVao != 0) { GL30.glDeleteVertexArrays(emptyVao); emptyVao = 0; }
        if (quadVbo != 0) { GL15.glDeleteBuffers(quadVbo); quadVbo = 0; }
        if (rayProgram != 0) { GL20.glDeleteProgram(rayProgram); rayProgram = 0; }
        if (dynLightProgram != 0) { GL20.glDeleteProgram(dynLightProgram); dynLightProgram = 0; }
        if (dynLightFbo != 0) { GL30.glDeleteFramebuffers(dynLightFbo); dynLightFbo = 0; }
        if (dynLightTex != 0) { GL11.glDeleteTextures(dynLightTex); dynLightTex = 0; }
        if (coloredSunProgram != 0) { GL20.glDeleteProgram(coloredSunProgram); coloredSunProgram = 0; }
        if (coloredSunFbo != 0) { GL30.glDeleteFramebuffers(coloredSunFbo); coloredSunFbo = 0; }
        if (coloredSunTex != 0) { GL11.glDeleteTextures(coloredSunTex); coloredSunTex = 0; }
        if (adaptProgram != 0) { GL20.glDeleteProgram(adaptProgram); adaptProgram = 0; }
        if (compositeProgram != 0) { GL20.glDeleteProgram(compositeProgram); compositeProgram = 0; }
        if (lineProgram != 0) { GL20.glDeleteProgram(lineProgram); lineProgram = 0; }
        if (lineVao != 0) { GL30.glDeleteVertexArrays(lineVao); lineVao = 0; }
        if (lineVbo != 0) { GL15.glDeleteBuffers(lineVbo); lineVbo = 0; }
        if (shadowFbo != 0) { GL30.glDeleteFramebuffers(shadowFbo); shadowFbo = 0; }
        if (shadowTex != 0) { GL11.glDeleteTextures(shadowTex); shadowTex = 0; }
        if (sceneCopyFbo != 0) { GL30.glDeleteFramebuffers(sceneCopyFbo); sceneCopyFbo = 0; }
        if (sceneCopyTex != 0) { GL11.glDeleteTextures(sceneCopyTex); sceneCopyTex = 0; }
        for (int i = 0; i < 2; i++) {
            if (adaptFbo[i] != 0) { GL30.glDeleteFramebuffers(adaptFbo[i]); adaptFbo[i] = 0; }
            if (adaptTex[i] != 0) { GL11.glDeleteTextures(adaptTex[i]); adaptTex[i] = 0; }
        }
        adaptInitialized = false;
        cachedWidth = cachedHeight = cachedShadowW = cachedShadowH = -1;
    }
}
