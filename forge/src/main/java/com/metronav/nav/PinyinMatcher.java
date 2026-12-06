package com.metronav.nav;

import java.nio.charset.Charset;
import java.util.Locale;

/**
 * 轻量中文拼音首字母与子序列模糊匹配器（零外部依赖）。
 * 利用 Java 内置 GBK/GB2312 一级汉字严格按拼音顺序编码的特性，将 3755 个常用汉字映射至 a-z 首字母，
 * 让玩家无需切中文输入法即可用首字母（如 szf -> 市政府、mlyh -> 暮落银行）或跳字模糊搜站与地名。
 */
public final class PinyinMatcher {
    private static final Charset GBK;
    private static final int[] SEC_POS = {
            1601, 1637, 1833, 2078, 2274, 2302, 2433, 2594, 2787,
            3106, 3212, 3472, 3635, 3722, 3730, 3858, 4027, 4086,
            4390, 4558, 4684, 4925, 5249, 5600
    };
    private static final char[] INITIALS = {
            'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'j',
            'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's',
            't', 'w', 'x', 'y', 'z'
    };

    static {
        Charset cs;
        try {
            cs = Charset.forName("GBK");
        } catch (Throwable ignored) {
            cs = null;
        }
        GBK = cs;
    }

    private PinyinMatcher() {}

    /** 提取字符串的拼音首字母与 ASCII 字母数字串（全小写）。 */
    public static String initials(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
            } else if (c >= 'A' && c <= 'Z') {
                sb.append((char) (c + 32));
            } else if (c >= 0x4E00 && c <= 0x9FFF) {
                char ini = chineseInitial(c);
                if (ini != 0) sb.append(ini);
            }
        }
        return sb.toString();
    }

    private static char chineseInitial(char c) {
        // 补充少量常见非 GB2312 一级字的城市地名用字
        switch (c) {
            case '圳': return 'z';
            case '岚': return 'l';
            case '宸': return 'c';
            case '晟': return 's';
            case '睿': return 'r';
            case '驿': return 'y';
            case '陂': return 'b';
            case '榕': return 'r';
            case '芙': return 'f';
            case '茗': return 'm';
            case '鹭': return 'l';
            case '鑫': return 'x';
            case '昊': return 'h';
            case '璟': return 'j';
            case '汇': return 'h';
            case '悦': return 'y';
            default: break;
        }
        if (GBK == null) return 0;
        byte[] b = String.valueOf(c).getBytes(GBK);
        if (b.length != 2) return 0;
        int sec = (b[0] & 0xFF) - 160;
        int pos = (b[1] & 0xFF) - 160;
        if (sec < 16 || sec > 55 || pos < 1 || pos > 94) {
            return 0;
        }
        int code = sec * 100 + pos;
        for (int i = 0; i < INITIALS.length; i++) {
            if (code >= SEC_POS[i] && code < SEC_POS[i + 1]) {
                return INITIALS[i];
            }
        }
        return 0;
    }

    private static char polyphonicAlt(char c) {
        switch (c) {
            case '行': return 'h'; // 银行(háng) / 步行(xíng)
            case '厦': return 's'; // 大厦(shà) / 厦门(xià)
            case '长': return 'z'; // 长安(cháng) / 市长(zhǎng)
            case '重': return 'c'; // 重庆(chóng) / 重要(zhòng)
            case '朝': return 'z'; // 朝阳(cháo/zhāo)
            case '乐': return 'y'; // 快乐(lè) / 音乐(yuè)
            case '藏': return 'z'; // 西藏(zàng) / 收藏(cáng)
            case '都': return 'd'; // 首都(dū) / 都市(dū)
            case '单': return 's'; // 单元(dān) / 单姓(shàn)
            case '石': return 'd'; // 石头(shí) / 担(dàn)
            default: return 0;
        }
    }

    /** 若含常见多音字（如 银行/大厦/重庆），生成备选拼音首字母串；无多音字时返回 null。 */
    private static String altInitials(String text) {
        if (text == null || text.isEmpty()) return null;
        boolean hasAlt = false;
        for (int i = 0; i < text.length(); i++) {
            if (polyphonicAlt(text.charAt(i)) != 0) {
                hasAlt = true;
                break;
            }
        }
        if (!hasAlt) return null;
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            char alt = polyphonicAlt(c);
            if (alt != 0) {
                sb.append(alt);
            } else if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
            } else if (c >= 'A' && c <= 'Z') {
                sb.append((char) (c + 32));
            } else if (c >= 0x4E00 && c <= 0x9FFF) {
                char ini = chineseInitial(c);
                if (ini != 0) sb.append(ini);
            }
        }
        return sb.toString();
    }

    /**
     * 匹配评分（越小越优先，-1 表示不匹配）：
     * 0=完全相等, 1=原文前缀, 2=原文包含, 3=拼音首字母前缀, 4=拼音首字母包含, 5=有序跳字模糊匹配。
     */
    public static int score(String text, String rawQuery) {
        if (text == null || text.isEmpty() || rawQuery == null) return -1;
        String q = rawQuery.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return 0;
        String low = text.toLowerCase(Locale.ROOT);
        if (low.equals(q)) return 0;
        if (low.startsWith(q)) return 1;
        if (low.contains(q)) return 2;

        String ini = initials(text);
        String alt = altInitials(text);
        if ((!ini.isEmpty() && ini.startsWith(q)) || (alt != null && alt.startsWith(q))) return 3;
        if ((!ini.isEmpty() && ini.contains(q)) || (alt != null && alt.contains(q))) return 4;
        if (q.length() >= 2 && (isSubsequence(low, q)
                || (!ini.isEmpty() && isSubsequence(ini, q))
                || (alt != null && isSubsequence(alt, q)))) {
            return 5;
        }
        return -1;
    }

    public static boolean matches(String text, String query) {
        return score(text, query) >= 0;
    }

    private static boolean isSubsequence(String haystack, String needle) {
        int hi = 0;
        int nLen = needle.length();
        int hLen = haystack.length();
        for (int ni = 0; ni < nLen; ni++) {
            char nc = needle.charAt(ni);
            boolean found = false;
            while (hi < hLen) {
                if (haystack.charAt(hi++) == nc) {
                    found = true;
                    break;
                }
            }
            if (!found) return false;
        }
        return true;
    }
}
