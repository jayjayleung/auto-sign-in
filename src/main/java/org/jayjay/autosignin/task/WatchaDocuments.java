package org.jayjay.autosignin.task;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;

import java.util.List;

/**
 * 观猹正文的 Tiptap 文档构造。
 * <p>
 * 这一组函数全是纯的：给定同样的输入总得到同样的 JSON，不碰网络、不碰状态文件。
 * 从 {@link WatchaCheckInTask} 拆出来是因为它们与「签到流程」没有关系，
 * 混在一起会让那个类看起来比实际复杂得多。
 */
final class WatchaDocuments {

    private WatchaDocuments() {
    }

    /**
     * 按计划拼文档：小标题、引用块、首段加粗产品名，段数由计划决定。
     */
    static JSONObject review(String heading, List<String> paragraphs, WatchaReviewPlan plan,
                             String productName) {
        JSONArray blocks = new JSONArray();
        if (plan.heading && StrUtil.isNotBlank(heading)) {
            blocks.add(JSONUtil.createObj()
                    .set("type", "heading")
                    .set("attrs", JSONUtil.createObj().set("level", 2))
                    .set("content", inline(sanitizeText(heading))));
        }
        int last = paragraphs.size() - 1;
        for (int index = 0; index <= last; index++) {
            String text = sanitizeText(paragraphs.get(index));
            JSONObject paragraph = plan.bold && index == 0 && StrUtil.isNotBlank(productName)
                    ? paragraphWithBold(text, productName)
                    : JSONUtil.createObj().set("type", "paragraph").set("content", inline(text));
            if (plan.quote && index == last && last > 0) {
                JSONArray content = new JSONArray();
                content.add(paragraph);
                blocks.add(JSONUtil.createObj().set("type", "blockquote").set("content", content));
            } else {
                blocks.add(paragraph);
            }
        }
        return JSONUtil.createObj().set("type", "doc").set("content", blocks);
    }

    /** 回评只有一句正文，拼一份最朴素的文档。 */
    static JSONObject reply(String text) {
        JSONArray blocks = new JSONArray();
        blocks.add(JSONUtil.createObj().set("type", "paragraph").set("content", inline(sanitizeText(text))));
        return JSONUtil.createObj().set("type", "doc").set("content", blocks);
    }

    /** 多个段落拼成一份文档，每段一个块。 */
    static JSONObject document(List<String> paragraphs) {
        JSONArray blocks = new JSONArray();
        if (paragraphs != null) {
            for (String paragraph : paragraphs) {
                blocks.add(JSONUtil.createObj()
                        .set("type", "paragraph").set("content", inline(paragraph)));
            }
        }
        return JSONUtil.createObj().set("type", "doc").set("content", blocks);
    }

    /** 首段里把产品名标成加粗，和真人偶尔强调一下某个词一样。 */
    static JSONObject paragraphWithBold(String text, String bold) {
        int index = text.indexOf(bold);
        if (index < 0) {
            return JSONUtil.createObj().set("type", "paragraph").set("content", inline(text));
        }
        JSONArray content = new JSONArray();
        if (index > 0) {
            content.add(JSONUtil.createObj().set("type", "text").set("text", text.substring(0, index)));
        }
        JSONArray marks = new JSONArray();
        marks.add(JSONUtil.createObj().set("type", "bold"));
        content.add(JSONUtil.createObj().set("type", "text").set("marks", marks).set("text", bold));
        int end = index + bold.length();
        if (end < text.length()) {
            content.add(JSONUtil.createObj().set("type", "text").set("text", text.substring(end)));
        }
        return JSONUtil.createObj().set("type", "paragraph").set("content", content);
    }

    private static JSONArray inline(String text) {
        JSONArray content = new JSONArray();
        content.add(JSONUtil.createObj().set("type", "text").set("text", text));
        return content;
    }

    /** 站点只接受单行文本；换行与回车会被它当成非法字符。 */
    static String sanitizeText(String text) {
        return StrUtil.nullToEmpty(text).replace('\r', ' ').replace('\n', ' ').trim();
    }
}
