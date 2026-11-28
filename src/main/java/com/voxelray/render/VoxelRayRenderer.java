package com.voxelray.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.voxelray.config.VoxelRayConfig;
import com.voxelray.voxel.VoxelTreeBuilder;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;

import java.nio.FloatBuffer;

/**
 * Native NeoForge post-world pass executing the 1/9th-res 64-tree raytraced shadows
 * and ACES color-grading pipeline without requiring Iris or OptiFine.
 */
public final class VoxelRayRenderer {
    private static final VoxelTreeBuilder TREE_BUILDER = new VoxelTreeBuilder();
    private static final VoxelRayShaderProgram SHADERS = new VoxelRayShaderProgram();

    private VoxelRayRenderer() {
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        if (!VoxelRayConfig.isActive()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            return;
        }
        TREE_BUILDER.update(level, mc.player.chunkPosition().x, mc.player.chunkPosition().z);
    }

    @SubscribeEvent
    public static void onBlockChanged(BlockEvent.NeighborNotifyEvent event) {
        if (event.getLevel().isClientSide()) {
            TREE_BUILDER.invalidateBlock(event.getPos());
        }
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        TREE_BUILDER.destroy();
        SHADERS.destroy();
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_LEVEL || !VoxelRayConfig.isActive()) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || TREE_BUILDER.getGridDiameter() == 0) {
            return;
        }

        RenderTarget mainTarget = mc.getMainRenderTarget();
        int width = mainTarget.viewWidth;
        int height = mainTarget.viewHeight;
        if (width <= 0 || height <= 0) {
            return;
        }

        int downscale = VoxelRayConfig.CLIENT.downscaleFactor.get();
        SHADERS.ensureInitialized(width, height, downscale);
        int voxelTexId = TREE_BUILDER.uploadIfDirty();

        // Save key GL state
        int prevFbo = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
        int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        boolean depthWasEnabled = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean blendWasEnabled = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean cullWasEnabled = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean scissorWasEnabled = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);

        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glDisable(GL11.GL_BLEND);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glDepthMask(false);

        // 1. Blit current scene color to offscreen FBO (avoids glCopyTexSubImage2D format conversion on OpenLTW)
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, mainTarget.frameBufferId);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, SHADERS.getSceneCopyFbo());
        GL30.glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);

        // Compute sun direction & early-morning / sunset tint weights from day time
        float partialTick = event.getPartialTick().getGameTimeDeltaPartialTick(true);
        float sunAngle = level.getSunAngle(partialTick);
        float sunX = -Mth.sin(sunAngle);
        float sunY = Mth.cos(sunAngle);
        float sunZ = 0.18f;
        float dayFactor = Mth.clamp((sunY + 0.12f) * 3.0f, 0.0f, 1.0f);

        long dayTick = Math.floorMod(level.getDayTime(), 24000L);
        // Early morning (sunrise -> 2500 ticks): warm golden-yellow tint
        float morningDist = (dayTick >= 22500L) ? (24000L - dayTick) : dayTick;
        float morningFactor = (dayTick >= 22500L || dayTick <= 2800L)
                ? Mth.clamp(1.0f - Math.abs(morningDist - 600.0f) / 2200.0f, 0.0f, 1.0f)
                : 0.0f;
        // Sunset (11200 -> 13600 ticks): warm orange tint
        float sunsetFactor = (dayTick >= 11200L && dayTick <= 13600L)
                ? Mth.clamp(1.0f - Math.abs(dayTick - 12400.0f) / 1200.0f, 0.0f, 1.0f)
                : 0.0f;

        if (sunY < 0.0f) {
            // Moonlight fallback direction
            sunX = -sunX;
            sunY = -sunY;
        }
        float sunLen = (float) Math.sqrt(sunX * sunX + sunY * sunY + sunZ * sunZ);
        float sunDirX = sunX / sunLen;
        float sunDirY = sunY / sunLen;
        float sunDirZ = sunZ / sunLen;

        Camera camera = event.getCamera();
        Vec3 camPos = camera.getPosition();

        // Build inverse (Projection * ModelView) matrix
        Matrix4f invProjView = new Matrix4f(event.getProjectionMatrix())
                .mul(event.getModelViewMatrix())
                .invert();

        // 2. Render 1/9th-res 64-tree DDA shadow mask
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, SHADERS.getShadowFbo());
        GL11.glViewport(0, 0, SHADERS.getShadowWidth(), SHADERS.getShadowHeight());

        int rayProg = SHADERS.getRayProgram();
        int adaptProg = SHADERS.getAdaptProgram();
        int compProgCheck = SHADERS.getCompositeProgram();
        if (rayProg == 0 || adaptProg == 0 || compProgCheck == 0) {
            return;
        }
        GL20.glUseProgram(rayProg);

        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, mainTarget.getDepthTextureId());
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_SceneDepth"), 0);

        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, voxelTexId);
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_VoxelTree"), 1);

        GL13.glActiveTexture(GL13.GL_TEXTURE2);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, SHADERS.getPlayerSilhouetteTex());
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_PlayerSilhouette"), 2);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer matBuf = stack.mallocFloat(16);
            invProjView.get(matBuf);
            GL20.glUniformMatrix4fv(GL20.glGetUniformLocation(rayProg, "u_InvProjView"), false, matBuf);
        }

        GL20.glUniform3f(GL20.glGetUniformLocation(rayProg, "u_CameraPos"),
                (float) camPos.x, (float) camPos.y, (float) camPos.z);
        GL20.glUniform3f(GL20.glGetUniformLocation(rayProg, "u_SunDir"), sunDirX, sunDirY, sunDirZ);
        GL20.glUniform3f(GL20.glGetUniformLocation(rayProg, "u_SunPos"),
                (float) camPos.x + sunDirX * 512.0f,
                (float) camPos.y + sunDirY * 512.0f,
                (float) camPos.z + sunDirZ * 512.0f);
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_WorldSpaceSun"),
                VoxelRayConfig.CLIENT.worldSpaceSun.get() ? 1 : 0);
        GL20.glUniform3i(GL20.glGetUniformLocation(rayProg, "u_GridMinBlock"),
                TREE_BUILDER.getGridMinBlockX(),
                TREE_BUILDER.getGridMinBlockY(),
                TREE_BUILDER.getGridMinBlockZ());
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_GridDiameter"), TREE_BUILDER.getGridDiameter());
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_SectionHeight"), VoxelTreeBuilder.SECTION_HEIGHT);
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_MaxSteps"), VoxelRayConfig.CLIENT.maxRaySteps.get());

        // Pixel-center-anchored player character silhouette shadow (rotated with player body yaw)
        boolean playerShadowOn = VoxelRayConfig.CLIENT.enablePlayerShadow.get() && mc.player != null;
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_EnablePlayerShadow"), playerShadowOn ? 1 : 0);
        if (playerShadowOn) {
            Vec3 pPos = mc.player.getPosition(partialTick);
            float bodyYawRad = (float) Math.toRadians(Mth.rotLerp(partialTick, mc.player.yBodyRotO, mc.player.yBodyRot));
            // Minecraft yaw: forward = (-sin(yaw), 0, cos(yaw)), right = (-cos(yaw), 0, -sin(yaw))
            float fwdX = -Mth.sin(bodyYawRad);
            float fwdZ = Mth.cos(bodyYawRad);
            float rightX = -Mth.cos(bodyYawRad);
            float rightZ = -Mth.sin(bodyYawRad);

            float pHeight = mc.player.getBbHeight();
            float pWidth = 1.0f; // Full arm-to-arm Steve silhouette width (16px = 1.0 block)
            int detailTier = VoxelRayConfig.CLIENT.playerShadowDetail.get();
            float detailW = switch (detailTier) {
                case 0 -> 12.0f;
                case 1 -> 20.0f;
                case 2 -> 30.0f;
                default -> 45.0f;
            };
            float detailH = switch (detailTier) {
                case 0 -> 16.0f;
                case 1 -> 28.0f;
                case 2 -> 40.0f;
                default -> 60.0f;
            };

            GL20.glUniform3f(GL20.glGetUniformLocation(rayProg, "u_PlayerFoot"),
                    (float) pPos.x, (float) pPos.y, (float) pPos.z);
            GL20.glUniform3f(GL20.glGetUniformLocation(rayProg, "u_PlayerRight"), rightX, 0.0f, rightZ);
            GL20.glUniform3f(GL20.glGetUniformLocation(rayProg, "u_PlayerFwd"), fwdX, 0.0f, fwdZ);
            GL20.glUniform2f(GL20.glGetUniformLocation(rayProg, "u_PlayerSize"), pWidth, pHeight);
            GL20.glUniform2f(GL20.glGetUniformLocation(rayProg, "u_PlayerDetailSize"), detailW, detailH);
        }

        GL30.glBindVertexArray(SHADERS.getEmptyVao());
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

        // Unbind depth & voxel textures BEFORE running adapt/composite passes (prevents Mali feedback loop!)
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);

        // 2b. 1x1 smooth shadow-adaptation pass (disables darkening smoothly when entire screen is in shadow)
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, SHADERS.getNextAdaptFbo());
        GL11.glViewport(0, 0, 1, 1);
        GL20.glUseProgram(adaptProg);

        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, SHADERS.getShadowTex());
        GL20.glUniform1i(GL20.glGetUniformLocation(adaptProg, "u_ShadowMask"), 0);

        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, SHADERS.getPrevAdaptTex());
        GL20.glUniform1i(GL20.glGetUniformLocation(adaptProg, "u_PrevAdapt"), 1);

        GL20.glUniform1i(GL20.glGetUniformLocation(adaptProg, "u_FirstFrame"),
                SHADERS.isAdaptFirstFrame() ? 1 : 0);

        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        int currentAdaptTex = SHADERS.getCurrentAdaptTex();
        SHADERS.advanceAdapt();

        // 3. Soft upscale + morning/sunset tint + color grading pass back into mainRenderTarget
        mainTarget.bindWrite(true);
        GL11.glViewport(0, 0, width, height);

        int compProg = SHADERS.getCompositeProgram();
        GL20.glUseProgram(compProg);

        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, SHADERS.getSceneCopyTex());
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_SceneColor"), 0);

        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, SHADERS.getShadowTex());
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_ShadowMask"), 1);

        GL13.glActiveTexture(GL13.GL_TEXTURE2);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, currentAdaptTex);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_AdaptTex"), 2);

        GL20.glUniform2f(GL20.glGetUniformLocation(compProg, "u_ShadowTexelSize"),
                1.0f / SHADERS.getShadowWidth(), 1.0f / SHADERS.getShadowHeight());

        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_ShadowStrength"),
                VoxelRayConfig.CLIENT.shadowStrength.get().floatValue());
        GL20.glUniform3f(GL20.glGetUniformLocation(compProg, "u_ShadowTint"),
                VoxelRayConfig.CLIENT.shadowTintR.get().floatValue(),
                VoxelRayConfig.CLIENT.shadowTintG.get().floatValue(),
                VoxelRayConfig.CLIENT.shadowTintB.get().floatValue());
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_SunWarmth"),
                VoxelRayConfig.CLIENT.sunWarmth.get().floatValue());
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_DayFactor"), dayFactor);
        float tintMult = VoxelRayConfig.CLIENT.timeTintIntensity.get().floatValue();
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_MorningFactor"), morningFactor * tintMult);
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_SunsetFactor"), sunsetFactor * tintMult);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableAces"),
                VoxelRayConfig.CLIENT.enableAcesTonemap.get() ? 1 : 0);
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_Exposure"),
                VoxelRayConfig.CLIENT.exposure.get().floatValue());
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_Contrast"),
                VoxelRayConfig.CLIENT.contrast.get().floatValue());
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_Saturation"),
                VoxelRayConfig.CLIENT.saturation.get().floatValue());
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_Vibrance"),
                VoxelRayConfig.CLIENT.vibrance.get().floatValue());

        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

        // Restore GL state cleanly for HUD / Sodium
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL30.glBindVertexArray(prevVao);
        GL20.glUseProgram(prevProgram);
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
        GL11.glDepthMask(true);
        if (depthWasEnabled) GL11.glEnable(GL11.GL_DEPTH_TEST);
        if (blendWasEnabled) GL11.glEnable(GL11.GL_BLEND);
        if (cullWasEnabled) GL11.glEnable(GL11.GL_CULL_FACE);
        if (scissorWasEnabled) GL11.glEnable(GL11.GL_SCISSOR_TEST);
    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(
                Commands.literal("voxelray")
                        .then(Commands.literal("toggle").executes(ctx -> {
                            boolean next = !VoxelRayConfig.CLIENT.enabled.get();
                            VoxelRayConfig.CLIENT.enabled.set(next);
                            ctx.getSource().sendSuccess(() -> Component.literal("VoxelRay " + (next ? "enabled" : "disabled")), false);
                            return 1;
                        }))
                        .then(Commands.literal("rebuild").executes(ctx -> {
                            TREE_BUILDER.invalidateAll();
                            ctx.getSource().sendSuccess(() -> Component.literal("VoxelRay 64-tree rebuilt."), false);
                            return 1;
                        }))
                        .then(Commands.literal("resolution")
                                .then(Commands.argument("pixels", IntegerArgumentType.integer(1, 4)).executes(ctx -> {
                                    int px = IntegerArgumentType.getInteger(ctx, "pixels");
                                    VoxelRayConfig.CLIENT.downscaleFactor.set(px);
                                    VoxelRayConfig.CLIENT_SPEC.save();
                                    ctx.getSource().sendSuccess(() -> Component.literal("VoxelRay ray resolution set to " + px + "x" + px + " pixels per ray."), false);
                                    return 1;
                                })))
                        .then(Commands.literal("playershadow").executes(ctx -> {
                            boolean next = !VoxelRayConfig.CLIENT.enablePlayerShadow.get();
                            VoxelRayConfig.CLIENT.enablePlayerShadow.set(next);
                            VoxelRayConfig.CLIENT_SPEC.save();
                            ctx.getSource().sendSuccess(() -> Component.literal("VoxelRay player silhouette shadow " + (next ? "enabled" : "disabled")), false);
                            return 1;
                        }))
                        .then(Commands.literal("sunmode").executes(ctx -> {
                            boolean next = !VoxelRayConfig.CLIENT.worldSpaceSun.get();
                            VoxelRayConfig.CLIENT.worldSpaceSun.set(next);
                            VoxelRayConfig.CLIENT_SPEC.save();
                            ctx.getSource().sendSuccess(() -> Component.literal("VoxelRay sun mode: " + (next ? "Time-Locked (Fixed)" : "Sky-Dome (Local)")), false);
                            return 1;
                        }))
                        .then(Commands.literal("status").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(String.format(
                                    "VoxelRay active=%s | Grid=%dx%d chunks | Sections=%d | Block=%dx%d",
                                    VoxelRayConfig.isActive(),
                                    TREE_BUILDER.getGridDiameter(), TREE_BUILDER.getGridDiameter(),
                                    TREE_BUILDER.getBuiltSectionCount(),
                                    VoxelRayConfig.CLIENT.downscaleFactor.get(),
                                    VoxelRayConfig.CLIENT.downscaleFactor.get())), false);
                            return 1;
                        }))
                        .then(Commands.literal("preset")
                                .then(Commands.argument("name", StringArgumentType.word()).executes(ctx -> {
                                    String name = StringArgumentType.getString(ctx, "name").toLowerCase();
                                    switch (name) {
                                        case "cinematic" -> {
                                            VoxelRayConfig.CLIENT.shadowStrength.set(0.62);
                                            VoxelRayConfig.CLIENT.sunWarmth.set(0.24);
                                            VoxelRayConfig.CLIENT.exposure.set(1.10);
                                            VoxelRayConfig.CLIENT.contrast.set(1.10);
                                            VoxelRayConfig.CLIENT.saturation.set(1.14);
                                            VoxelRayConfig.CLIENT.vibrance.set(0.28);
                                            VoxelRayConfig.CLIENT.enableAcesTonemap.set(true);
                                        }
                                        case "vivid" -> {
                                            VoxelRayConfig.CLIENT.shadowStrength.set(0.48);
                                            VoxelRayConfig.CLIENT.sunWarmth.set(0.20);
                                            VoxelRayConfig.CLIENT.exposure.set(1.12);
                                            VoxelRayConfig.CLIENT.contrast.set(1.06);
                                            VoxelRayConfig.CLIENT.saturation.set(1.22);
                                            VoxelRayConfig.CLIENT.vibrance.set(0.35);
                                            VoxelRayConfig.CLIENT.enableAcesTonemap.set(true);
                                        }
                                        case "natural" -> {
                                            VoxelRayConfig.CLIENT.shadowStrength.set(0.45);
                                            VoxelRayConfig.CLIENT.sunWarmth.set(0.12);
                                            VoxelRayConfig.CLIENT.exposure.set(1.04);
                                            VoxelRayConfig.CLIENT.contrast.set(1.03);
                                            VoxelRayConfig.CLIENT.saturation.set(1.05);
                                            VoxelRayConfig.CLIENT.vibrance.set(0.15);
                                            VoxelRayConfig.CLIENT.enableAcesTonemap.set(true);
                                        }
                                        case "potato" -> {
                                            VoxelRayConfig.CLIENT.downscaleFactor.set(4);
                                            VoxelRayConfig.CLIENT.maxRaySteps.set(28);
                                            VoxelRayConfig.CLIENT.shadowStrength.set(0.45);
                                        }
                                        default -> {
                                            ctx.getSource().sendFailure(Component.literal("Unknown preset. Use: cinematic, vivid, natural, potato"));
                                            return 0;
                                        }
                                    }
                                    ctx.getSource().sendSuccess(() -> Component.literal("Applied VoxelRay preset: " + name), false);
                                    return 1;
                                })))
        );
    }
}
