package com.voxelray.config;

import com.voxelray.render.VoxelRayRenderer;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * 4-tab native NeoForge configuration screen for Lossless Shaders:
 * Tab 0: Main | Tab 1: Fancy | Tab 2: Experimental! | Tab 3: Debug
 */
public final class VoxelRayConfigScreen extends Screen {
    private static final List<String> PRESETS = List.of("potato", "less_potato", "optimized", "least_potato");
    private static final List<String> FEEL_PRESETS = List.of("original", "realistic", "horror", "vibrant", "cinematic", "dreamy");
    private final Screen parent;
    private String selectedPreset = "optimized";
    private int activeTab = 0;

    public VoxelRayConfigScreen(Screen parent) {
        super(Component.literal("Lossless Shaders Settings"));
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

    private static String feelLabel(String id) {
        return switch (id.toLowerCase()) {
            case "realistic" -> "Realistic";
            case "horror" -> "Horror";
            case "vibrant" -> "Vibrant";
            case "cinematic" -> "Cinematic";
            case "dreamy" -> "Dreamy";
            default -> "Original";
        };
    }

    @Override
    protected void init() {
        int centerX = this.width / 2;
        int tabW = 60;
        int tabGap = 3;
        int totalTabW = tabW * 5 + tabGap * 4;
        int startTabX = centerX - totalTabW / 2;
        int tabY = 24;

        String[] labels = {"Main", "Fancy", "Feel", "Exp!", "Debug"};
        for (int i = 0; i < 5; i++) {
            final int tabIdx = i;
            String lbl = (activeTab == i) ? ("[" + labels[i] + "]") : labels[i];
            addRenderableWidget(Button.builder(Component.literal(lbl), b -> {
                activeTab = tabIdx;
                this.rebuildWidgets();
            }).bounds(startTabX + i * (tabW + tabGap), tabY, tabW, 18).build());
        }

        int colW = 152;
        int gap = 8;
        int leftX = centerX - colW - gap / 2;
        int rightX = centerX + gap / 2;
        int btnH = 20;
        int step = 24;
        int y = 50;

        if (activeTab == 0) {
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
                            Component.literal("Shaders"),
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

            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableDistanceFog.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Dist Fog"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableDistanceFog.set(val)));

            List<Integer> fogVals = List.of(3, 4, 5, 6, 7, 8, 10, 12, 16);
            addRenderableWidget(CycleButton.<Integer>builder(val -> Component.literal(val + " ch"))
                    .withValues(fogVals)
                    .withInitialValue(nearest(fogVals, VoxelRayConfig.CLIENT.fogDistanceChunks.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Fog Dist"),
                            (btn, val) -> VoxelRayConfig.CLIENT.fogDistanceChunks.set(val)));
            y += step;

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
            y += step;

            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableColoredLight.get())
                    .create(leftX, y, colW * 2 + gap, btnH,
                            Component.literal("Colored Light (Stained Glass 4ch)"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableColoredLight.set(val)));
        } else if (activeTab == 2) {
            // FEEL / ART-STYLE TAB
            String curFeel = VoxelRayConfig.CLIENT.feelPreset.get();
            if (!FEEL_PRESETS.contains(curFeel)) curFeel = "original";
            addRenderableWidget(CycleButton.<String>builder(val -> Component.literal(feelLabel(val)))
                    .withValues(FEEL_PRESETS)
                    .withInitialValue(curFeel)
                    .create(leftX, y, colW * 2 + gap, btnH,
                            Component.literal("Feel Preset"),
                            (btn, val) -> {
                                VoxelRayConfig.applyFeelPreset(val);
                                this.rebuildWidgets();
                            }));
            y += step;

            List<Double> sunVals = List.of(0.85, 0.95, 1.00, 1.08, 1.15, 1.25, 1.35);
            addRenderableWidget(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                    .withValues(sunVals)
                    .withInitialValue(nearest(sunVals, VoxelRayConfig.CLIENT.sunlitBrightness.get()))
                    .create(leftX, y, colW, btnH,
                            Component.literal("Sunlit Bright"),
                            (btn, val) -> VoxelRayConfig.CLIENT.sunlitBrightness.set(val)));

            List<Double> warmVals = List.of(-0.30, -0.20, -0.10, 0.0, 0.10, 0.20, 0.30);
            addRenderableWidget(CycleButton.<Double>builder(val -> {
                        int pct = (int) Math.round(val * 100);
                        return Component.literal(pct > 0 ? ("+" + pct + "% Warm") : (pct < 0 ? (pct + "% Cool") : "Neutral"));
                    })
                    .withValues(warmVals)
                    .withInitialValue(nearest(warmVals, VoxelRayConfig.CLIENT.colorWarmth.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Temp"),
                            (btn, val) -> VoxelRayConfig.CLIENT.colorWarmth.set(val)));
            y += step;

            List<Double> satVals = List.of(0.55, 0.70, 0.85, 1.00, 1.08, 1.25, 1.40);
            addRenderableWidget(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                    .withValues(satVals)
                    .withInitialValue(nearest(satVals, VoxelRayConfig.CLIENT.saturation.get()))
                    .create(leftX, y, colW, btnH,
                            Component.literal("Saturation"),
                            (btn, val) -> VoxelRayConfig.CLIENT.saturation.set(val)));

            List<Double> conVals = List.of(0.85, 0.95, 1.00, 1.04, 1.14, 1.24, 1.35);
            addRenderableWidget(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                    .withValues(conVals)
                    .withInitialValue(nearest(conVals, VoxelRayConfig.CLIENT.contrast.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Contrast"),
                            (btn, val) -> VoxelRayConfig.CLIENT.contrast.set(val)));
            y += step;

            List<Double> shdVals = List.of(0.20, 0.30, 0.44, 0.55, 0.68, 0.75);
            addRenderableWidget(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                    .withValues(shdVals)
                    .withInitialValue(nearest(shdVals, VoxelRayConfig.CLIENT.shadowStrength.get()))
                    .create(leftX, y, colW, btnH,
                            Component.literal("Shadow Str"),
                            (btn, val) -> VoxelRayConfig.CLIENT.shadowStrength.set(val)));

            List<Double> tintVals = List.of(0.0, 0.5, 0.85, 1.0, 1.25, 1.5);
            addRenderableWidget(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                    .withValues(tintVals)
                    .withInitialValue(nearest(tintVals, VoxelRayConfig.CLIENT.dynamicTintIntensity.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Tint Str"),
                            (btn, val) -> VoxelRayConfig.CLIENT.dynamicTintIntensity.set(val)));
            y += step;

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
        } else if (activeTab == 3) {
            y += 18;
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
            y += step;

            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableSubBlockVoxels.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Micro-Voxels"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableSubBlockVoxels.set(val)));
            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.earlyRayStop.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("[BETA] Early Stop"),
                            (btn, val) -> VoxelRayConfig.CLIENT.earlyRayStop.set(val)));
            y += step;

            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableDynamicLights.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("[BETA] Dynamic Light"),
                            (btn, val) -> VoxelRayConfig.CLIENT.enableDynamicLights.set(val)));
            List<Integer> dlVals = List.of(2, 4, 6, 8);
            addRenderableWidget(CycleButton.<Integer>builder(val -> Component.literal(val + "x" + val + " ch"))
                    .withValues(dlVals)
                    .withInitialValue(nearest(dlVals, VoxelRayConfig.CLIENT.dynamicLightChunkRadius.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Light Area"),
                            (btn, val) -> VoxelRayConfig.CLIENT.dynamicLightChunkRadius.set(val)));
        } else {
            // DEBUG TAB
            y += 18;
            addRenderableWidget(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.debugVoxelView.get())
                    .create(leftX, y, colW * 2 + gap, btnH,
                            Component.literal("Voxelization Overlay View"),
                            (btn, val) -> VoxelRayConfig.CLIENT.debugVoxelView.set(val)));
            y += step + 4;

            boolean locked = VoxelRayRenderer.isRayLockActive();
            addRenderableWidget(Button.builder(
                    Component.literal(locked ? "Unlock Ray Camera (/debug ray lock)" : "Lock 2nd Ray Camera (/debug ray lock)"),
                    btn -> {
                        VoxelRayRenderer.toggleRayLockFromUi();
                        this.rebuildWidgets();
                    }).bounds(leftX, y, colW * 2 + gap, btnH).build());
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
        if (activeTab == 3) {
            graphics.drawCenteredString(this.font,
                    "UNRECOMMENDED: High CPU/GPU power! Beta Dynamic Light, Micro-Voxels & 3D entity rays.",
                    this.width / 2, 48, 0xFFAA44);
        } else if (activeTab == 4) {
            graphics.drawCenteredString(this.font,
                    "Tip: Use /debug ray lock in-game to lock a 2nd camera & walk around to view live rays!",
                    this.width / 2, 48, 0x55FFFF);
        }
    }
}
