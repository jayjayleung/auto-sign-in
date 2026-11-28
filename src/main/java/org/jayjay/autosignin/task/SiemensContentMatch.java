package org.jayjay.autosignin.task;

import cn.hutool.core.util.StrUtil;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文案与原文的相关性、以及文案之间的重复度判定。
 * <p>
 * 这几条判据决定两件事，都是「发出去就收不回来」的：
 * <ol>
 *   <li><b>是否贴合原帖</b>：回帖、评论、回答必须和原帖讲同一件事，
 *       否则就是往别人帖子下面塞套话。</li>
 *   <li><b>是否与上次雷同</b>：同一账号连续多天发近似内容，会被站点判为非原创。</li>
 * </ol>
 * 全部是纯函数：给定相同的输入总得到相同的判定，不碰网络也不碰状态文件，
 * 所以从 {@link SiemensCheckInTask} 抽出来单独成一个类。
 */
final class SiemensContentMatch {

    /**
     * 重复判定阈值。相似度超过它就算雷同，需要重写。
     * 收紧到 0.6，减少回帖和评论跨天重复。
     */
    static final double DUPLICATE_THRESHOLD = 0.6;

    /**
     * 与原文的最低重合度，只用来拦「明显跑题」的通用套话。
     * 阈值取很低，正常贴合主题的内容远高于它。
     */
    static final double RELATED_THRESHOLD = 0.06;

    /** 技术锚点：拉丁字母或数字开头，可含连字符与加号，如 S7-1500、ET200SP、F07452。 */
    private static final Pattern ANCHOR_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9\\-\\+]*");

    /**
     * URL 及其片段。原帖正文里常带官网链接，其中的 https/www/siemens 会被当成技术锚点，
     * 让「官网更新网址了」这类公告帖通过相关性校验，因此要先整段剔除。
     */
    private static final Pattern URL_PATTERN = Pattern.compile(
            "(?i)\\b(?:https?|ftp)://\\S+|\\bwww\\.[\\w.\\-]+\\S*|\\b[\\w.\\-]+\\.(?:com|cn|net|org)(?:\\.cn)?\\b\\S*");

    /** 锚点里的数字段，用来兼容「S7-1500」与「1500」这种简写。 */
    private static final Pattern DIGIT_GROUP = Pattern.compile("\\d+");

    private SiemensContentMatch() {
    }

    /**
     * 判断生成内容是否真的在讲原文那件事。
     * <p>
     * 两级判据，宁可放过也不误杀：
     * <ol>
     *   <li>原文里带型号、报警码、参数名这类<b>技术锚点</b>时，只要求生成内容命中其中任意一个。</li>
     *   <li>原文是纯口语描述、提不出锚点时，退回字符二元组重合度，阈值取很低。</li>
     * </ol>
     */
    static boolean mentionsSource(String content, String source) {
        if (StrUtil.isBlank(content) || StrUtil.isBlank(source)) {
            return false;
        }
        if (sharesTechnicalAnchor(content, source)) {
            return true;
        }
        Set<String> sourcePairs = bigrams(source);
        Set<String> contentPairs = bigrams(content);
        if (sourcePairs.isEmpty() || contentPairs.isEmpty()) {
            return false;
        }
        int hit = 0;
        for (String pair : contentPairs) {
            if (sourcePairs.contains(pair)) {
                hit++;
            }
        }
        return (double) hit / contentPairs.size() >= RELATED_THRESHOLD;
    }

    /** 生成内容里是否出现了原文提到的型号、报警码等技术词，命中任意一个就算相关。 */
    static boolean sharesTechnicalAnchor(String content, String source) {
        List<String> anchors = technicalAnchors(source);
        if (anchors.isEmpty()) {
            return false;
        }
        String lower = content.toLowerCase();
        for (String anchor : anchors) {
            if (lower.contains(anchor.toLowerCase())) {
                return true;
            }
        }
        // 「S7-1500」在原文里，回复只写「1500」也算命中，按型号尾部的数字再比一次。
        for (String anchor : anchors) {
            Matcher digits = DIGIT_GROUP.matcher(anchor);
            while (digits.find()) {
                if (digits.group().length() >= 3 && lower.contains(digits.group())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 从原文里提取技术锚点：型号、报警码、参数名、英文缩写。
     * 纯中文的叙述提不出锚点，由二元组判据兜底。
     */
    static List<String> technicalAnchors(String text) {
        List<String> anchors = new ArrayList<String>();
        if (StrUtil.isBlank(text)) {
            return anchors;
        }
        // 先把 URL 整段剔掉，否则链接里的 https/www/siemens 会被当成技术线索。
        Matcher matcher = ANCHOR_PATTERN.matcher(URL_PATTERN.matcher(text).replaceAll(" "));
        while (matcher.find()) {
            String token = matcher.group();
            // 必须带英文字母：纯数字（数量、年份）区分度太低，会把无关内容误判成相关。
            if (token.length() < 3 || !token.matches(".*[A-Za-z].*")) {
                continue;
            }
            if (!anchors.contains(token)) {
                anchors.add(token);
            }
        }
        return anchors;
    }

    /** 字符二元组，去掉空白与中英文标点后再切。 */
    static Set<String> bigrams(String text) {
        String cleaned = text.replaceAll("[\\s\\p{Punct}，。！？、；：“”（）【】《》]", "");
        Set<String> pairs = new HashSet<String>();
        for (int i = 0; i + 2 <= cleaned.length(); i++) {
            pairs.add(cleaned.substring(i, i + 2));
        }
        return pairs;
    }

    /**
     * 两段文本的相似度，用字符三元组的 Jaccard 系数。
     * <p>
     * 空文本返回 0；只差空白的内容会判为完全相同。
     */
    static double similarity(String left, String right) {
        if (StrUtil.isBlank(left) || StrUtil.isBlank(right)) {
            return 0;
        }
        Set<String> a = shingles(left);
        Set<String> b = shingles(right);
        if (a.isEmpty() || b.isEmpty()) {
            return 0;
        }
        Set<String> intersection = new HashSet<String>(a);
        intersection.retainAll(b);
        Set<String> union = new HashSet<String>(a);
        union.addAll(b);
        return union.isEmpty() ? 0 : (double) intersection.size() / union.size();
    }

    /** 字符三元组，只去空白。 */
    static Set<String> shingles(String text) {
        String cleaned = text.replaceAll("\\s+", "");
        Set<String> set = new HashSet<String>();
        for (int i = 0; i + 3 <= cleaned.length(); i++) {
            set.add(cleaned.substring(i, i + 3));
        }
        return set;
    }

    /** 内容是否与上次雷同。 */
    static boolean tooSimilar(String content, String previous) {
        return StrUtil.isNotBlank(previous)
                && similarity(content, previous) > DUPLICATE_THRESHOLD;
    }
}
