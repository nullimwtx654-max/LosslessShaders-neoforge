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
            uniform mat4 u_InvProjView;
            uniform vec3 u_CameraPos;
            uniform vec3 u_SunPos;
            uniform ivec3 u_GridMinBlock;
            uniform int u_GridDiameter;
            uniform int u_SectionHeight;
            uniform int u_MaxSteps;
            uniform int u_EnablePlayerShadow;
            uniform int u_PlayerHitCount;
            uniform vec3 u_PlayerHitPoints[50];
            uniform vec3 u_PlayerBoxMin;
            uniform vec3 u_PlayerBoxMax;

            bool intersectPlayerBox(vec3 ro, vec3 rd, vec3 bmin, vec3 bmax) {
                vec3 inv = 1.0 / mix(rd, vec3(1e-5), lessThan(abs(rd), vec3(1e-5)));
                vec3 t0 = (bmin - ro) * inv;
                vec3 t1 = (bmax - ro) * inv;
                vec3 tmin = min(t0, t1);
                vec3 tmax = max(t0, t1);
                float tNear = max(max(tmin.x, tmin.y), tmin.z);
                float tFar = min(min(tmax.x, tmax.y), tmax.z);
                return tFar >= max(tNear, 0.02) && tNear < 28.0;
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
                // Ensure normal faces camera
                if (dot(normal, -worldRel.xyz) < 0.0) {
                    normal = -normal;
                }

                // Per-pixel direction toward actual sky-dome sun position
                vec3 dir = normalize(u_SunPos - worldPos);
                float ndotl = dot(normal, dir);

                // Faces turned away from the sun ("dark/back sides") are naturally shadowed without ray leaks
                float shadowVal = 1.0;
                if (ndotl <= 0.04) {
                    shadowVal = 0.0;
                } else {
                    // Tight normal-aligned bias so complex scenes & thin 1-block walls are never skipped
                    ivec3 startCell = ivec3(floor(worldPos - normal * 0.04));
                    vec3 rayPos = worldPos + normal * 0.07 + dir * 0.07;
                    vec3 invDir = 1.0 / mix(dir, vec3(1e-5), lessThan(abs(dir), vec3(1e-5)));

                    ivec3 gridMaxBlock = u_GridMinBlock + ivec3(u_GridDiameter * 16, u_SectionHeight * 16, u_GridDiameter * 16);

                    // 3D DDA traversal through 64-tree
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

                    // Non-stackable 50-ray player shadow (only evaluated if pixel isn't already shadowed)
                    if (u_EnablePlayerShadow == 1 && shadowVal > 0.5) {
                        for (int p = 0; p < u_PlayerHitCount; p++) {
                            vec3 diff = worldPos - u_PlayerHitPoints[p];
                            if (dot(diff, diff) < 0.095) {
                                shadowVal = 0.0;
                                break;
                            }
                        }
                        if (shadowVal > 0.5 && intersectPlayerBox(rayPos, dir, u_PlayerBoxMin, u_PlayerBoxMax)) {
                            shadowVal = 0.0;
                        }
                    }
                }
                // r = non-stackable shadow (0=shadowed, 1=lit), g = isWorldSurface (1=yes, 0=sky/hand), b = depth
                outShadow = vec4(shadowVal, 1.0, clamp(depth, 0.0, 1.0), 1.0);
            }
            """;

    // 1x1 pixel shader: scans a 6x6 grid of the shadow mask and smoothly fades shadow darkening
    // to 0.0 when the entire screen is shadowed, restoring smoothly once any lit spot appears.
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

                // Held items / hand / sky: skip shadow darkening and heavy hue shifting
                if (centerMask.g > 0.5) {
                    float adaptEnable = texture(u_AdaptTex, vec2(0.5)).r;
                    // Strictly non-stackable darkening (25% lighter than prior baseline)
                    float effStrength = clamp(u_ShadowStrength * 0.75 * adaptEnable, 0.0, 0.65);

                    vec2 offsets[4] = vec2[4](
                        vec2(-0.5, -0.5), vec2(0.5, -0.5),
                        vec2(-0.5,  0.5), vec2(0.5,  0.5)
                    );
                    float sumW = 0.0;
                    float sumS = 0.0;
                    for (int i = 0; i < 4; i++) {
                        vec2 suv = clamp(vUv + offsets[i] * u_ShadowTexelSize, vec2(0.001), vec2(0.999));
                        vec4 m = texture(u_ShadowMask, suv);
                        float w = m.g * exp(-abs(centerMask.b - m.b) * 180.0);
                        sumS += m.r * w;
                        sumW += w;
                    }
                    float shadow = (sumW > 0.0001) ? (sumS / sumW) : centerMask.r;
                    float litMask = mix(1.0, shadow, u_DayFactor);

                    // Shadowed areas: single non-stackable darkening pass (removes morning/sunset tint, never stacks)
                    vec3 subtleShadowTint = mix(vec3(1.0), u_ShadowTint, 0.22);
                    vec3 shaded = color * subtleShadowTint * (1.0 - effStrength);

                    // Lit areas: gentle daylight warmth + early morning yellow tint + sunset orange tint
                    // (Hue-safe: avoids subtracting blue aggressively so water stays natural blue)
                    vec3 sunTint = vec3(1.0) + vec3(u_SunWarmth * 0.45, u_SunWarmth * 0.25, 0.0) * u_DayFactor;
                    vec3 morningTint = vec3(1.18, 1.13, 0.86); // Golden yellow early morning
                    vec3 sunsetTint  = vec3(1.25, 0.92, 0.72); // Warm orange sunset
                    sunTint = mix(sunTint, sunTint * morningTint, u_MorningFactor);
                    sunTint = mix(sunTint, sunTint * sunsetTint, u_SunsetFactor);
                    vec3 lit = color * sunTint;

                    color = mix(shaded, lit, litMask);
                }

                // Gentle, hue-preserving color grading
                color *= u_Exposure;
                color = mix(color, max((color - 0.5) * u_Contrast + 0.5, vec3(0.0)), 0.65);

                if (u_EnableAces == 1) {
                    // Blend ACES gently so water & items keep accurate hues
                    color = mix(color, acesFilmic(color * 1.05), 0.55);
                }

                float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));
                float maxC = max(color.r, max(color.g, color.b));
                float minC = min(color.r, min(color.g, color.b));
                float satAmount = clamp(mix(1.0, u_Saturation, 0.6) + u_Vibrance * 0.45 * (1.0 - (maxC - minC)), 0.85, 1.35);
                color = mix(vec3(luma), color, satAmount);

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

    // 1x1 ping-pong FBOs for smooth full-screen shadow adaptation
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

    public int getEmptyVao() { return emptyVao; }
    public int getRayProgram() { return rayProgram; }
    public int getAdaptProgram() { return adaptProgram; }
    public int getCompositeProgram() { return compositeProgram; }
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
        if (adaptProgram != 0) { GL20.glDeleteProgram(adaptProgram); adaptProgram = 0; }
        if (compositeProgram != 0) { GL20.glDeleteProgram(compositeProgram); compositeProgram = 0; }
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
