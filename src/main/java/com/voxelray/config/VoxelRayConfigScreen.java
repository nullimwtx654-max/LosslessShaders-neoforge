package com.voxelray.config;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * Native NeoForge configuration screen for VoxelRay (accessible from Mods -> VoxelRay -> Config).
 */
public final class VoxelRayConfigScreen extends Screen {
    private final Screen parent;

    public VoxelRayConfigScreen(Screen parent) {
        super(Component.literal("VoxelRay Settings"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int centerX = this.width / 2;
        int btnW = 220;
        int btnH = 20;
        int y = Math.max(36, this.height / 2 - 84);
        int step = 24;

        // 1. Master Enable toggle
        addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enabled.get())
                .create(centerX - btnW / 2, y, btnW, btnH,
                        Component.literal("VoxelRay"),
                        (btn, val) -> VoxelRayConfig.CLIENT.enabled.set(val)));
        y += step;

        // 2. Ray Resolution: 1x1, 2x2, 3x3, 4x4 pixels per ray
        addRenderableWidget(CycleButton.<Integer>builder(val -> Component.literal(switch (val) {
                    case 1 -> "1x1 px (Full)";
                    case 2 -> "2x2 px (1/4 Rays)";
                    case 3 -> "3x3 px (1/9 Rays)";
                    default -> "4x4 px (1/16 Rays)";
                }))
                .withValues(List.of(1, 2, 3, 4))
                .withInitialValue(VoxelRayConfig.CLIENT.downscaleFactor.get())
                .create(centerX - btnW / 2, y, btnW, btnH,
                        Component.literal("Ray Resolution"),
                        (btn, val) -> VoxelRayConfig.CLIENT.downscaleFactor.set(val)));
        y += step;

        // 3. Player Character 50-Ray Shadow toggle
        addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enablePlayerShadow.get())
                .create(centerX - btnW / 2, y, btnW, btnH,
                        Component.literal("Player Shadow (50 Rays)"),
                        (btn, val) -> VoxelRayConfig.CLIENT.enablePlayerShadow.set(val)));
        y += step;

        // 4. Shadow Darkness preset
        List<Double> darknessValues = List.of(0.25, 0.32, 0.39, 0.48, 0.58);
        double curDark = VoxelRayConfig.CLIENT.shadowStrength.get();
        double nearestDark = darknessValues.get(2);
        double bestDiff = Double.MAX_VALUE;
        for (double v : darknessValues) {
            double d = Math.abs(v - curDark);
            if (d < bestDiff) {
                bestDiff = d;
                nearestDark = v;
            }
        }
        addRenderableWidget(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                .withValues(darknessValues)
                .withInitialValue(nearestDark)
                .create(centerX - btnW / 2, y, btnW, btnH,
                        Component.literal("Shadow Darkness"),
                        (btn, val) -> VoxelRayConfig.CLIENT.shadowStrength.set(val)));
        y += step;

        // 5. Max Ray Steps
        List<Integer> stepValues = List.of(24, 36, 48, 64, 80);
        int curSteps = VoxelRayConfig.CLIENT.maxRaySteps.get();
        int nearestSteps = 48;
        int bestStepDiff = Integer.MAX_VALUE;
        for (int v : stepValues) {
            int d = Math.abs(v - curSteps);
            if (d < bestStepDiff) {
                bestStepDiff = d;
                nearestSteps = v;
            }
        }
        addRenderableWidget(CycleButton.<Integer>builder(val -> Component.literal(val + " steps"))
                .withValues(stepValues)
                .withInitialValue(nearestSteps)
                .create(centerX - btnW / 2, y, btnW, btnH,
                        Component.literal("Max Ray Distance"),
                        (btn, val) -> VoxelRayConfig.CLIENT.maxRaySteps.set(val)));
        y += step;

        // 6. ACES Tonemapping toggle
        addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableAcesTonemap.get())
                .create(centerX - btnW / 2, y, btnW, btnH,
                        Component.literal("ACES Tonemap"),
                        (btn, val) -> VoxelRayConfig.CLIENT.enableAcesTonemap.set(val)));
        y += step + 8;

        // Done button
        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, btn -> onClose())
                .bounds(centerX - 100, y, 200, btnH)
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
        graphics.drawCenteredString(this.font, this.title, this.width / 2, 16, 0xFFFFFF);
    }
}
