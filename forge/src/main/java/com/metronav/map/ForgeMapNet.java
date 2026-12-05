package com.metronav.map;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.client.Minecraft;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.event.EventNetworkChannel;

/**
 * Forge 1.20.1 Plugin Channel ({@code metronav:map}) 桥接适配器。
 */
public final class ForgeMapNet {
    private static boolean initialized = false;

    private ForgeMapNet() {
    }

    public static void init() {
        if (initialized) {
            return;
        }
        initialized = true;
        try {
            EventNetworkChannel channel = NetworkRegistry.newEventChannel(
                    ServerMapSync.CHANNEL,
                    () -> "1",
                    v -> true,
                    v -> true
            );
            channel.addListener((NetworkEvent.ServerCustomPayloadEvent event) -> {
                try {
                    FriendlyByteBuf fbuf = event.getPayload();
                    if (fbuf != null) {
                        ByteBuf raw = fbuf;
                        int len = raw.readableBytes();
                        if (len > 0) {
                            byte[] data = new byte[len];
                            raw.readBytes(data);
                            ServerMapSync.get().onPacketReceived(data);
                        }
                    }
                } catch (Throwable ignored) {
                }
                try {
                    NetworkEvent.Context ctx = event.getSource().get();
                    if (ctx != null) {
                        ctx.setPacketHandled(true);
                    }
                } catch (Throwable ignored) {
                }
            });
            ServerMapSync.setSender(payload -> {
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && mc.getConnection() != null) {
                    FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(payload));
                    mc.getConnection().send(new ServerboundCustomPayloadPacket(ServerMapSync.CHANNEL, buf));
                }
            });
        } catch (Throwable t) {
            System.out.println("[MetroNav] Forge 1.20.1 map sync channel init skipped: " + t.getMessage());
        }
    }
}
