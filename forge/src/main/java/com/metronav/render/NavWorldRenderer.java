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
            int curIdx = session.currentIndex();
            int totalWps = session.waypointCount();
            NavigationSession.Waypoint target = session.currentTarget();
            if (curIdx >= totalWps || target == null) {
                return;
            }
            int remCount = totalWps - curIdx;

            Vec3 camPos = camera.getPosition();
            Matrix4f worldMat = matrices.last().pose();

            if (cfg.pathLineEnabled) {
                double px = client.player.getX();
                double py = client.player.getY() + 0.35;
                double pz = client.player.getZ();
                double ty = target.y + yOffset(target);
                int targetCol = target.lineColor != 0 ? target.lineColor : 0x00E5FF;

                BufferBuilder buf = Tesselator.getInstance().getBuilder();
                RenderSystem.enableBlend();
                RenderSystem.defaultBlendFunc();
                RenderSystem.disableCull();
                RenderSystem.setShader(GameRenderer::getPositionColorShader);
                RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
                try {
                    if (target.isDrive()) {
                        if (!target.disconnected) {
                        // 车道级 3D 地面半透明发光光毯
                        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
                        double pyDrive = client.player.getY() + 0.16;
                        drawLaneRibbonQuad(worldMat, buf, camPos, px, pyDrive, pz,
                                target.x, target.y + 0.16, target.z, 1.25, targetCol, 78);
                        drawLaneRibbonQuad(worldMat, buf, camPos, px, pyDrive + 0.02, pz,
                                target.x, target.y + 0.18, target.z, 0.55, 0x34D399, 65);
                        int segLimit = Math.min(remCount - 1, 28);
                        for (int i = 0; i < segLimit; i++) {
                            NavigationSession.Waypoint a = session.waypointAt(curIdx + i);
                            NavigationSession.Waypoint b = session.waypointAt(curIdx + i + 1);
                            if (a == null || b == null || a.legIndex != b.legIndex || !a.isDrive() || b.disconnected) continue;
                            int segCol = a.lineColor != 0 ? a.lineColor : 0x10B981;
                            drawLaneRibbonQuad(worldMat, buf, camPos,
                                    a.x, a.y + 0.16, a.z, b.x, b.y + 0.16, b.z, 1.25, segCol, 68);
                            drawLaneRibbonQuad(worldMat, buf, camPos,
                                    a.x, a.y + 0.18, a.z, b.x, b.y + 0.18, b.z, 0.55, 0x34D399, 55);
                        }
                        BufferUploader.drawWithShader(buf.end());

                        // 车道双边高亮引导轨 + 流动前进箭头 (>>>)
                        RenderSystem.lineWidth(4.0f);
                        buf.begin(VertexFormat.Mode.DEBUG_LINES, DefaultVertexFormat.POSITION_COLOR);
                        double phase = ((System.currentTimeMillis() % 900L) / 900.0) * 4.5;
                        drawLaneRailsAndChevrons(worldMat, buf, camPos, px, pyDrive + 0.04, pz,
                                target.x, target.y + 0.20, target.z, 1.25, targetCol, phase);
                        for (int i = 0; i < segLimit; i++) {
                            NavigationSession.Waypoint a = session.waypointAt(curIdx + i);
                            NavigationSession.Waypoint b = session.waypointAt(curIdx + i + 1);
                            if (a == null || b == null || a.legIndex != b.legIndex || !a.isDrive() || b.disconnected) continue;
                            int segCol = a.lineColor != 0 ? a.lineColor : 0x10B981;
                            drawLaneRailsAndChevrons(worldMat, buf, camPos,
                                    a.x, a.y + 0.20, a.z, b.x, b.y + 0.20, b.z, 1.25, segCol, phase);
                        }
                        BufferUploader.drawWithShader(buf.end());
                        }
                    } else {
                        RenderSystem.lineWidth(4.5f);
                        buf.begin(VertexFormat.Mode.DEBUG_LINES, DefaultVertexFormat.POSITION_COLOR);
                        drawLine(worldMat, buf, camPos, px, py, pz,
                                target.x, ty, target.z, targetCol, 235);
                        int walkSegLimit = Math.min(remCount - 1, 64);
                        for (int i = 0; i < walkSegLimit; i++) {
                            NavigationSession.Waypoint a = session.waypointAt(curIdx + i);
                            NavigationSession.Waypoint b = session.waypointAt(curIdx + i + 1);
                            if (a == null || b == null || a.legIndex != b.legIndex) {
                                continue;
                            }
                            int segCol = a.lineColor != 0 ? a.lineColor : 0x00E5FF;
                            drawLine(worldMat, buf, camPos,
                                    a.x, a.y + yOffset(a), a.z,
                                    b.x, b.y + yOffset(b), b.z,
                                    segCol, 185);
                        }
                        BufferUploader.drawWithShader(buf.end());
                    }
                } finally {
                    if (buf.building()) buf.discard();
                    RenderSystem.lineWidth(1.0f);
                    RenderSystem.enableCull();
                    RenderSystem.disableBlend();
                }
            }

            if (cfg.beaconEnabled) {
                double wx = target.x;
                double wy = target.y;
                double wz = target.z;
                int col = target.lineColor != 0 ? target.lineColor : 0x00E5FF;

                BufferBuilder buf = Tesselator.getInstance().getBuilder();
                RenderSystem.enableBlend();
                RenderSystem.defaultBlendFunc();
                RenderSystem.disableCull();
                RenderSystem.setShader(GameRenderer::getPositionColorShader);
                RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
                try {
                    buf.begin(VertexFormat.Mode.DEBUG_LINES, DefaultVertexFormat.POSITION_COLOR);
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
                } finally {
                    if (buf.building()) buf.discard();
                    RenderSystem.lineWidth(1.0f);
                    RenderSystem.enableCull();
                    RenderSystem.disableBlend();
                }

                double distToTarget = target.distanceTo(client.player.getX(), client.player.getZ());
                String prefix = (target.lineName != null && !target.lineName.isEmpty()) ? "[" + target.lineName + "] " : "";
                String signText = prefix + target.title + " | " + NavText.distance(distToTarget);
                double labelY = target.isMetro() ? wy + 52.0 : wy + 9.0;

                matrices.pushPose();
                try {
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
                } finally {
                    matrices.popPose();
                }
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

    private static void drawLaneRibbonQuad(Matrix4f mat, BufferBuilder buf, Vec3 camPos,
                                           double x0, double y0, double z0,
                                           double x1, double y1, double z1,
                                           double halfW, int rgb, int alpha) {
        double dx = x1 - x0;
        double dz = z1 - z0;
        double len = Math.hypot(dx, dz);
        if (len < 0.25) return;
        double nx = (-dz / len) * halfW;
        double nz = (dx / len) * halfW;
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        buf.vertex(mat, (float) (x0 - nx - camPos.x), (float) (y0 - camPos.y), (float) (z0 - nz - camPos.z)).color(r, g, b, alpha).endVertex();
        buf.vertex(mat, (float) (x0 + nx - camPos.x), (float) (y0 - camPos.y), (float) (z0 + nz - camPos.z)).color(r, g, b, alpha).endVertex();
        buf.vertex(mat, (float) (x1 + nx - camPos.x), (float) (y1 - camPos.y), (float) (z1 + nz - camPos.z)).color(r, g, b, alpha).endVertex();
        buf.vertex(mat, (float) (x1 - nx - camPos.x), (float) (y1 - camPos.y), (float) (z1 - nz - camPos.z)).color(r, g, b, alpha).endVertex();
    }

    private static void drawLaneRailsAndChevrons(Matrix4f mat, BufferBuilder buf, Vec3 camPos,
                                                 double x0, double y0, double z0,
                                                 double x1, double y1, double z1,
                                                 double halfW, int rgb, double phase) {
        double dx = x1 - x0;
        double dz = z1 - z0;
        double len = Math.hypot(dx, dz);
        if (len < 0.35) return;
        double ux = dx / len;
        double uz = dz / len;
        double rx = -uz;
        double rz = ux;
        // 左右车道边线
        drawLine(mat, buf, camPos, x0 - rx * halfW, y0, z0 - rz * halfW, x1 - rx * halfW, y1, z1 - rz * halfW, rgb, 225);
        drawLine(mat, buf, camPos, x0 + rx * halfW, y0, z0 + rz * halfW, x1 + rx * halfW, y1, z1 + rz * halfW, rgb, 225);
        // 流动前进 V 型箭头 (>>>)
        double step = 4.5;
        double arrowW = halfW * 0.62;
        double arrowBack = 0.85;
        for (double d = phase; d < len - 0.6; d += step) {
            double t = d / len;
            double ax = x0 + dx * t;
            double ay = y0 + (y1 - y0) * t + 0.03;
            double az = z0 + dz * t;
            double bx = ax - ux * arrowBack;
            double bz = az - uz * arrowBack;
            drawLine(mat, buf, camPos, bx - rx * arrowW, ay, bz - rz * arrowW, ax, ay, az, 0xECFDF5, 240);
            drawLine(mat, buf, camPos, bx + rx * arrowW, ay, bz + rz * arrowW, ax, ay, az, 0xECFDF5, 240);
        }
    }
}
