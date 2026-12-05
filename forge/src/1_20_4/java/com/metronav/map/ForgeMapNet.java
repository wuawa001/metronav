package com.metronav.map;

import io.netty.buffer.ByteBuf;
import java.lang.reflect.Method;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * Forge 1.20.4 Plugin Channel ({@code metronav:map}) 桥接适配器。
 * 使用 MC 1.20.4 原生 CustomPacketPayload 发包，并通过反射挂接 Forge 49.x ChannelBuilder 接收服务端地图包。
 */
public final class ForgeMapNet {
    private static boolean initialized = false;

    private ForgeMapNet() {
    }

    private static final class RawPayload implements CustomPacketPayload {
        private final byte[] bytes;

        RawPayload(byte[] bytes) {
            this.bytes = bytes;
        }

        @Override
        public void write(FriendlyByteBuf buf) {
            ByteBuf raw = buf;
            raw.writeBytes(this.bytes);
        }

        @Override
        public ResourceLocation id() {
            return ServerMapSync.CHANNEL;
        }
    }

    public static void init() {
        if (initialized) {
            return;
        }
        initialized = true;
        try {
            Class<?> cbCls = Class.forName("net.minecraftforge.network.ChannelBuilder");
            Object builder = cbCls.getMethod("named", ResourceLocation.class).invoke(null, ServerMapSync.CHANNEL);
            builder = builder.getClass().getMethod("optional").invoke(builder);
            Object ch = builder.getClass().getMethod("eventNetworkChannel").invoke(builder);
            Consumer<Object> listener = event -> {
                try {
                    Method getPayload = event.getClass().getMethod("getPayload");
                    Object payloadObj = getPayload.invoke(event);
                    if (payloadObj instanceof ByteBuf raw) {
                        int len = raw.readableBytes();
                        if (len > 0) {
                            byte[] data = new byte[len];
                            raw.readBytes(data);
                            ServerMapSync.get().onPacketReceived(data);
                        }
                    }
                    Method getSrc = event.getClass().getMethod("getSource");
                    Object ctx = getSrc.invoke(event);
                    if (ctx != null) {
                        ctx.getClass().getMethod("setPacketHandled", boolean.class).invoke(ctx, true);
                    }
                } catch (Throwable ignored) {
                }
            };
            ch.getClass().getMethod("addListener", Consumer.class).invoke(ch, listener);
            ServerMapSync.setSender(payload -> {
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && mc.getConnection() != null) {
                    mc.getConnection().send(new ServerboundCustomPayloadPacket(new RawPayload(payload)));
                }
            });
        } catch (Throwable t) {
            System.out.println("[MetroNav] Forge 1.20.4 map sync channel init skipped: " + t.getMessage());
        }
    }
}
