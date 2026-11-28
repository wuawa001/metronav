package com.metronav.render;

import com.metronav.MetroNavConfig;
import com.metronav.nav.NavText;
import com.metronav.nav.NavigationSession;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.List;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.Camera;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

public final class NavWorldRenderer {
    private NavWorldRenderer() {}

    public static void render(RenderLevelStageEvent context) {
        try {
            NavigationSession session = NavigationSession.get();
            if (session == null || !session.isActive()) {
                return;
            }
            Minecraft client = Minecraft.getInstance();
            if (client == null || client.player == null || client.level == null) {
                return;
            }
            MetroNavConfig cfg = MetroNavConfig.get();
            Camera camera = context.getCamera();
            PoseStack matrices = context.getPoseStack();
            List<NavigationSession.Waypoint> remaining = session.remainingWaypoints();
            NavigationSession.Waypoint target = session.currentTarget();
            if (remaining.isEmpty() || target == null) {
                return;
            }

            Vec3 camPos = camera.getPosition();
            Matrix4f worldMat = matrices.last().pose();

            if (cfg.pathLineEnabled) {
                RenderSystem.enableBlend();
                RenderSystem.defaultBlendFunc();
                RenderSystem.disableCull();
                RenderSystem.setShader(GameRenderer::getPositionColorShader);
                RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
                RenderSystem.lineWidth(4.5f);
                BufferBuilder buf = Tesselator.getInstance().getBuilder();
                buf.begin(VertexFormat.Mode.DEBUG_LINES, DefaultVertexFormat.POSITION_COLOR);

                double px = client.player.getX();
                double py = client.player.getY() + 0.35;
                double pz = client.player.getZ();
                double ty = target.y + yOffset(target);
                int targetCol = target.lineColor != 0 ? target.lineColor : 0x00E5FF;

                drawLine(worldMat, buf, camPos, px, py, pz,
                        target.x, ty, target.z, targetCol, 235);

                for (int i = 0; i + 1 < remaining.size(); i++) {
                    NavigationSession.Waypoint a = remaining.get(i);
                    NavigationSession.Waypoint b = remaining.get(i + 1);
                    if (a.legIndex != b.legIndex) {
                        continue;
                    }
                    int segCol = a.lineColor != 0 ? a.lineColor : 0x00E5FF;
                    drawLine(worldMat, buf, camPos,
                            a.x, a.y + yOffset(a), a.z,
                            b.x, b.y + yOffset(b), b.z,
                            segCol, 185);
                }
                BufferUploader.drawWithShader(buf.end());
                RenderSystem.lineWidth(1.0f);
                RenderSystem.enableCull();
                RenderSystem.disableBlend();
            }

            if (cfg.beaconEnabled) {
                RenderSystem.enableBlend();
                RenderSystem.defaultBlendFunc();
                RenderSystem.disableCull();
                RenderSystem.setShader(GameRenderer::getPositionColorShader);
                RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
                BufferBuilder buf = Tesselator.getInstance().getBuilder();
                buf.begin(VertexFormat.Mode.DEBUG_LINES, DefaultVertexFormat.POSITION_COLOR);

                double wx = target.x;
                double wy = target.y;
                double wz = target.z;
                int col = target.lineColor != 0 ? target.lineColor : 0x00E5FF;

                double r = target.isMetro() ? 1.8 : 1.1;
                double gy = wy + 0.25;
                RenderSystem.lineWidth(target.isMetro() ? 6.0f : 5.0f);
                drawLine(worldMat, buf, camPos, wx - r, gy, wz, wx, gy, wz - r, col, 230);
                drawLine(worldMat, buf, camPos, wx, gy, wz - r, wx + r, gy, wz, col, 230);
                drawLine(worldMat, buf, camPos, wx + r, gy, wz, wx, gy, wz + r, col, 230);
                drawLine(worldMat, buf, camPos, wx, gy, wz + r, wx - r, gy, wz, col, 230);

                if (target.isMetro()) {
                    drawLine(worldMat, buf, camPos, wx, wy + 1.0, wz, wx, wy + 48.0, wz, col, 200);
                    drawLine(worldMat, buf, camPos, wx - 0.75, wy + 48.0, wz, wx + 1.75, wy + 48.0, wz, col, 255);
                    drawLine(worldMat, buf, camPos, wx, wy + 48.0, wz - 0.75, wx, wy + 48.0, wz + 1.75, col, 255);
                } else {
                    drawLine(worldMat, buf, camPos, wx, wy + 0.2, wz, wx, wy + 7.0, wz, col, 230);
                }
                BufferUploader.drawWithShader(buf.end());
                RenderSystem.lineWidth(1.0f);
                RenderSystem.enableCull();
                RenderSystem.disableBlend();

                double distToTarget = target.distanceTo(client.player.getX(), client.player.getZ());
                String prefix = (target.lineName != null && !target.lineName.isEmpty()) ? "[" + target.lineName + "] " : "";
                String signText = prefix + target.title + " | " + NavText.distance(distToTarget);
                double labelY = target.isMetro() ? wy + 52.0 : wy + 9.0;

                matrices.pushPose();
                matrices.translate(wx - camPos.x, labelY - camPos.y, wz - camPos.z);
                matrices.mulPose(camera.rotation());
                matrices.scale(-0.03f, -0.03f, 0.03f);
                Matrix4f mat = matrices.last().pose();
                Font font = client.font;
                FormattedCharSequence ordered = Component.literal(signText).getVisualOrderText();
                float tw = (float) font.width(ordered);
                font.drawInBatch(
                        ordered,
                        -tw / 2.0f,
                        0.0f,
                        -1,
                        false,
                        mat,
                        client.renderBuffers().bufferSource(),
                        Font.DisplayMode.SEE_THROUGH,
                        -2013265920,
                        15728880
                );
                matrices.popPose();
            }
        } catch (Throwable ignored) {
        }
    }

    private static double yOffset(NavigationSession.Waypoint wp) {
        return wp.isMetro() ? 2.0 : 0.4;
    }

    private static void drawLine(
            Matrix4f mat,
            BufferBuilder buf,
            Vec3 camPos,
            double x0,
            double y0,
            double z0,
            double x1,
            double y1,
            double z1,
            int rgb,
            int alpha
    ) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        buf.vertex(mat, (float) (x0 - camPos.x), (float) (y0 - camPos.y), (float) (z0 - camPos.z))
                .color(r, g, b, alpha).endVertex();
        buf.vertex(mat, (float) (x1 - camPos.x), (float) (y1 - camPos.y), (float) (z1 - camPos.z))
                .color(r, g, b, alpha).endVertex();
    }
}
