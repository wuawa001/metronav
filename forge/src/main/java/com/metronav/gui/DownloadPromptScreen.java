package com.metronav.gui;

import net.minecraft.Util;
import net.minecraft.network.chat.Component;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;

public class DownloadPromptScreen extends Screen {
    private static final String MTR_URL = "https://modrinth.com/mod/minecraft-transit-railway";

    public DownloadPromptScreen() {
        super(Component.literal("需要 MTR 模组"));
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int x0 = cx - 120;
        int cy = this.height / 2;
        Button dl = Button.builder(
                Component.literal("打开 MTR 下载页（Modrinth）"),
                b -> Util.getPlatform().openUri(MTR_URL))
                .bounds(x0, cy + 8, 240, 20)
                .build();
        Button close = Button.builder(
                Component.literal("关闭"),
                b -> this.onClose())
                .bounds(x0, cy + 32, 240, 20)
                .build();
        this.addRenderableWidget(dl);
        this.addRenderableWidget(close);
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float delta) {
        super.render(g, mouseX, mouseY, delta);
        int cx = this.width / 2;
        int cy = this.height / 2;
        NavTheme.drawRoundedCard(g, cx - 145, cy - 64, 290, 66, NavTheme.BG_CARD, NavTheme.BORDER_BRIGHT);
        g.fill(cx - 143, cy - 63, cx + 143, cy - 60, NavTheme.SIGN_AMBER);
        g.drawCenteredString(this.font, "未检测到 MTR 轨道交通模组", cx, cy - 52, NavTheme.TEXT_AMBER);
        g.drawCenteredString(this.font, "地铁导航需要 MTR (Minecraft Transit Railway) 4.0.5+", cx, cy - 38, NavTheme.TEXT_PRIMARY);
        g.drawCenteredString(this.font, "下载后放入 mods 文件夹并重启游戏即可使用地铁导航", cx, cy - 25, NavTheme.TEXT_SECONDARY);
        g.drawCenteredString(this.font, "（未安装 MTR 时仍可在地图中直接点选使用步行导航）", cx, cy - 12, NavTheme.TEXT_MUTED);
    }
}
