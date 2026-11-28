package com.voxelray.render;

import com.voxelray.VoxelRayMod;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.InputStream;
import java.nio.ByteBuffer;

/**
 * Manages GLSL 330 core shader programs, RGBA8 shadow FBO, 1x1 smooth shadow-adaptation FBOs,
 * 30x40 player silhouette texture, and scene copy FBO for VoxelRay (OpenLTW / Mali-G615 safe).
 */
public final class VoxelRayShaderProgram {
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
            in vec2 vUv;
            out vec4 outShadow;

            uniform sampler2D u_SceneDepth;
            uniform sampler2D u_VoxelTree;
            uniform sampler2D u_PlayerSilhouette;
            uniform mat4 u_InvProjView;
            uniform vec3 u_CameraPos;
            uniform vec3 u_SunDir;
            uniform int u_PerAreaSun;
            uniform ivec3 u_GridMinBlock;
            uniform int u_GridDiameter;
            uniform int u_SectionHeight;
            uniform int u_MaxSteps;

            uniform int u_EnablePlayerShadow;
            uniform vec3 u_PlayerFoot;
            uniform vec3 u_PlayerRight;
            uniform vec3 u_PlayerFwd;
            uniform vec2 u_PlayerSize;       // (width=1.0, height=1.80)
            uniform vec2 u_PlayerDetailSize; // e.g. (30.0, 40.0)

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

