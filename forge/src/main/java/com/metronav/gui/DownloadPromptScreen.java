package com.metronav.gui;

import com.metronav.I18n;
import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public class DownloadPromptScreen extends Screen {
    private static final String MTR_URL = "https://modrinth.com/mod/minecraft-transit-railway";

    public DownloadPromptScreen() {
        super(Component.literal(I18n.tr("metronav.download.title")));
    }

    private int[] rectDownloadBtn() {
        int cx = this.width / 2;
        int cy = this.height / 2;
        return new int[]{cx - 120, cy + 12, 240, 22};
    }

    private int[] rectCloseBtn() {
        int cx = this.width / 2;
        int cy = this.height / 2;
        return new int[]{cx - 120, cy + 38, 240, 22};
    }

    private static boolean hit(int[] r, double mx, double my) {
        return mx >= r[0] && mx < r[0] + r[2] && my >= r[1] && my < r[1] + r[3];
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float delta) {
        super.render(g, mouseX, mouseY, delta);
        g.fillGradient(0, 0, this.width, this.height, NavTheme.screenBackdropTop(), NavTheme.screenBackdropBottom());
        int cx = this.width / 2;
        int cy = this.height / 2;
        NavTheme.drawGlassPanel(g, cx - 160, cy - 68, 320, 138, NavTheme.borderBright(), NavTheme.SIGN_AMBER);
        NavTheme.drawCenteredText(g, this.font, NavTheme.truncate(this.font, I18n.tr("metronav.download.heading"), 304), cx, cy - 54, NavTheme.textAmber());
        NavTheme.drawCenteredText(g, this.font, NavTheme.truncate(this.font, I18n.tr("metronav.download.line1"), 304), cx, cy - 38, NavTheme.textPrimary());
        NavTheme.drawCenteredText(g, this.font, NavTheme.truncate(this.font, I18n.tr("metronav.download.line2"), 304), cx, cy - 24, NavTheme.textSecondary());
        NavTheme.drawCenteredText(g, this.font, NavTheme.truncate(this.font, I18n.tr("metronav.download.line3"), 304), cx, cy - 10, NavTheme.textMuted());

        int[] rDl = rectDownloadBtn();
        int[] rCl = rectCloseBtn();
        NavTheme.drawGlassButton(g, this.font, rDl[0], rDl[1], rDl[2], rDl[3],
                I18n.tr("metronav.download.btn_open"), hit(rDl, mouseX, mouseY), true, NavTheme.SIGN_BLUE);
        NavTheme.drawGlassButton(g, this.font, rCl[0], rCl[1], rCl[2], rCl[3],
                I18n.tr("metronav.download.btn_close"), hit(rCl, mouseX, mouseY), false, 0);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0) {
            if (hit(rectDownloadBtn(), mouseX, mouseY)) {
                Util.getPlatform().openUri(MTR_URL);
                return true;
            }
            if (hit(rectCloseBtn(), mouseX, mouseY)) {
                this.onClose();
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }
}
