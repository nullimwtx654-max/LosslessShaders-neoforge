package com.voxelray.config;

import net.neoforged.neoforge.common.ModConfigSpec;
import org.apache.commons.lang3.tuple.Pair;

public final class VoxelRayConfig {
    public static final Client CLIENT;
    public static final ModConfigSpec CLIENT_SPEC;

    static {
        Pair<Client, ModConfigSpec> pair = new ModConfigSpec.Builder().configure(Client::new);
        CLIENT = pair.getLeft();
        CLIENT_SPEC = pair.getRight();
    }

    private VoxelRayConfig() {
    }

    public static boolean isActive() {
        return CLIENT_SPEC.isLoaded() && CLIENT.enabled.get();
    }

    public static final class Client {
        public final ModConfigSpec.BooleanValue enabled;
        public final ModConfigSpec.IntValue voxelChunkRadius;
        public final ModConfigSpec.IntValue downscaleFactor;
        public final ModConfigSpec.IntValue maxRaySteps;
        public final ModConfigSpec.BooleanValue worldSpaceSun;
        public final ModConfigSpec.BooleanValue enablePlayerShadow;
        public final ModConfigSpec.IntValue playerShadowDetail;

        public final ModConfigSpec.DoubleValue shadowStrength;
        public final ModConfigSpec.DoubleValue shadowTintR;
        public final ModConfigSpec.DoubleValue shadowTintG;
        public final ModConfigSpec.DoubleValue shadowTintB;
        public final ModConfigSpec.DoubleValue sunWarmth;
        public final ModConfigSpec.DoubleValue timeTintIntensity;

        public final ModConfigSpec.BooleanValue enableAcesTonemap;
        public final ModConfigSpec.DoubleValue exposure;
        public final ModConfigSpec.DoubleValue contrast;
        public final ModConfigSpec.DoubleValue saturation;
        public final ModConfigSpec.DoubleValue vibrance;

        Client(ModConfigSpec.Builder builder) {
            builder.push("raytracing");
            enabled = builder
                    .comment("Enable VoxelRay 64-tree raytraced shadows and color grading.")
                    .define("enabled", true);
            voxelChunkRadius = builder
                    .comment("Chunk radius around the player to index into the 64-tree (default 6 = 13x13 chunks).")
                    .defineInRange("voxelChunkRadius", 6, 3, 10);
            downscaleFactor = builder
                    .comment("Pixels per ray: 1 = 1x1 (full), 2 = 2x2 (1/4), 3 = 3x3 (1/9), 4 = 4x4 (1/16).")
                    .defineInRange("downscaleFactor", 3, 1, 4);
            maxRaySteps = builder
                    .comment("Maximum 64-tree DDA steps per ray.")
                    .defineInRange("maxRaySteps", 48, 16, 96);
            worldSpaceSun = builder
                    .comment("If true, shadows use the fixed time-of-day sun direction (never moves with the player). If false, uses a local sky-dome sun position.")
                    .define("worldSpaceSun", true);
            enablePlayerShadow = builder
                    .comment("Project the 30x40 pixel-center player character silhouette shadow opposite the sun.")
                    .define("enablePlayerShadow", true);
            playerShadowDetail = builder
                    .comment("Player silhouette grid detail: 0 = Low (12x16), 1 = Medium (20x28), 2 = High (30x40), 3 = Ultra (45x60).")
                    .defineInRange("playerShadowDetail", 2, 0, 3);
            builder.pop();

            builder.push("color_tuning");
            shadowStrength = builder
                    .comment("Non-stackable shadow darkening strength (default 0.44 = 44% darkening).")
                    .defineInRange("shadowStrength", 0.44, 0.0, 0.85);
            shadowTintR = builder.defineInRange("shadowTintR", 0.72, 0.2, 1.2);
            shadowTintG = builder.defineInRange("shadowTintG", 0.80, 0.2, 1.2);
            shadowTintB = builder.defineInRange("shadowTintB", 0.96, 0.2, 1.4);
            sunWarmth = builder
                    .comment("Warm sunlight boost on lit surfaces.")
                    .defineInRange("sunWarmth", 0.16, 0.0, 0.60);
            timeTintIntensity = builder
                    .comment("Strength of early-morning yellow and sunset orange tint on lit areas (0.0 to 1.5).")
                    .defineInRange("timeTintIntensity", 1.0, 0.0, 1.5);

            enableAcesTonemap = builder
                    .comment("Apply ACES filmic tone mapping for crisp highlights and natural shadows.")
                    .define("enableAcesTonemap", true);
            exposure = builder.defineInRange("exposure", 1.06, 0.5, 2.0);
            contrast = builder.defineInRange("contrast", 1.04, 0.7, 1.5);
            saturation = builder.defineInRange("saturation", 1.08, 0.5, 1.6);
            vibrance = builder.defineInRange("vibrance", 0.18, 0.0, 0.8);
            builder.pop();
        }
    }
}
