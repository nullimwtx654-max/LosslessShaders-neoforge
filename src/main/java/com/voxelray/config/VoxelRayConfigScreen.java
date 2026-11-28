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
    private final Screen parent;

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

    @Override
    protected void init() {
        int colW = 152;
        int gap = 8;
        int leftX = this.width / 2 - colW - gap / 2;
        int rightX = this.width / 2 + gap / 2;
        int btnH = 20;
        int y = Math.max(32, this.height / 2 - 76);
        int step = 24;

        // Row 1: Master toggle | Ray Resolution
        addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enabled.get())
                .create(leftX, y, colW, btnH,
                        Component.literal("VoxelRay"),
                        (btn, val) -> VoxelRayConfig.CLIENT.enabled.set(val)));

        addRenderableWidget(CycleButton.<Integer>builder(val -> Component.literal(switch (val) {
                    case 1 -> "1x1 px";
                    case 2 -> "2x2 px";
                    case 3 -> "3x3 px";
                    default -> "4x4 px";
                }))
                .withValues(List.of(1, 2, 3, 4))
                .withInitialValue(VoxelRayConfig.CLIENT.downscaleFactor.get())
                .create(rightX, y, colW, btnH,
                        Component.literal("Ray Grid"),
                        (btn, val) -> VoxelRayConfig.CLIENT.downscaleFactor.set(val)));
        y += step;

        // Row 2: Shadow Strength | Sun Mode
        List<Double> strengthVals = List.of(0.15, 0.25, 0.35, 0.44, 0.55, 0.65, 0.75);
        addRenderableWidget(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                .withValues(strengthVals)
                .withInitialValue(nearest(strengthVals, VoxelRayConfig.CLIENT.shadowStrength.get()))
                .create(leftX, y, colW, btnH,
                        Component.literal("Shadow Str"),
                        (btn, val) -> VoxelRayConfig.CLIENT.shadowStrength.set(val)));

        addRenderableWidget(CycleButton.<Boolean>builder(val -> Component.literal(val ? "Time-Locked" : "Sky-Dome"))
                .withValues(List.of(true, false))
                .withInitialValue(VoxelRayConfig.CLIENT.worldSpaceSun.get())
                .create(rightX, y, colW, btnH,
                        Component.literal("Sun Mode"),
                        (btn, val) -> VoxelRayConfig.CLIENT.worldSpaceSun.set(val)));
        y += step;

        // Row 3: Player Shadow toggle | Player Silhouette Detail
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

        // Row 4: Max Ray Steps | Morning/Sunset Tint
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

        // Row 5: ACES Tonemap | Exposure
        addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableAcesTonemap.get())
                .create(leftX, y, colW, btnH,
                        Component.literal("ACES"),
                        (btn, val) -> VoxelRayConfig.CLIENT.enableAcesTonemap.set(val)));

        List<Double> expVals = List.of(0.95, 1.00, 1.06, 1.12, 1.20);
        addRenderableWidget(CycleButton.<Double>builder(val -> Component.literal(String.format("%.2f", val)))
                .withValues(expVals)
                .withInitialValue(nearest(expVals, VoxelRayConfig.CLIENT.exposure.get()))
                .create(rightX, y, colW, btnH,
                        Component.literal("Exposure"),
                        (btn, val) -> VoxelRayConfig.CLIENT.exposure.set(val)));
        y += step + 8;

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
        graphics.drawCenteredString(this.font, this.title, this.width / 2, 14, 0xFFFFFF);
    }
}
