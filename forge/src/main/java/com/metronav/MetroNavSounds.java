package com.metronav;

import com.mojang.text2speech.Narrator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.client.sounds.WeighedSoundEvents;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.RandomSource;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯地铁动态报站音效引擎（支持报出真实下一站站名与全部可换乘线路，不触发步行/驾车语音）。
 *
 * <p>三层零失效播报机制，保证全球任意玩家、任意服务器均可正常使用：
 * <ol>
 *   <li><b>拟真三语拼接 PA</b>：当资源包（含内置）存在该站名与线路的普通话/粤语/英文语音切片时，
 *       按真实粤港澳地铁广播结构无缝串联播放「叮咚 -> 播报词 -> 真实站名 -> 可换乘线路」。</li>
 *   <li><b>跨平台动态实时朗读</b>：遇到任意新站或其他服务器未知站名时，先播放地铁叮咚音，
 *       再调用 Minecraft 内置跨平台 {@link Narrator} 实时读出真实站名与可换乘线路（无需开启系统无障碍旁白）。</li>
 *   <li><b>通用三语兜底</b>：若极少数无语音后端的 Linux 环境 {@code Narrator.active()} 为 false，
 *       自动回退播放通用三语地铁报站 `.ogg`，顶部车厢横幅同步显示站名与换乘线路。</li>
 * </ol>
 */
public final class MetroNavSounds {
    public enum Kind {
        NEXT_STATION,
        PRE_ALIGHT,
        ARRIVED_ALIGHT,
        PRE_TRANSFER,
        ARRIVED_TRANSFER
    }

    public static final ResourceLocation NAV_NEXT_STATION = new ResourceLocation("metronav", "nav.next_station");
    public static final ResourceLocation NAV_PRE_ALIGHT = new ResourceLocation("metronav", "nav.pre_alight");
    public static final ResourceLocation NAV_ARRIVED_ALIGHT = new ResourceLocation("metronav", "nav.arrived_alight");
    public static final ResourceLocation NAV_PRE_TRANSFER = new ResourceLocation("metronav", "nav.pre_transfer");
    public static final ResourceLocation NAV_ARRIVED_TRANSFER = new ResourceLocation("metronav", "nav.arrived_transfer");

    private static final String[] PA_LANGS = {"zh", "yue", "en"};
    private static final String[] PA_LANG_ZH_ONLY = {"zh"};
    private static final Pattern NUM_LINE_PAT = Pattern.compile("^(?:line\\s*)?(\\d{1,2})(?:\\s*(?:号线|號線|号線|线|線))?$", Pattern.CASE_INSENSITIVE);
    private static final RandomSource RNG = RandomSource.create();

    private static final class QueueItem {
        final ResourceLocation soundId;
        final String narratorText;
        final int pauseTicksAfter;

        QueueItem(ResourceLocation soundId, String narratorText, int pauseTicksAfter) {
            this.soundId = soundId;
            this.narratorText = narratorText;
            this.pauseTicksAfter = pauseTicksAfter;
        }
    }

    private static final Queue<QueueItem> QUEUE = new ArrayDeque<>();
    private static SoundInstance activeSound;
    private static int activeTicks = 0;
    private static int waitTicks = 0;
    private static int pendingPauseAfter = 0;

    private MetroNavSounds() {}

