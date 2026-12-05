package com.metronav;

import com.metronav.gui.MapScreenImpl;
import com.metronav.map.ServerMapSync;
import com.metronav.nav.NavigationSession;
import com.metronav.render.NavHud;
import com.metronav.render.NavWorldRenderer;
import com.mojang.blaze3d.platform.InputConstants;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.FriendlyByteBuf;
import org.lwjgl.glfw.GLFW;

public final class MetroNavClient implements ClientModInitializer {
    public static KeyMapping openMapKey;

    @Override
    public void onInitializeClient() {
        MetroNavConfig.load();
        openMapKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.metronav.open", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_N, "category.metronav"));

        ClientPlayNetworking.registerGlobalReceiver(ServerMapSync.CHANNEL, (client, handler, buf, responseSender) -> {
            ByteBuf raw = buf;
            int len = raw.readableBytes();
            if (len > 0) {
                byte[] data = new byte[len];
                raw.readBytes(data);
                ServerMapSync.get().onPacketReceived(data);
            }
        });
        ServerMapSync.setSender(payload -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getConnection() != null) {
                FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(payload));
                ClientPlayNetworking.send(ServerMapSync.CHANNEL, buf);
            }
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openMapKey.consumeClick()) {
                if (client.level != null && client.player != null) {
                    Minecraft.getInstance().setScreen(new MapScreenImpl());
                }
            }
            ServerMapSync.get().tick(client);
            NavigationSession.get().tick(client);
            MtrBridge.tick(client);
        });

        HudRenderCallback.EVENT.register((guiGraphics, tickDelta) -> NavHud.render(guiGraphics));
        WorldRenderEvents.AFTER_TRANSLUCENT.register(NavWorldRenderer::render);
    }
}
