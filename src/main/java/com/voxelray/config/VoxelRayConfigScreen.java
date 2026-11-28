package com.voxelray.config;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * Native NeoForge configuration screen for VoxelRay (Mods -> VoxelRay -> Config).
 */
public final class VoxelRayConfigScreen extends Screen {
    private static final List<String> PRESETS = List.of("potato", "less_potato", "optimized", "least_potato");
    private final Screen parent;
    private String selectedPreset = "optimized";

    public VoxelRayConfigScreen(Screen parent) {
        super(Component.literal("VoxelRay Settings"));
        this.parent = parent;
    }

    private static <T extends Number> T nearest(List<T> values, double target) {
        T best = values.get(0);
        double bestDiff = Double.MAX_VALUE;
        for (T v : values) {
            double d = Math.abs(v.doubleValue() - target);
            if (d < bestDiff) {
                bestDiff = d;
                best = v;
            }
        }
        return best;
    }

    private static String presetLabel(String id) {
        return switch (id) {
            case "potato" -> "Potato";
            case "less_potato" -> "Less Potato";
            case "least_potato" -> "Least Potato";
            default -> "Optimized";
        };
    }

    @Override
    protected void init() {
        int colW = 152;
        int gap = 8;
        int leftX = this.width / 2 - colW - gap / 2;
        int rightX = this.width / 2 + gap / 2;
        int btnH = 20;
        int step = 22;
        int y = Math.max(26, this.height / 2 - 92);

        // Row 1: Preset selector | Master Toggle
        addRenderableWidget(CycleButton.<String>builder(val -> Component.literal(presetLabel(val)))
                .withValues(PRESETS)
                .withInitialValue(selectedPreset)
                .create(leftX, y, colW, btnH,
                        Component.literal("Preset"),
                        (btn, val) -> {
                            selectedPreset = val;
                            VoxelRayConfig.applyPreset(val);
                            this.rebuildWidgets();
                        }));

        addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enabled.get())
                .create(rightX, y, colW, btnH,
                        Component.literal("VoxelRay"),
                        (btn, val) -> VoxelRayConfig.CLIENT.enabled.set(val)));
        y += step;

        // Row 2: Ray Grid | Shadow Strength
        addRenderableWidget(CycleButton.<Integer>builder(val -> Component.literal(switch (val) {
                    case 1 -> "1x1 px";
                    case 2 -> "2x2 px";
                    case 3 -> "3x3 px";
                    default -> "4x4 px";
                }))
                .withValues(List.of(1, 2, 3, 4))
                .withInitialValue(VoxelRayConfig.CLIENT.downscaleFactor.get())
                .create(leftX, y, colW, btnH,
                        Component.literal("Ray Grid"),
                        (btn, val) -> VoxelRayConfig.CLIENT.downscaleFactor.set(val)));

        List<Double> strengthVals = List.of(0.15, 0.25, 0.35, 0.44, 0.55, 0.65, 0.75);
        addRenderableWidget(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                .withValues(strengthVals)
                .withInitialValue(nearest(strengthVals, VoxelRayConfig.CLIENT.shadowStrength.get()))
                .create(rightX, y, colW, btnH,
                        Component.literal("Shadow Str"),
                        (btn, val) -> VoxelRayConfig.CLIENT.shadowStrength.set(val)));
        y += step;

        // Row 3: Sun Mode | Shadow Edge Blur (OFF by default)
        addRenderableWidget(CycleButton.<Boolean>builder(val -> Component.literal(val ? "Per-Area" : "Parallel"))
                .withValues(List.of(true, false))
                .withInitialValue(VoxelRayConfig.CLIENT.perAreaSun.get())
                .create(leftX, y, colW, btnH,
                        Component.literal("Sun Mode"),
                        (btn, val) -> VoxelRayConfig.CLIENT.perAreaSun.set(val)));

        addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.softShadowEdgeBlur.get())
                .create(rightX, y, colW, btnH,
                        Component.literal("Edge Blur"),
                        (btn, val) -> VoxelRayConfig.CLIENT.softShadowEdgeBlur.set(val)));
        y += step;

        // Row 4: Player Shadow | Player Silhouette Detail
        addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enablePlayerShadow.get())
                .create(leftX, y, colW, btnH,
                        Component.literal("Player Shadow"),
                        (btn, val) -> VoxelRayConfig.CLIENT.enablePlayerShadow.set(val)));

        addRenderableWidget(CycleButton.<Integer>builder(val -> Component.literal(switch (val) {
                    case 0 -> "Low 12x16";
                    case 1 -> "Med 20x28";
                    case 2 -> "High 30x40";
                    default -> "Ultra 45x60";
                }))
                .withValues(List.of(0, 1, 2, 3))
                .withInitialValue(VoxelRayConfig.CLIENT.playerShadowDetail.get())
                .create(rightX, y, colW, btnH,
                        Component.literal("Player Detail"),
                        (btn, val) -> VoxelRayConfig.CLIENT.playerShadowDetail.set(val)));
        y += step;

        // Row 5: Ray Distance | Sun Tint (Morning/Sunset)
        List<Integer> stepVals = List.of(24, 36, 48, 64, 80);
        addRenderableWidget(CycleButton.<Integer>builder(val -> Component.literal(val + " steps"))
                .withValues(stepVals)
                .withInitialValue(nearest(stepVals, VoxelRayConfig.CLIENT.maxRaySteps.get()))
                .create(leftX, y, colW, btnH,
                        Component.literal("Ray Dist"),
                        (btn, val) -> VoxelRayConfig.CLIENT.maxRaySteps.set(val)));

        List<Double> tintVals = List.of(0.0, 0.5, 1.0, 1.5);
        addRenderableWidget(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                .withValues(tintVals)
                .withInitialValue(nearest(tintVals, VoxelRayConfig.CLIENT.timeTintIntensity.get()))
                .create(rightX, y, colW, btnH,
                        Component.literal("Sun Tint"),
                        (btn, val) -> VoxelRayConfig.CLIENT.timeTintIntensity.set(val)));
        y += step;

        // Row 6: Bloom | Atmospheric Haze
        addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableBloom.get())
                .create(leftX, y, colW, btnH,
                        Component.literal("Bloom Glow"),
                        (btn, val) -> VoxelRayConfig.CLIENT.enableBloom.set(val)));

        addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableAtmoHaze.get())
                .create(rightX, y, colW, btnH,
                        Component.literal("Atmo Haze"),
                        (btn, val) -> VoxelRayConfig.CLIENT.enableAtmoHaze.set(val)));
        y += step;

        // Row 7: ACES Tonemap | Vignette
        addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableAcesTonemap.get())
                .create(leftX, y, colW, btnH,
                        Component.literal("ACES"),
                        (btn, val) -> VoxelRayConfig.CLIENT.enableAcesTonemap.set(val)));

        addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableVignette.get())
                .create(rightX, y, colW, btnH,
                        Component.literal("Vignette"),
                        (btn, val) -> VoxelRayConfig.CLIENT.enableVignette.set(val)));
        y += step + 6;

        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, btn -> onClose())
                .bounds(this.width / 2 - 100, y, 200, btnH)
                .build());
    }

    @Override
    public void onClose() {
        VoxelRayConfig.CLIENT_SPEC.save();
        if (this.minecraft != null) {
            this.minecraft.setScreen(this.parent);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        graphics.drawCenteredString(this.font, this.title, this.width / 2, 10, 0xFFFFFF);
    }
}
