package com.metronav.map;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;

/**
 * Pure read-only reflection bridge (Mojang Official Mappings / MC 1.20.4)
 * Renders Xaero's World Map 1.40.x live in-memory GPU textures (LeafRegionTexture.getGlColorTexture())
 * directly over disk-backed tiles using Xaero's own no-alpha-test map shader so outdoor pixels
 * (whose alpha channel stores blockLight == 0) are never discarded by vanilla position_tex.fsh.
 */
public final class XaeroLiveBridge {
    private static boolean initialized = false;
    private static boolean available = false;

    private static Method mGetCurrentSession;
    private static Method mGetMapProcessor;
    private static Method mIsMapWorldUsable;
    private static Method mGetMapWorld;
    private static Method mGetCurrentDimension;
    private static Method mGetLayeredMapRegions;
    private static Method mGetLeaf;
    private static Method mGetTexture;
    private static Method mGetGlColorTexture;
    private static Method mGetTileChunk;
    private static Method mHasHadTerrain;
    private static MethodHandle mhGetLeaf;
    private static MethodHandle mhGetTexture;
    private static MethodHandle mhGetGlColorTexture;
    private static MethodHandle mhGetTileChunk;
    private static MethodHandle mhHasHadTerrain;
    private static Method mGetMainId;
    private static Method mGetMainFolderPath;
    private static Method mGetCurrentMultiworld;
    private static Method mGetDimId;

    private static Method mEnsureShaders;
    private static Field fWorldMapShader;
    private static Field fFallbackShader;
    private static Method mSetBrightness;
    private static Method mSetWithLight;

    private XaeroLiveBridge() {
    }

    private static void ensureInit() {
        if (initialized) {
            return;
        }
        initialized = true;
        try {
            Class<?> cSession = Class.forName("xaero.map.WorldMapSession");
            Class<?> cProc = Class.forName("xaero.map.MapProcessor");
            Class<?> cWorld = Class.forName("xaero.map.world.MapWorld");
            Class<?> cDim = Class.forName("xaero.map.world.MapDimension");
            Class<?> cLayered = Class.forName("xaero.map.region.LayeredRegionManager");
            Class<?> cRegion = Class.forName("xaero.map.region.MapRegion");
            Class<?> cLeafTex = Class.forName("xaero.map.region.texture.LeafRegionTexture");
            Class<?> cRegTex = Class.forName("xaero.map.region.texture.RegionTexture");
            Class<?> cTileChunk = Class.forName("xaero.map.region.MapTileChunk");

            mGetCurrentSession = cSession.getMethod("getCurrentSession");
            mGetMapProcessor = cSession.getMethod("getMapProcessor");
            mIsMapWorldUsable = cProc.getMethod("isMapWorldUsable");
            mGetMapWorld = cProc.getMethod("getMapWorld");
            mGetCurrentDimension = cWorld.getMethod("getCurrentDimension");
            mGetLayeredMapRegions = cDim.getMethod("getLayeredMapRegions");
            mGetLeaf = cLayered.getMethod("getLeaf", int.class, int.class, int.class);
            mGetTexture = cRegion.getMethod("getTexture", int.class, int.class);
            mGetGlColorTexture = cRegTex.getMethod("getGlColorTexture");
            mGetTileChunk = cLeafTex.getMethod("getTileChunk");
            mHasHadTerrain = cTileChunk.getMethod("hasHadTerrain");
            try {
                MethodHandles.Lookup lk = MethodHandles.publicLookup();
                mhGetLeaf = lk.unreflect(mGetLeaf);
                mhGetTexture = lk.unreflect(mGetTexture);
                mhGetGlColorTexture = lk.unreflect(mGetGlColorTexture);
                mhGetTileChunk = lk.unreflect(mGetTileChunk);
                mhHasHadTerrain = lk.unreflect(mHasHadTerrain);
            } catch (Throwable ignored) {
            }
            try {
                mGetMainId = cWorld.getMethod("getMainId");
            } catch (Throwable ignored) {
            }
            try {
                mGetMainFolderPath = cDim.getMethod("getMainFolderPath");
            } catch (Throwable ignored) {
            }
            try {
                mGetCurrentMultiworld = cDim.getMethod("getCurrentMultiworld");
            } catch (Throwable ignored) {
            }
            try {
                mGetDimId = cDim.getMethod("getDimId");
            } catch (Throwable ignored) {
            }

            initShaderReflection();
            available = (fWorldMapShader != null || fFallbackShader != null);
        } catch (Throwable ignored) {
            available = false;
        }
    }