            // Intersects a ray toward the sun with the player's body-anchored 30x40 PNG silhouette plane.
            // Uses exact pixel-center quantization at u_PlayerDetailSize so every body part (right hand,
            // head, torso, legs) stays permanently anchored to the player's body orientation.
            bool hitsPlayerSilhouette(vec3 ro, vec3 rd) {
                // Plane passes through player body center, normal = player's forward vector (with fallback when sun is edge-on)
                vec3 bodyCenter = u_PlayerFoot + vec3(0.0, u_PlayerSize.y * 0.5, 0.0);
                vec3 planeN = u_PlayerFwd;
                float denom = dot(rd, planeN);
                // If sun is nearly parallel to the player's front/back plane, intersect a thin depth slab
                // aligned to the player's torso thickness (0.25 blocks)
                if (abs(denom) < 0.18) {
                    vec3 horizSun = normalize(vec3(rd.x, 0.0, rd.z) + vec3(1e-5, 0.0, 0.0));
                    planeN = horizSun;
                    denom = dot(rd, planeN);
                    if (abs(denom) < 1e-4) return false;
                }
                float t = dot(bodyCenter - ro, planeN) / denom;
                if (t < 0.03 || t > 26.0) {
                    return false;
                }
                vec3 hit = ro + rd * t;
                vec3 rel = hit - u_PlayerFoot;

                // Project onto player's fixed body-right axis and world-up axis
                float localX = dot(rel, u_PlayerRight);
                float localY = rel.y;
                float u = localX / u_PlayerSize.x + 0.5;
                float v = 1.0 - (localY / u_PlayerSize.y); // 0 = top of head, 1 = feet
                if (u < 0.0 || u >= 1.0 || v < 0.0 || v >= 1.0) {
                    return false;
                }
                // Quantize to the exact center of each pixel in the chosen detail grid (e.g. 30x40)
                vec2 cellCenterUv = (floor(vec2(u, v) * u_PlayerDetailSize) + 0.5) / u_PlayerDetailSize;
                return texture(u_PlayerSilhouette, cellCenterUv).a > 0.5;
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
                worldRel.xyz /= worldRel.w;
                vec3 worldPos = worldRel.xyz + u_CameraPos;

                // Reconstruct approximate surface normal from screen-space derivatives
                vec3 dpdx = dFdx(worldPos);
                vec3 dpdy = dFdy(worldPos);
                vec3 rawN = cross(dpdx, dpdy);
                float nLen = length(rawN);
                vec3 normal = (nLen > 1e-5) ? (rawN / nLen) : vec3(0.0, 1.0, 0.0);
                if (dot(normal, -worldRel.xyz) < 0.0) {
                    normal = -normal;
                }

                // Per-Area Sun: each world region computes where the sun sits in the sky for *that* area
                // at the current time of day (anchored to world coords, NEVER moving with the player/camera).
                vec3 dir;
                if (u_PerAreaSun == 1) {
                    vec2 areaOriginXZ = floor(worldPos.xz / 512.0) * 512.0 + 256.0;
                    vec3 areaSunPos = vec3(areaOriginXZ.x, 64.0, areaOriginXZ.y) + normalize(u_SunDir) * 600.0;
                    dir = normalize(areaSunPos - worldPos);
                } else {
                    dir = normalize(u_SunDir);
                }
                float ndotl = dot(normal, dir);

                float shadowVal = 1.0;
                if (ndotl <= 0.04) {
                    shadowVal = 0.0;
                } else {
                    ivec3 startCell = ivec3(floor(worldPos - normal * 0.04));
                    vec3 rayPos = worldPos + normal * 0.07 + dir * 0.07;
                    vec3 invDir = 1.0 / mix(dir, vec3(1e-5), lessThan(abs(dir), vec3(1e-5)));

                    ivec3 gridMaxBlock = u_GridMinBlock + ivec3(u_GridDiameter * 16, u_SectionHeight * 16, u_GridDiameter * 16);

                    ivec3 cell = ivec3(floor(rayPos));
                    ivec3 stepDir = ivec3(sign(dir));
                    vec3 nextBoundary = vec3(cell + max(stepDir, ivec3(0)));
                    vec3 tMax = (nextBoundary - rayPos) * invDir;
                    vec3 tDelta = abs(invDir);

                    for (int i = 0; i < u_MaxSteps; i++) {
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

                    // Non-stackable pixel-exact player silhouette shadow
                    if (u_EnablePlayerShadow == 1 && shadowVal > 0.5) {
                        if (hitsPlayerSilhouette(rayPos, dir)) {
                            shadowVal = 0.0;
                        }
                    }
                }
                outShadow = vec4(shadowVal, 1.0, clamp(depth, 0.0, 1.0), 1.0);
            }
            """;

    private static final String ADAPT_FRAG = """
            #version 330 core
            in vec2 vUv;
            out vec4 outAdapt;

            uniform sampler2D u_ShadowMask;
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
            in vec2 vUv;
            out vec4 fragColor;

            uniform sampler2D u_SceneColor;
            uniform sampler2D u_ShadowMask;
            uniform sampler2D u_AdaptTex;
            uniform vec2 u_ShadowTexelSize;

            uniform float u_ShadowStrength;
            uniform vec3 u_ShadowTint;
            uniform float u_SunWarmth;
            uniform float u_DayFactor;
            uniform float u_MorningFactor;
            uniform float u_SunsetFactor;
            uniform int u_SoftShadowBlur;
            uniform int u_EnableBloom;
            uniform int u_EnableAtmoHaze;
            uniform int u_EnableVignette;
            uniform int u_EnableAces;
            uniform float u_Exposure;
            uniform float u_Contrast;
            uniform float u_Saturation;
            uniform float u_Vibrance;

            vec3 acesFilmic(vec3 x) {
                return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
            }

            void main() {
                vec4 scene = texture(u_SceneColor, vUv);
                vec4 centerMask = texture(u_ShadowMask, vUv);
                vec3 color = scene.rgb;

                if (centerMask.g > 0.5) {
                    float adaptEnable = texture(u_AdaptTex, vec2(0.5)).r;
                    // Direct 1:1 non-stackable shadow strength (user-configurable, default 44%)
                    float effStrength = clamp(u_ShadowStrength * adaptEnable, 0.0, 0.85);

                    vec2 offsets[4] = vec2[4](
                        vec2(-0.5, -0.5), vec2(0.5, -0.5),
                        vec2(-0.5,  0.5), vec2(0.5,  0.5)
                    );
                    float sumW = 0.0;
                    float sumS = 0.0;
                    float minS = 1.0;
                    float maxS = 0.0;
                    for (int i = 0; i < 4; i++) {
                        vec2 suv = clamp(vUv + offsets[i] * u_ShadowTexelSize, vec2(0.001), vec2(0.999));
                        vec4 m = texture(u_ShadowMask, suv);
                        float w = m.g * exp(-abs(centerMask.b - m.b) * 180.0);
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
                    float litMask = mix(1.0, shadow, u_DayFactor);

                    // Shadowed areas: single non-stackable darkening pass (removes morning/sunset tint)
                    vec3 subtleShadowTint = mix(vec3(1.0), u_ShadowTint, 0.22);
                    vec3 shaded = color * subtleShadowTint * (1.0 - effStrength);

                    // Lit areas: gentle daylight warmth + early morning yellow tint + sunset orange tint
                    vec3 sunTint = vec3(1.0) + vec3(u_SunWarmth * 0.45, u_SunWarmth * 0.25, 0.0) * u_DayFactor;
                    vec3 morningTint = vec3(1.18, 1.13, 0.86);
                    vec3 sunsetTint  = vec3(1.25, 0.92, 0.72);
                    sunTint = mix(sunTint, sunTint * morningTint, clamp(u_MorningFactor, 0.0, 1.0));
                    sunTint = mix(sunTint, sunTint * sunsetTint, clamp(u_SunsetFactor, 0.0, 1.0));
                    vec3 lit = color * sunTint;

                    color = mix(shaded, lit, litMask);
                }

                // Fancy Option 1: Subtle warm bloom glow on bright highlights
                if (u_EnableBloom == 1) {
                    vec3 bAcc = vec3(0.0);
                    vec2 bStep = u_ShadowTexelSize * 1.6;
                    vec3 s0 = texture(u_SceneColor, clamp(vUv + vec2( bStep.x,  bStep.y), vec2(0.001), vec2(0.999))).rgb;
                    vec3 s1 = texture(u_SceneColor, clamp(vUv + vec2(-bStep.x,  bStep.y), vec2(0.001), vec2(0.999))).rgb;
                    vec3 s2 = texture(u_SceneColor, clamp(vUv + vec2( bStep.x, -bStep.y), vec2(0.001), vec2(0.999))).rgb;
                    vec3 s3 = texture(u_SceneColor, clamp(vUv + vec2(-bStep.x, -bStep.y), vec2(0.001), vec2(0.999))).rgb;
                    bAcc += max(s0 - vec3(0.72), vec3(0.0));
                    bAcc += max(s1 - vec3(0.72), vec3(0.0));
                    bAcc += max(s2 - vec3(0.72), vec3(0.0));
                    bAcc += max(s3 - vec3(0.72), vec3(0.0));
                    color += bAcc * 0.14;
                }

                // Fancy Option 2: Gentle atmospheric distance haze on far terrain
                if (u_EnableAtmoHaze == 1 && centerMask.g > 0.5) {
                    float distFactor = smoothstep(0.92, 0.998, centerMask.b);
                    vec3 dayHaze = vec3(0.74, 0.84, 0.96);
                    vec3 warmHaze = mix(vec3(0.98, 0.88, 0.62), vec3(0.96, 0.62, 0.42), clamp(u_SunsetFactor, 0.0, 1.0));
                    vec3 hazeColor = mix(dayHaze, warmHaze, clamp(u_MorningFactor + u_SunsetFactor, 0.0, 1.0));
                    hazeColor = mix(vec3(0.08, 0.10, 0.18), hazeColor, u_DayFactor);
                    color = mix(color, hazeColor, distFactor * 0.24);
                }

                color *= u_Exposure;
                color = mix(color, max((color - 0.5) * u_Contrast + 0.5, vec3(0.0)), 0.65);

                if (u_EnableAces == 1) {
                    color = mix(color, acesFilmic(color * 1.05), 0.55);
                }

                float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));
                float maxC = max(color.r, max(color.g, color.b));
                float minC = min(color.r, min(color.g, color.b));
                float satAmount = clamp(mix(1.0, u_Saturation, 0.6) + u_Vibrance * 0.45 * (1.0 - (maxC - minC)), 0.85, 1.35);
                color = mix(vec3(luma), color, satAmount);

                // Fancy Option 3: Subtle cinematic vignette
                if (u_EnableVignette == 1) {
                    vec2 vc = vUv - vec2(0.5);
                    float vig = 1.0 - dot(vc, vc) * 0.55;
                    color *= clamp(vig, 0.72, 1.0);
                }

                fragColor = vec4(clamp(color, 0.0, 1.0), scene.a);
            }
            """;

    private int emptyVao = 0;
    private int quadVbo = 0;
    private int rayProgram = 0;
    private int adaptProgram = 0;
    private int compositeProgram = 0;

    private int shadowFbo = 0;
    private int shadowTex = 0;
    private int sceneCopyFbo = 0;
    private int sceneCopyTex = 0;
    private int playerSilhouetteTex = 0;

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
        if (rayProgram == 0) {
            rayProgram = linkProgram(FULLSCREEN_VERT, RAY_SHADOW_FRAG);
        }
        if (adaptProgram == 0) {
            adaptProgram = linkProgram(FULLSCREEN_VERT, ADAPT_FRAG);
        }
        if (compositeProgram == 0) {
            compositeProgram = linkProgram(FULLSCREEN_VERT, COMPOSITE_GRADE_FRAG);
        }
        if (playerSilhouetteTex == 0) {
            playerSilhouetteTex = loadPlayerSilhouetteTexture();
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
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

            shadowFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, shadowFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, shadowTex, 0);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);

            cachedShadowW = sw;
            cachedShadowH = sh;
        }
    }

    private static int loadPlayerSilhouetteTexture() {
        int w = 30;
        int h = 40;
        ByteBuffer buf = MemoryUtil.memAlloc(w * h * 4);
        try {
            boolean loadedFromPng = false;
            try (InputStream is = VoxelRayShaderProgram.class.getResourceAsStream(
                    "/assets/voxelray/textures/player_silhouette.png")) {
                if (is != null) {
                    try (NativeImage img = NativeImage.read(is)) {
                        if (img.getWidth() == w && img.getHeight() == h) {
                            for (int y = 0; y < h; y++) {
                                for (int x = 0; x < w; x++) {
                                    // NativeImage.getPixelRGBA returns ABGR packed int
                                    int abgr = img.getPixelRGBA(x, y);
                                    buf.put((byte) (abgr & 0xFF));
                                    buf.put((byte) ((abgr >> 8) & 0xFF));
                                    buf.put((byte) ((abgr >> 16) & 0xFF));
                                    buf.put((byte) ((abgr >> 24) & 0xFF));
                                }
                            }
                            loadedFromPng = true;
                        }
                    }
                }
            } catch (Exception e) {
                VoxelRayMod.LOGGER.warn("Falling back to procedural 30x40 player silhouette: {}", e.getMessage());
            }

            if (!loadedFromPng) {
                buf.clear();
                for (int y = 0; y < h; y++) {
                    double sy = (y + 0.5) * (32.0 / h);
                    for (int x = 0; x < w; x++) {
                        double sx = (x + 0.5) * (16.0 / w);
                        boolean solid = (sy < 8.0 && sx >= 4.0 && sx < 12.0)
                                || (sy >= 8.0 && sy < 20.0 && (sx < 3.85 || (sx >= 4.0 && sx < 12.0) || sx >= 12.15))
                                || (sy >= 20.0 && ((sx >= 4.0 && sx < 7.8) || (sx >= 8.2 && sx < 12.0)));
                        byte val = solid ? (byte) 255 : (byte) 0;
                        buf.put(val).put(val).put(val).put(val);
                    }
                }
            }
            buf.flip();

            int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
            int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
            int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
            int prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
            int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
            int texId = GL11.glGenTextures();
            try {
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);

                GL13.glActiveTexture(GL13.GL_TEXTURE0);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            } finally {
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
            }
            return texId;
        } finally {
            MemoryUtil.memFree(buf);
        }
    }

    public int getEmptyVao() { return emptyVao; }
    public int getRayProgram() { return rayProgram; }
    public int getAdaptProgram() { return adaptProgram; }
    public int getCompositeProgram() { return compositeProgram; }
    public int getShadowFbo() { return shadowFbo; }
    public int getShadowTex() { return shadowTex; }
    public int getSceneCopyFbo() { return sceneCopyFbo; }
    public int getSceneCopyTex() { return sceneCopyTex; }
    public int getPlayerSilhouetteTex() { return playerSilhouetteTex; }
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
        if (adaptProgram != 0) { GL20.glDeleteProgram(adaptProgram); adaptProgram = 0; }
        if (compositeProgram != 0) { GL20.glDeleteProgram(compositeProgram); compositeProgram = 0; }
        if (shadowFbo != 0) { GL30.glDeleteFramebuffers(shadowFbo); shadowFbo = 0; }
        if (shadowTex != 0) { GL11.glDeleteTextures(shadowTex); shadowTex = 0; }
        if (sceneCopyFbo != 0) { GL30.glDeleteFramebuffers(sceneCopyFbo); sceneCopyFbo = 0; }
        if (sceneCopyTex != 0) { GL11.glDeleteTextures(sceneCopyTex); sceneCopyTex = 0; }
        if (playerSilhouetteTex != 0) { GL11.glDeleteTextures(playerSilhouetteTex); playerSilhouetteTex = 0; }
        for (int i = 0; i < 2; i++) {
            if (adaptFbo[i] != 0) { GL30.glDeleteFramebuffers(adaptFbo[i]); adaptFbo[i] = 0; }
            if (adaptTex[i] != 0) { GL11.glDeleteTextures(adaptTex[i]); adaptTex[i] = 0; }
        }
        adaptInitialized = false;
        cachedWidth = cachedHeight = cachedShadowW = cachedShadowH = -1;
    }
}
