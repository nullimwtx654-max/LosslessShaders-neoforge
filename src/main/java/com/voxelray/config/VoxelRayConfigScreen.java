package com.voxelray.config;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * 3-tab native NeoForge configuration screen for VoxelRay:
 * Tab 0: Main (Presets, Ray Grid, Shadow Strength, Sun Mode, Edge Blur, Dynamic Tint)
 * Tab 1: Fancy Shaders (God Rays, Contact AO, Bloom, Atmo Haze, Rain Sheen, Far DOF, ACES, Vignette)
 * Tab 2: Experimental / Unrecommended (Targeted 3D-model Player/Entity rays + Weird-shaped block rays)
 */
public final class VoxelRayConfigScreen extends Screen {
    private static final List<String> PRESETS = List.of("potato", "less_potato", "optimized", "least_potato");
    private final Screen parent;
    private String selectedPreset = "optimized";
    private int activeTab = 0;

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
        int centerX = this.width / 2;
        int tabW = 98;
        int tabY = 24;

        // Top navigation tabs
        Button t0 = Button.builder(Component.literal(activeTab == 0 ? "[Main]" : "Main"), b -> {
            activeTab = 0;
            this.rebuildWidgets();
        }).bounds(centerX - tabW - 51, tabY, tabW, 18).build();
        Button t1 = Button.builder(Component.literal(activeTab == 1 ? "[Fancy]" : "Fancy"), b -> {
            activeTab = 1;
            this.rebuildWidgets();
        }).bounds(centerX - 49, tabY, tabW, 18).build();
        Button t2 = Button.builder(Component.literal(activeTab == 2 ? "[Experimental!]" : "Experimental!"), b -> {
            activeTab = 2;
            this.rebuildWidgets();
        }).bounds(centerX + 53, tabY, tabW, 18).build();
        addRenderableWidget(t0);
        addRenderableWidget(t1);
        addRenderableWidget(t2);

        int colW = 152;
        int gap = 8;
        int leftX = centerX - colW - gap / 2;
        int rightX = centerX + gap / 2;
        int btnH = 20;
        int step = 24;
        int y = 52;

        if (activeTab == 0) {
            // MAIN TAB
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
                    .withInitialValue(nearest(tintVals, VoxelRayConfig.CLIENT.dynamicTintIntensity.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Dyn Tint"),
                            (btn, val) -> VoxelRayConfig.CLIENT.dynamicTintIntensity.set(val)));
            y += step;

            // Row 5 (Main): Full-width draggable Ambient Brightness slider (50% .. 180%)
            double curBright = VoxelRayConfig.CLIENT.ambientBrightness.get();
            double normBright = Math.max(0.0, Math.min(1.0, (curBright - 0.50) / 1.30));
            addRenderableWidget(new AbstractSliderButton(leftX, y, colW * 2 + gap, btnH,
                    Component.literal("Ambient Brightness: " + (int) Math.round(curBright * 100) + "%"), normBright) {
                @Override
                protected void updateMessage() {
                    double val = 0.50 + this.value * 1.30;
                    setMessage(Component.literal("Ambient Brightness: " + (int) Math.round(val * 100) + "%"));
                }

                @Override
                protected void applyValue() {
                    double val = Math.round((0.50 + this.value * 1.30) * 100.0) / 100.0;
                    VoxelRayConfig.CLIENT.ambientBrightness.set(val);
                }
            });
        } else if (activeTab == 1) {
            // FANCY SHADERS TAB
            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableGodRays.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("God Rays"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableGodRays.set(val)));
            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableContactAo.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Contact AO"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableContactAo.set(val)));
            y += step;

            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableBloom.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Bloom Glow"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableBloom.set(val)));
            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableAtmoHaze.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Atmo Haze"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableAtmoHaze.set(val)));
            y += step;

            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableWetSheen.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Rain Sheen"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableWetSheen.set(val)));
            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableSubtleDof.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Far DOF"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableSubtleDof.set(val)));
            y += step;

            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableAcesTonemap.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("ACES"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableAcesTonemap.set(val)));
            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableVignette.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Vignette"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableVignette.set(val)));
        } else {
            // EXPERIMENTAL / UNRECOMMENDED TAB
            y += 20; // leave room for warning disclaimer banner
            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enablePlayerTargetedRays.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Player 3D Rays"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enablePlayerTargetedRays.set(val)));
            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableEntityTargetedRays.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("All Entity Rays"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableEntityTargetedRays.set(val)));
            y += step;

            addRenderableWidget(CycleButton.<Integer>builder(val -> Component.literal(switch (val) {
                        case 0 -> "Low (2 parts)";
                        case 1 -> "Med (4 parts)";
                        default -> "High (6 limbs)";
                    }))
                    .withValues(List.of(0, 1, 2))
                    .withInitialValue(VoxelRayConfig.CLIENT.entityRayAccuracy.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Entity Acc"),
                            (btn, val) -> VoxelRayConfig.CLIENT.entityRayAccuracy.set(val)));

            addRenderableWidget(CycleButton.<Integer>builder(val -> Component.literal(val + " chunks"))
                    .withValues(List.of(1, 2, 3, 4, 5, 6))
                    .withInitialValue(VoxelRayConfig.CLIENT.entityRayChunkRadius.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Entity Rad"),
                            (btn, val) -> VoxelRayConfig.CLIENT.entityRayChunkRadius.set(val)));
            y += step;

            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.includeModdedEntities.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Mod Entities"),
                            (btn, val) -> VoxelRayConfig.CLIENT.includeModdedEntities.set(val)));

            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableComplexBlockRays.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Weird Blocks!"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableComplexBlockRays.set(val)));
        }

        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, btn -> onClose())
                .bounds(centerX - 100, this.height - 28, 200, btnH)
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
        graphics.drawCenteredString(this.font, this.title, this.width / 2, 8, 0xFFFFFF);
        if (activeTab == 2) {
            graphics.drawCenteredString(this.font,
                    "UNRECOMMENDED: High CPU/GPU power! Weird-block & 3D entity rays may drop FPS.",
                    this.width / 2, 50, 0xFFAA44);
        }
    }
}