    public static boolean isLiveUsable() {
        ensureInit();
        if (!available) {
            return false;
        }
        try {
            Object session = mGetCurrentSession.invoke(null);
            if (session == null) return false;
            Object proc = mGetMapProcessor.invoke(session);
            if (proc == null || !Boolean.TRUE.equals(mIsMapWorldUsable.invoke(proc))) return false;
            Object mapWorld = mGetMapWorld.invoke(proc);
            if (mapWorld == null) return false;
            Object dim = mGetCurrentDimension.invoke(mapWorld);
            return dim != null && mGetLayeredMapRegions.invoke(dim) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String getActiveWorldKey() {
        ensureInit();
        if (mGetCurrentSession == null || mGetMapProcessor == null || mGetMapWorld == null || mGetCurrentDimension == null) {
            return "";
        }
        try {
            Object session = mGetCurrentSession.invoke(null);
            if (session == null) return "";
            Object proc = mGetMapProcessor.invoke(session);
            if (proc == null || !Boolean.TRUE.equals(mIsMapWorldUsable.invoke(proc))) return "";
            Object mapWorld = mGetMapWorld.invoke(proc);
            if (mapWorld == null) return "";
            Object dim = mGetCurrentDimension.invoke(mapWorld);
            if (dim == null) return "";
            String mainId = mGetMainId != null ? String.valueOf(mGetMainId.invoke(mapWorld)) : "";
            String dimId = mGetDimId != null ? String.valueOf(mGetDimId.invoke(dim)) : "";
            String mw = mGetCurrentMultiworld != null ? String.valueOf(mGetCurrentMultiworld.invoke(dim)) : "";
            return mainId + "|" + dimId + "|" + mw;
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static Path getActiveDimensionDir() {
        ensureInit();
        if (mGetCurrentSession == null || mGetMapProcessor == null || mGetMapWorld == null || mGetCurrentDimension == null) {
            return null;
        }
        try {
            Object session = mGetCurrentSession.invoke(null);
            if (session == null) return null;
            Object proc = mGetMapProcessor.invoke(session);
            if (proc == null || !Boolean.TRUE.equals(mIsMapWorldUsable.invoke(proc))) return null;
            Object mapWorld = mGetMapWorld.invoke(proc);
            if (mapWorld == null) return null;
            Object dim = mGetCurrentDimension.invoke(mapWorld);
            if (dim == null || mGetMainFolderPath == null) return null;
            Object folderObj = mGetMainFolderPath.invoke(dim);
            if (!(folderObj instanceof Path)) return null;
            Path dimFolder = (Path) folderObj;
            if (mGetCurrentMultiworld != null) {
                Object mwObj = mGetCurrentMultiworld.invoke(dim);
                if (mwObj instanceof String) {
                    String mw = (String) mwObj;
                    if (!mw.isEmpty()) {
                        try {
                            Path mwDir = dimFolder.resolve(mw);
                            if (Files.isDirectory(mwDir, new LinkOption[0])) {
                                return mwDir;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            return Files.isDirectory(dimFolder, new LinkOption[0]) ? dimFolder : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void initShaderReflection() {
        String[] shaderClassNames = new String[]{
                "xaero.lib.client.graphics.shader.LibShaders",
                "xaero.map.graphics.shader.MapShaders"
        };
        for (String clsName : shaderClassNames) {
            try {
                Class<?> cShaders = Class.forName(clsName);
                try {
                    mEnsureShaders = cShaders.getMethod("ensureShaders");
                } catch (Throwable ignored) {
                }
                try {
                    Field f = cShaders.getField("WORLD_MAP");
                    fWorldMapShader = f;
                    Class<?> wmType = f.getType();
                    try {
                        mSetBrightness = wmType.getMethod("setBrightness", float.class);
                    } catch (Throwable ignored) {
                    }
                    try {
                        mSetWithLight = wmType.getMethod("setWithLight", boolean.class);
                    } catch (Throwable ignored) {
                    }
                } catch (Throwable ignored) {
                }
                for (String fbName : new String[]{"WORLD_MAP_BRANCH", "POSITION_TEX_NO_ALPHA_TEST_NO_BLEND"}) {
                    try {
                        fFallbackShader = cShaders.getField(fbName);
                        break;
                    } catch (Throwable ignored) {
                    }
                }
                if (fWorldMapShader != null || fFallbackShader != null) {
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static ShaderInstance resolveMapShader() {
        try {
            if (mEnsureShaders != null) {
                mEnsureShaders.invoke(null);
            }
        } catch (Throwable ignored) {
        }
        if (fWorldMapShader != null) {
            try {
                Object obj = fWorldMapShader.get(null);
                if (obj instanceof ShaderInstance) {
                    if (mSetBrightness != null) {
                        mSetBrightness.invoke(obj, 1.0F);
                    }
                    if (mSetWithLight != null) {
                        mSetWithLight.invoke(obj, Boolean.FALSE);
                    }
                    return (ShaderInstance) obj;
                }
            } catch (Throwable ignored) {
            }
        }
        if (fFallbackShader != null) {
            try {
                Object obj = fFallbackShader.get(null);
                if (obj instanceof ShaderInstance) {
                    return (ShaderInstance) obj;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /**
     * Call inside MapScreen.render(...) AFTER drawing disk tiles and BEFORE drawing MTR routes/stations.
     */
    public static void drawLiveRegions(
            GuiGraphics guiGraphics,
            double viewCX,
            double viewCZ,
            double zoom,
            int cx,
            int cy,
            int screenW,
            int screenH,
            int topY
    ) {
        drawLiveRegions(guiGraphics, viewCX, viewCZ, zoom, zoom, cx, cy, screenW, screenH, topY);
    }

    public static void drawLiveRegions(
            GuiGraphics guiGraphics,
            double viewCX,
            double viewCZ,
            double zoom,
            double zoomZ,
            int cx,
            int cy,
            int screenW,
            int screenH,
            int topY
    ) {
        ensureInit();
        if (!available || zoom <= 0.0 || zoomZ <= 0.0) {
            return;
        }
        ShaderInstance mapShader = resolveMapShader();
        if (mapShader == null) {
            return;
        }
        try {
            Object session = mGetCurrentSession.invoke(null);
            if (session == null) return;
            Object proc = mGetMapProcessor.invoke(session);
            if (proc == null || !Boolean.TRUE.equals(mIsMapWorldUsable.invoke(proc))) return;
            Object mapWorld = mGetMapWorld.invoke(proc);
            if (mapWorld == null) return;
            Object dim = mGetCurrentDimension.invoke(mapWorld);
            if (dim == null) return;
            Object layered = mGetLayeredMapRegions.invoke(dim);
            if (layered == null) return;

            double worldMinX = viewCX - cx / zoom;
            double worldMaxX = viewCX + (screenW - cx) / zoom;
            double worldMinZ = viewCZ + (topY - cy) / zoomZ;
            double worldMaxZ = viewCZ + (screenH - cy) / zoomZ;

            int minRx = Math.floorDiv((int) Math.floor(worldMinX), 512);
            int maxRx = Math.floorDiv((int) Math.ceil(worldMaxX), 512);
            int minRz = Math.floorDiv((int) Math.floor(worldMinZ), 512);
            int maxRz = Math.floorDiv((int) Math.ceil(worldMaxZ), 512);

            if ((long) (maxRx - minRx + 1) * (long) (maxRz - minRz + 1) > 900L) {
                return;
            }

            Matrix4f mat = guiGraphics.pose().last().pose();
            Tesselator tess = Tesselator.getInstance();
            BufferBuilder buf = tess.getBuilder();

            MapCache mapCache = MapCache.get();
            Minecraft mc = Minecraft.getInstance();
            boolean hasPlayer = mc != null && mc.player != null;
            int playerRx = hasPlayer ? Math.floorDiv((int) Math.floor(mc.player.getX()), 512) : 0;
            int playerRz = hasPlayer ? Math.floorDiv((int) Math.floor(mc.player.getZ()), 512) : 0;

            final ShaderInstance activeShader = mapShader;
            RenderSystem.setShader(() -> activeShader);
            RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
            RenderSystem.disableBlend();

            try {
                for (int rx = minRx; rx <= maxRx; rx++) {
                    for (int rz = minRz; rz <= maxRz; rz++) {
                        // Disk RegionTiles already draw each 512x512 region in 1 draw call; only overlay
                        // Xaero's 64x64 live GPU subtiles on the player's own region or where no disk tile exists.
                        if (mapCache.hasRegionTile(rx, rz)) {
                            if (!hasPlayer || rx != playerRx || rz != playerRz) {
                                continue;
                            }
                        }
                        // Integer.MAX_VALUE is Xaero's surface caveLayer constant
                        Object region = mhGetLeaf != null
                                ? mhGetLeaf.invoke(layered, Integer.MAX_VALUE, rx, rz)
                                : mGetLeaf.invoke(layered, Integer.MAX_VALUE, rx, rz);
                        if (region == null) {
                            continue;
                        }
                        int baseX = rx * 512;
                        int baseZ = rz * 512;
                        for (int tx = 0; tx < 8; tx++) {
                            double tileWorldX = baseX + tx * 64;
                            double ox = cx + (tileWorldX - viewCX) * zoom;
                            double oxEnd = cx + (tileWorldX + 64.0 - viewCX) * zoom;
                            if (oxEnd <= 0.0 || ox >= screenW) {
                                continue;
                            }
                            for (int tz = 0; tz < 8; tz++) {
                                double tileWorldZ = baseZ + tz * 64;
                                double oz = cy + (tileWorldZ - viewCZ) * zoomZ;
                                double ozEnd = cy + (tileWorldZ + 64.0 - viewCZ) * zoomZ;
                                if (ozEnd <= topY || oz >= screenH) {
                                    continue;
                                }
                                Object tex = mhGetTexture != null
                                        ? mhGetTexture.invoke(region, tx, tz)
                                        : mGetTexture.invoke(region, tx, tz);
                                if (tex == null) {
                                    continue;
                                }
                                Object chunk = mhGetTileChunk != null
                                        ? mhGetTileChunk.invoke(tex)
                                        : mGetTileChunk.invoke(tex);
                                if (chunk != null) {
                                    boolean had = mhHasHadTerrain != null
                                            ? (boolean) mhHasHadTerrain.invoke(chunk)
                                            : Boolean.TRUE.equals(mHasHadTerrain.invoke(chunk));
                                    if (!had) continue;
                                }
                                int glTex = mhGetGlColorTexture != null
                                        ? (int) mhGetGlColorTexture.invoke(tex)
                                        : ((Integer) mGetGlColorTexture.invoke(tex)).intValue();
                                if (glTex <= 0) {
                                    continue;
                                }

                                double x0 = Math.max(0.0, ox);
                                double x1 = Math.min(screenW, oxEnd);
                                double y0 = Math.max(topY, oz);
                                double y1 = Math.min(screenH, ozEnd);
                                if (x1 <= x0 || y1 <= y0) {
                                    continue;
                                }
                                float u0 = (float) ((x0 - ox) / (oxEnd - ox));
                                float u1 = (float) ((x1 - ox) / (oxEnd - ox));
                                float v0 = (float) ((y0 - oz) / (ozEnd - oz));
                                float v1 = (float) ((y1 - oz) / (ozEnd - oz));

                                float fx0 = (float) x0;
                                float fx1 = (float) x1;
                                float fy0 = (float) y0;
                                float fy1 = (float) y1;

                                RenderSystem.setShaderTexture(0, glTex);
                                buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
                                buf.vertex(mat, fx0, fy1, 0.0F).uv(u0, v1).endVertex();
                                buf.vertex(mat, fx1, fy1, 0.0F).uv(u1, v1).endVertex();
                                buf.vertex(mat, fx1, fy0, 0.0F).uv(u1, v0).endVertex();
                                buf.vertex(mat, fx0, fy0, 0.0F).uv(u0, v0).endVertex();
                                BufferUploader.drawWithShader(buf.end());
                            }
                        }
                    }
                }
            } finally {
                RenderSystem.setShader(GameRenderer::getPositionTexShader);
                RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
                RenderSystem.defaultBlendFunc();
                RenderSystem.disableBlend();
            }
        } catch (Throwable ignored) {
        }
    }
}