    /** 每客户端 tick 驱动串联语音队列（在 NavigationSession.tick 顶部调用）。 */
    public static void tick(Minecraft client) {
        if (client == null) {
            return;
        }
        SoundManager sm = client.getSoundManager();
        if (activeSound != null) {
            activeTicks++;
            boolean playing = false;
            try {
                playing = sm != null && sm.isActive(activeSound);
            } catch (Throwable ignored) {
            }
            if (playing && activeTicks < 260) {
                return;
            }
            activeSound = null;
            activeTicks = 0;
            waitTicks = pendingPauseAfter;
            pendingPauseAfter = 0;
        }
        if (waitTicks > 0) {
            waitTicks--;
            return;
        }
        while (!QUEUE.isEmpty()) {
            QueueItem next = QUEUE.poll();
            if (next.soundId != null) {
                if (sm != null && hasSound(sm, next.soundId)) {
                    try {
                        SoundEvent ev = SoundEvent.createVariableRangeEvent(next.soundId);
                        float vol = (float) Math.max(0.1, Math.min(1.0, MetroNavConfig.get().voiceVolume));
                        SimpleSoundInstance inst = SimpleSoundInstance.forUI(ev, 1.0F, vol);
                        activeSound = inst;
                        activeTicks = 0;
                        pendingPauseAfter = next.pauseTicksAfter;
                        sm.play(inst);
                        return;
                    } catch (Throwable ignored) {
                    }
                }
            } else if (next.narratorText != null && !next.narratorText.isEmpty()) {
                try {
                    Narrator n = Narrator.getNarrator();
                    if (n != null && n.active()) {
                        n.say(next.narratorText, true);
                        waitTicks = next.pauseTicksAfter;
                        return;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 触发纯地铁动态报站（自动选择三语拼接 PA / 跨平台 Narrator / 通用三语 / 铃声兜底）。 */
    public static void announce(Minecraft client, Kind kind, String stationName, List<String> transferLines, String targetLine,
                                boolean fallbackBell, float fallbackVol, float fallbackPitch) {
        MetroNavConfig cfg = MetroNavConfig.get();
        if (!cfg.arrivalAlertEnabled || client == null) {
            return;
        }
        try {
            if (!cfg.voiceAnnouncement) {
                if (fallbackBell && client.player != null) {
                    client.player.playSound(SoundEvents.NOTE_BLOCK_BELL.value(), fallbackVol, fallbackPitch);
                }
                return;
            }
            SoundManager sm = client.getSoundManager();
            if (sm == null) {
                return;
            }
            stopActive(client);

            // Tier 1: 尝试构建拟真三语拼接 PA 队列（需站名与相关线路均存在语音切片）
            List<QueueItem> paItems = tryBuildStudioPaQueue(sm, kind, stationName, transferLines, targetLine);
            if (paItems != null && !paItems.isEmpty()) {
                QUEUE.addAll(paItems);
                tick(client);
                return;
            }

            // Tier 2: 任意新站/其他服务器通用方案 -> 地铁叮咚音 + 跨平台 Narrator 实时读出站名与换乘线路
            boolean narratorReady = false;
            try {
                Narrator n = Narrator.getNarrator();
                narratorReady = (n != null && n.active());
            } catch (Throwable ignored) {
            }
            if (narratorReady && stationName != null && !stationName.isEmpty()) {
                ResourceLocation chime = chimeId(kind);
                if (hasSound(sm, chime)) {
                    QUEUE.add(new QueueItem(chime, null, 2));
                }
                String spoken = buildDynamicSpokenText(kind, stationName, transferLines, targetLine);
                if (!spoken.isEmpty()) {
                    QUEUE.add(new QueueItem(null, spoken, 0));
                    tick(client);
                    return;
                }
            }

            // Tier 3: 无系统 TTS 后端时平滑回退到内置通用三语地铁广播 .ogg
            ResourceLocation generic = genericId(kind);
            if (hasSound(sm, generic)) {
                QUEUE.add(new QueueItem(generic, null, 0));
                tick(client);
                return;
            }
            if (fallbackBell && client.player != null) {
                client.player.playSound(SoundEvents.NOTE_BLOCK_BELL.value(), fallbackVol, fallbackPitch);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void stopActive(Minecraft client) {
        QUEUE.clear();
        waitTicks = 0;
        activeTicks = 0;
        pendingPauseAfter = 0;
        if (activeSound != null) {
            try {
                if (client != null && client.getSoundManager() != null) {
                    client.getSoundManager().stop(activeSound);
                }
            } catch (Throwable ignored) {
            } finally {
                activeSound = null;
            }
        }
        try {
            Narrator n = Narrator.getNarrator();
            if (n != null && n.active()) {
                n.clear();
            }
        } catch (Throwable ignored) {
        }
    }

    private static List<QueueItem> tryBuildStudioPaQueue(SoundManager sm, Kind kind, String stationName,
                                                         List<String> transferLines, String targetLine) {
        if (stationName == null || stationName.isEmpty()) {
            return null;
        }
        ResourceLocation chime = chimeId(kind);
        if (!hasSound(sm, chime)) {
            return null;
        }
        String stHash = clipHash(stationName);
        if (stHash == null) {
            return null;
        }
        boolean mandarinOnly = (MetroNavConfig.get().voiceMode == 1);
        String[] langs = mandarinOnly ? PA_LANG_ZH_ONLY : PA_LANGS;

        // 站名所需语种切片必须齐全，否则交由 Tier 2 动态朗读，保证不漏站名
        for (String lang : langs) {
            if (!hasSound(sm, paId(lang, "s_" + stHash))) {
                return null;
            }
        }

        List<QueueItem> items = new ArrayList<>();
        items.add(new QueueItem(chime, null, 0));

        boolean includeTransfers = (kind == Kind.NEXT_STATION || kind == Kind.PRE_ALIGHT || kind == Kind.PRE_TRANSFER);
        boolean includeTarget = (kind == Kind.ARRIVED_TRANSFER);

        List<String> safeTransfers = transferLines == null ? List.of() : transferLines;
        if (includeTransfers && !safeTransfers.isEmpty()) {
            for (String ln : safeTransfers) {
                if (resolveLineClip(sm, "zh", ln) == null) {
                    return null;
                }
            }
        }
        if (includeTarget && targetLine != null && !targetLine.isEmpty()) {
            if (resolveLineClip(sm, "zh", targetLine) == null
                    || (!mandarinOnly && resolveLineClip(sm, "en", targetLine) == null)) {
                return null;
            }
        }

        // 自然原速精简粤港澳三语结构（或纯普通话快速模式）
        for (int li = 0; li < langs.length; li++) {
            String lang = langs[li];
            int langGap = (li + 1 < langs.length) ? 1 : 0;
            ResourceLocation stClip = paId(lang, "s_" + stHash);
            boolean isZh = "zh".equals(lang);
            boolean isEn = "en".equals(lang);

            switch (kind) {
                case NEXT_STATION -> {
                    if (!isEn || safeTransfers.isEmpty()) {
                        items.add(new QueueItem(paId(lang, "next_is"), null, 0));
                    }
                    if (isZh && !safeTransfers.isEmpty()) {
                        items.add(new QueueItem(stClip, null, 0));
                        items.add(new QueueItem(paId(lang, "can_transfer"), null, 0));
                        appendLineClips(sm, items, lang, safeTransfers, langGap);
                    } else {
                        items.add(new QueueItem(stClip, null, langGap));
                    }
                }
                case PRE_ALIGHT -> {
                    if (isZh) {
                        items.add(new QueueItem(paId(lang, "next_is"), null, 0));
                    }
                    items.add(new QueueItem(stClip, null, 0));
                    if (isZh && !safeTransfers.isEmpty()) {
                        items.add(new QueueItem(paId(lang, "can_transfer"), null, 0));
                        appendLineClips(sm, items, lang, safeTransfers, 0);
                    }
                    items.add(new QueueItem(paId(lang, "prepare_alight"), null, langGap));
                }
                case ARRIVED_ALIGHT -> {
                    items.add(new QueueItem(stClip, null, 0));
                    items.add(new QueueItem(paId(lang, isEn ? "mind_gap" : "arrived_alight"), null, langGap));
                }
                case PRE_TRANSFER -> {
                    if (isZh) {
                        items.add(new QueueItem(paId(lang, "next_is"), null, 0));
                    }
                    items.add(new QueueItem(stClip, null, 0));
                    if (isZh && !safeTransfers.isEmpty()) {
                        items.add(new QueueItem(paId(lang, "can_transfer"), null, 0));
                        appendLineClips(sm, items, lang, safeTransfers, langGap);
                    } else {
                        items.add(new QueueItem(paId(lang, "prepare_transfer"), null, langGap));
                    }
                }
                case ARRIVED_TRANSFER -> {
                    items.add(new QueueItem(stClip, null, 0));
                    if (isZh) {
                        if (targetLine != null && !targetLine.isEmpty()) {
                            items.add(new QueueItem(paId(lang, "arrived_transfer_to"), null, 0));
                            items.add(new QueueItem(resolveLineClip(sm, lang, targetLine), null, langGap));
                        } else {
                            items.add(new QueueItem(paId(lang, "arrived_transfer_any"), null, langGap));
                        }
                    } else if (isEn) {
                        if (targetLine != null && !targetLine.isEmpty()) {
                            items.add(new QueueItem(resolveLineClip(sm, lang, targetLine), null, langGap));
                        } else {
                            items.add(new QueueItem(paId(lang, "transfer_signs"), null, langGap));
                        }
                    } else {
                        items.add(new QueueItem(paId(lang, "prepare_transfer"), null, langGap));
                    }
                }
            }
        }
        // 核验队列内所有切片均有效
        for (QueueItem it : items) {
            if (it.soundId != null && !hasSound(sm, it.soundId)) {
                return null;
            }
        }
        return items;
    }

    private static void appendLineClips(SoundManager sm, List<QueueItem> items, String lang,
                                        List<String> lines, int finalPause) {
        boolean canGroupChinese = !"en".equals(lang) && hasSound(sm, paId(lang, "line_suffix"));
        int i = 0;
        while (i < lines.size()) {
            if (canGroupChinese) {
                int runEnd = i;
                while (runEnd < lines.size()) {
                    int n = extractPureLineNumber(lines.get(runEnd));
                    if (n >= 1 && n <= 20 && hasSound(sm, paId(lang, "num_" + n))) {
                        runEnd++;
                    } else {
                        break;
                    }
                }
                if (runEnd - i >= 2) {
                    for (int k = i; k < runEnd; k++) {
                        int n = extractPureLineNumber(lines.get(k));
                        items.add(new QueueItem(paId(lang, "num_" + n), null, 0));
                    }
                    int gap = (runEnd >= lines.size()) ? finalPause : 0;
                    items.add(new QueueItem(paId(lang, "line_suffix"), null, gap));
                    i = runEnd;
                    continue;
                }
            }
            ResourceLocation lid = resolveLineClip(sm, lang, lines.get(i));
            int gap = (i + 1 < lines.size()) ? 0 : finalPause;
            items.add(new QueueItem(lid, null, gap));
            i++;
        }
    }

    private static int extractPureLineNumber(String lineName) {
        if (lineName == null || lineName.isEmpty()) {
            return -1;
        }
        String norm = normalizeName(lineName);
        Matcher m = NUM_LINE_PAT.matcher(norm);
        if (!m.matches()) {
            return -1;
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static ResourceLocation resolveLineClip(SoundManager sm, String lang, String lineName) {
        if (lineName == null || lineName.isEmpty()) {
            return null;
        }
        String h = clipHash(lineName);
        if (h != null) {
            ResourceLocation exact = paId(lang, "l_" + h);
            if (hasSound(sm, exact)) {
                return exact;
            }
        }
        String norm = normalizeName(lineName);
        Matcher m = NUM_LINE_PAT.matcher(norm);
        if (m.matches()) {
            try {
                int num = Integer.parseInt(m.group(1));
                if (num >= 1 && num <= 20) {
                    ResourceLocation numId = paId(lang, "lnum_" + num);
                    if (hasSound(sm, numId)) {
                        return numId;
                    }
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private static String cleanForSpeech(String raw, boolean preferEnglish) {
        if (raw == null) return "";
        String s = raw.trim();
        int dbl = s.indexOf("||");
        if (dbl > 0) s = s.substring(0, dbl).trim();
        else if (dbl == 0) s = s.substring(2).trim();
        int bar = s.indexOf('|');
        if (bar >= 0) {
            String left = s.substring(0, bar).trim();
            String right = s.substring(bar + 1).replace("|", " ").trim();
            if (preferEnglish && !right.isEmpty()) {
                s = right;
            } else {
                s = !left.isEmpty() ? left : right;
            }
        }
        return s.replaceAll("\\s+", " ").trim();
    }

    private static String buildDynamicSpokenText(Kind kind, String stationName, List<String> transferLines, String targetLine) {
        String lang = I18n.activeLang();
        boolean en = lang.startsWith("en");
        boolean ja = lang.startsWith("ja");
        boolean tw = lang.equals("zh_tw");
        String st = cleanForSpeech(stationName, en);
        if (st.isEmpty()) return "";
        String tgt = cleanForSpeech(targetLine, en);
        String sep = en ? ", " : "、";
        String txList = "";
        if (transferLines != null && !transferLines.isEmpty()) {
            List<String> cleaned = new ArrayList<>(transferLines.size());
            for (String l : transferLines) {
                String cl = cleanForSpeech(l, en);
                if (!cl.isEmpty()) cleaned.add(cl);
            }
            txList = String.join(sep, cleaned);
        }

        if (en) {
            return switch (kind) {
                case NEXT_STATION -> txList.isEmpty()
                        ? "Next, " + st + "."
                        : "Next, " + st + ", interchange for " + txList + ".";
                case PRE_ALIGHT -> txList.isEmpty()
                        ? "Next, " + st + ", alight next."
                        : "Next, " + st + ", interchange for " + txList + ", alight next.";
                case ARRIVED_ALIGHT -> st + ", please alight.";
                case PRE_TRANSFER -> txList.isEmpty()
                        ? "Next, " + st + ", transfer next."
                        : "Next, " + st + ", transfer to " + txList + ".";
                case ARRIVED_TRANSFER -> !tgt.isEmpty()
                        ? st + ", transfer to " + tgt + "."
                        : st + ", please transfer.";
            };
        }
        if (ja) {
            return switch (kind) {
                case NEXT_STATION -> txList.isEmpty()
                        ? "次は" + st + "。"
                        : "次は" + st + "、" + txList + "乗換。";
                case PRE_ALIGHT -> "次は降車駅、" + st + "。";
                case ARRIVED_ALIGHT -> st + "到着、お降りください。";
                case PRE_TRANSFER -> txList.isEmpty()
                        ? "次は乗換駅、" + st + "。"
                        : "次は" + st + "、" + txList + "へお乗り換え。";
                case ARRIVED_TRANSFER -> !tgt.isEmpty()
                        ? st + "、" + tgt + "にお乗り換えください。"
                        : st + "、お乗り換えください。";
            };
        }
        if (tw) {
            return switch (kind) {
                case NEXT_STATION -> txList.isEmpty()
                        ? "下一站，" + st + "。"
                        : "下一站，" + st + "，可轉乘" + txList + "。";
                case PRE_ALIGHT -> txList.isEmpty()
                        ? "下一站，" + st + "，請準備落車。"
                        : "下一站，" + st + "，可轉乘" + txList + "，請準備落車。";
                case ARRIVED_ALIGHT -> st + "到咗，請落車。";
                case PRE_TRANSFER -> txList.isEmpty()
                        ? "下一站，" + st + "，請準備轉車。"
                        : "下一站，" + st + "，請轉乘" + txList + "。";
                case ARRIVED_TRANSFER -> !tgt.isEmpty()
                        ? st + "到咗，轉乘" + tgt + "。"
                        : st + "到咗，請轉乘。";
            };
        }
        // zh_cn (default)
        return switch (kind) {
            case NEXT_STATION -> txList.isEmpty()
                    ? "下一站，" + st + "。"
                    : "下一站，" + st + "，可换乘" + txList + "。";
            case PRE_ALIGHT -> txList.isEmpty()
                    ? "下一站，" + st + "，请准备下车。"
                    : "下一站，" + st + "，可换乘" + txList + "，请准备下车。";
            case ARRIVED_ALIGHT -> st + "到了，请下车。";
            case PRE_TRANSFER -> txList.isEmpty()
                    ? "下一站，" + st + "，请准备换乘。"
                    : "下一站，" + st + "，请换乘" + txList + "。";
            case ARRIVED_TRANSFER -> !tgt.isEmpty()
                    ? st + "到了，换乘" + tgt + "。"
                    : st + "到了，请换乘。";
        };
    }

    private static ResourceLocation paId(String lang, String key) {
        return new ResourceLocation("metronav", "pa." + lang + "." + key);
    }

    private static ResourceLocation chimeId(Kind kind) {
        return switch (kind) {
            case NEXT_STATION -> new ResourceLocation("metronav", "pa.chime_next");
            case PRE_ALIGHT -> new ResourceLocation("metronav", "pa.chime_pre_alight");
            case ARRIVED_ALIGHT -> new ResourceLocation("metronav", "pa.chime_arrived_alight");
            case PRE_TRANSFER -> new ResourceLocation("metronav", "pa.chime_pre_transfer");
            case ARRIVED_TRANSFER -> new ResourceLocation("metronav", "pa.chime_arrived_transfer");
        };
    }

    private static ResourceLocation genericId(Kind kind) {
        return switch (kind) {
            case NEXT_STATION -> NAV_NEXT_STATION;
            case PRE_ALIGHT -> NAV_PRE_ALIGHT;
            case ARRIVED_ALIGHT -> NAV_ARRIVED_ALIGHT;
            case PRE_TRANSFER -> NAV_PRE_TRANSFER;
            case ARRIVED_TRANSFER -> NAV_ARRIVED_TRANSFER;
        };
    }

    private static boolean hasSound(SoundManager sm, ResourceLocation id) {
        if (sm == null || id == null) {
            return false;
        }
        try {
            WeighedSoundEvents wse = sm.getSoundEvent(id);
            return wse != null && wse.getSound(RNG) != SoundManager.EMPTY_SOUND;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String normalizeName(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        int dbl = s.indexOf("||");
        if (dbl > 0) {
            s = s.substring(0, dbl).trim();
        } else if (dbl == 0) {
            s = s.substring(2).trim();
        }
        int bar = s.indexOf('|');
        if (bar >= 0) {
            String left = s.substring(0, bar).trim();
            s = !left.isEmpty() ? left : s.substring(bar + 1).replace("|", " ").trim();
        }
        return s.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    private static boolean mtrHookResolved = false;
    private static Method mGetMtrClient;
    private static Method mGetMtrTts;
    private static Method mGetMtrChat;
    private static Method mToggleMtrTts;
    private static Method mToggleMtrChat;
    private static Field fMtrAnnouncerQueue;
    private static boolean mtrSuppressed = false;
    private static boolean savedMtrTts = false;
    private static boolean savedMtrChat = false;

    /** 检测玩家当前是否正打开 MTR 配置界面，避免屏蔽期间 MTR 保存配置把关闭态写入 mtr.json。 */
    public static boolean isMtrConfigScreenOpen(Minecraft client) {
        return client != null && client.screen != null
                && "org.mtr.mod.screen.ConfigScreen".equals(client.screen.getClass().getName());
    }

    /**
     * 导航期间在内存中临时关闭 MTR 模组自带的语音与聊天报站（不写 mtr.json），
     * 导航结束、取消、断线或打开 MTR 设置页时立即按原值无损恢复。
     */
    public static void syncMtrAnnouncementSuppression(boolean suppress) {
        if (!suppress && !mtrSuppressed) {
            return;
        }
        resolveMtrHook();
        if (mGetMtrClient == null) {
            mtrSuppressed = false;
            return;
        }
        try {
            Object mtrClient = mGetMtrClient.invoke(null);
            if (mtrClient == null) {
                if (!suppress) {
                    mtrSuppressed = false;
                }
                return;
            }
            if (suppress) {
                if (!mtrSuppressed) {
                    savedMtrTts = Boolean.TRUE.equals(mGetMtrTts.invoke(mtrClient));
                    savedMtrChat = Boolean.TRUE.equals(mGetMtrChat.invoke(mtrClient));
                    mtrSuppressed = true;
                    if (savedMtrTts) {
                        mToggleMtrTts.invoke(mtrClient);
                        try {
                            Narrator n = Narrator.getNarrator();
                            if (n != null && n.active()) {
                                n.clear();
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    if (savedMtrChat) {
                        mToggleMtrChat.invoke(mtrClient);
                    }
                }
                if (fMtrAnnouncerQueue != null) {
                    Object q = fMtrAnnouncerQueue.get(null);
                    if (q instanceof Map<?, ?> map && !map.isEmpty()) {
                        map.clear();
                    }
                }
            } else {
                mtrSuppressed = false;
                boolean wantTts = savedMtrTts;
                boolean wantChat = savedMtrChat;
                savedMtrTts = false;
                savedMtrChat = false;
                if (wantTts && !Boolean.TRUE.equals(mGetMtrTts.invoke(mtrClient))) {
                    mToggleMtrTts.invoke(mtrClient);
                }
                if (wantChat && !Boolean.TRUE.equals(mGetMtrChat.invoke(mtrClient))) {
                    mToggleMtrChat.invoke(mtrClient);
                }
            }
        } catch (Throwable ignored) {
            if (!suppress) {
                mtrSuppressed = false;
            }
        }
    }

    private static void resolveMtrHook() {
        if (mtrHookResolved) {
            return;
        }
        mtrHookResolved = true;
        try {
            Class<?> cfgCls = Class.forName("org.mtr.mod.config.Config");
            Class<?> cliCls = Class.forName("org.mtr.mod.config.Client");
            mGetMtrClient = cfgCls.getMethod("getClient");
            mGetMtrTts = cliCls.getMethod("getTextToSpeechAnnouncements");
            mGetMtrChat = cliCls.getMethod("getChatAnnouncements");
            mToggleMtrTts = cliCls.getMethod("toggleTextToSpeechAnnouncements");
            mToggleMtrChat = cliCls.getMethod("toggleChatAnnouncements");
        } catch (Throwable ignored) {
            mGetMtrClient = null;
        }
        try {
            Class<?> annCls = Class.forName("org.mtr.mod.block.BlockTrainAnnouncer");
            Field f = annCls.getDeclaredField("QUEUE");
            f.setAccessible(true);
            fMtrAnnouncerQueue = f;
        } catch (Throwable ignored) {
            fMtrAnnouncerQueue = null;
        }
    }

    public static String clipHash(String raw) {
        String norm = normalizeName(raw);
        if (norm.isEmpty()) {
            return null;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] dig = md.digest(norm.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(10);
            for (int i = 0; i < 5; i++) {
                sb.append(String.format(Locale.ROOT, "%02x", dig[i] & 0xFF));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }
}
