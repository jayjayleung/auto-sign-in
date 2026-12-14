package org.jayjay.autosignin.task;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.jayjay.autosignin.util.AiClient;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class WatchaAiCopywriterTest {

    private static final String PRODUCT_7 = "面向科研人员。提供深度检索，还没写清推荐依据。";
    private static final String REVIEW_P1 = "我查资料最烦的是翻到第五页才发现全是同义词凑出来的结果，这款工具面向科研人员，把深度检索单独拎出来做，我猜它是想把这一层筛掉。";
    private static final String REVIEW_P2 = "让我犹豫的是推荐依据，为什么给你这几条，我还没看到能说服自己的说法。真拿它查资料前，我会先挑一个自己熟的题目，看结果还在不在点上。";
    @Test
    public void buildsChatEndpoint() {
        assertEquals("http://127.0.0.1/v1/chat/completions", AiClient.chatEndpoint("http://127.0.0.1/v1/"));
        assertEquals("http://127.0.0.1/v1/chat/completions",
                AiClient.chatEndpoint("http://127.0.0.1/v1/chat/completions"));
    }

    @Test
    public void readsJsonWrappedInFence() {
        JSONObject json = WatchaAiCopywriter.extractJson("```json\n{\"paragraphs\":[\"甲\",\"乙\"]}\n```");

        assertEquals("甲", String.valueOf(json.getJSONArray("paragraphs").get(0)));
    }

    @Test
    public void repairsTruncatedJsonMissingClosingBrace() {
        JSONObject json = WatchaAiCopywriter.extractJson(
                "{\"title\":\"卡住的那道题\",\"paragraphs\":[\"这种不让我逃避的设计，真有点磨人。\"]");

        assertEquals("卡住的那道题", json.getStr("title"));
        assertTrue(json.getJSONArray("paragraphs").getStr(0).endsWith("磨人。"));
    }

    @Test
    public void repairsEnglishQuotesInsideParagraphs() {
        JSONObject json = WatchaAiCopywriter.extractJson(
                "{\"title\":\"读完以为懂了\",\"paragraphs\":[\"最舒服的就是\"我觉得我懂了\"，但它不让。\"]}");

        assertTrue(json.getJSONArray("paragraphs").getStr(0).contains("“我觉得我懂了”"));
    }

    @Test
    public void repairsRawLineBreaksInsideParagraphs() {
        JSONObject json = WatchaAiCopywriter.extractJson(
                "{\"title\":\"标题\",\"paragraphs\":[\"第一段\r\n第二段\"]}");

        assertEquals("第一段\n第二段", json.getJSONArray("paragraphs").getStr(0));
    }

    @Test
    public void repairsTruncatedJsonWithEnglishQuotes() {
        JSONObject json = WatchaAiCopywriter.extractJson(
                "{\"title\":\"卡住的那道题\",\"paragraphs\":[\"最舒服的就是\"我觉得我懂了\"，但它不让。\"");

        assertEquals("卡住的那道题", json.getStr("title"));
        assertTrue(json.getJSONArray("paragraphs").getStr(0).contains("“我觉得我懂了”"));
    }

    @Test
    public void keepsLegalJsonUnchanged() {
        String source = "{\"title\":\"标题\",\"paragraphs\":[\"正文里有“中文引号”和\\\\反斜杠\"]}";
        JSONObject original = JSONUtil.parseObj(source);

        assertEquals(original.getJSONArray("paragraphs").getStr(0),
                WatchaAiCopywriter.extractJson(source).getJSONArray("paragraphs").getStr(0));
    }

    @Test
    public void returnsNullWhenContentHasNoJson() {
        assertNull(WatchaAiCopywriter.extractJson("服务暂时不可用"));
        assertNull(WatchaAiCopywriter.extractJson(""));
        assertNull(WatchaAiCopywriter.extractJson(null));
    }

    @Test
    public void ignoresTrailingNoiseAfterJson() {
        JSONObject json = WatchaAiCopywriter.extractJson("{\"title\":\"只有标题\"}extra:");

        assertEquals("只有标题", json.getStr("title"));
    }

    @Test
    public void readsPlainProductDescription() {
        JSONObject doc = JSONUtil.parseObj("{\"type\":\"doc\",\"content\":[{\"type\":\"paragraph\",\"content\":[{\"type\":\"text\",\"text\":\"提供深度检索\"}]}]}");

        assertTrue(WatchaAiCopywriter.plainText(doc.toString()).contains("深度检索"));
    }

    @Test
    public void findsAudienceAndRepeatedTopic() {
        List<String> anchors = WatchaAiCopywriter.findAnchors(
                "时者玄空是玄空飞星排盘工具。玄空飞星重视时间规则，适合学习者。");

        assertTrue(anchors.size() >= 2);
        assertTrue(anchors.contains("适合学习者"));
        assertTrue(anchors.contains("玄空飞星"));
    }

    @Test
    public void skipsThinDescription() {
        assertTrue(WatchaAiCopywriter.findAnchors("一个工具。").size() < 2);
    }

    @Test
    public void acceptsGroundedPost() {
        List<String> anchors = WatchaAiCopywriter.findAnchors(PRODUCT_7);

        assertTrue(anchors.size() >= 2);
        assertNull(WatchaAiCopywriter.rejectPost("深度检索", Arrays.asList(REVIEW_P1, REVIEW_P2), PRODUCT_7, anchors));
    }

    @Test
    public void rejectsBannedPhraseAndCopiedIntroduction() {
        assertEquals("出现了不适合的说法", WatchaAiCopywriter.rejectPost("深度检索",
                Arrays.asList("亲测很好用。", "第二段也写了赋能。"), PRODUCT_7, Arrays.asList("科研人员")));

        String source = "这是一段用于复制检测的产品介绍文本内容补充";
        assertEquals("复制了介绍原句", WatchaAiCopywriter.rejectPost("深度检索",
                Arrays.asList(source.substring(0, 20) + "尾巴", "第二段"), source, Arrays.asList("复制检测")));
    }

    @Test
    public void acceptsExperienceTone() {
        List<String> anchors = WatchaAiCopywriter.findAnchors(PRODUCT_7);

        assertNull(WatchaAiCopywriter.rejectPost("用过深度检索后的一点感受", Arrays.asList(
                "我用过这款面向科研人员的工具，试了拿同一个问题换个问法继续检索。相关内容找起来顺了一些，不过我用下来还是会核对推荐依据，不能只看结论。"),
                PRODUCT_7, anchors));
    }

    @Test
    public void rejectsSourceTalk() {
        List<String> anchors = WatchaAiCopywriter.findAnchors(PRODUCT_7);

        assertEquals("正文里交代了出处", WatchaAiCopywriter.rejectPost("深度检索",
                Arrays.asList("这款工具介绍里把深度检索写成主要能力。" + REVIEW_P1, REVIEW_P2),
                PRODUCT_7, anchors));
    }

    @Test
    public void rejectsWideTitle() {
        StringBuilder title = new StringBuilder();
        for (int index = 0; index < 40; index++) {
            title.append('题');
        }

        assertEquals("标题过长", WatchaAiCopywriter.rejectPost(title.toString(),
                Arrays.asList("面向科研人员的介绍还没写清推荐依据，所以发布前会先看推荐是怎么来的。"),
                PRODUCT_7, Arrays.asList("面向科研人员")));
        assertEquals("标题为空", WatchaAiCopywriter.rejectPost("  ",
                Arrays.asList("面向科研人员的介绍还没写清推荐依据，所以发布前会先看推荐是怎么来的。"),
                PRODUCT_7, Arrays.asList("面向科研人员")));
    }

    @Test
    public void buildsSearchQueriesFromNameAndFirstCategory() {
        assertEquals(Arrays.asList("切问 官网", "切问 效率工具 功能"),
                new ArrayList<String>(WatchaAiCopywriter.searchQueries("切问", "效率工具、AI 搜索")));
        assertEquals(Arrays.asList("切问 官网", "切问 功能"),
                new ArrayList<String>(WatchaAiCopywriter.searchQueries("切问", "")));
    }

    /**
     * 线上 12-14 的事故：产品名是「Flowmore (拂墨)」，模型两次都写「拂墨」，
     * 整串带括号的名字当锚点永远命中不了，一天两次重试都被判成「没有带上产品材料」。
     */
    @Test
    public void splitsBilingualProductNameIntoAliases() {
        assertEquals(Arrays.asList("Flowmore (拂墨)", "拂墨", "Flowmore"),
                WatchaAiCopywriter.nameAliases("Flowmore (拂墨)"));
        assertEquals(Arrays.asList("切问"), WatchaAiCopywriter.nameAliases("切问"));
        assertTrue(WatchaAiCopywriter.nameAliases("").isEmpty());
        assertTrue(WatchaAiCopywriter.nameAliases(null).isEmpty());
    }

    @Test
    public void acceptsChineseAliasWhenProductNameIsBilingual() {
        String source = "FlowMore（拂墨）为你配备一支 AI 专家团队，从全网信息搜集、多语言撰稿到视觉设计，"
                + "你只需下达指令，剩下的交给 Agent。";
        List<String> anchors = WatchaAiCopywriter.anchorsFor("Flowmore (拂墨)", source);
        WatchaReviewPlan plan = singleParagraphPlan();

        assertTrue("中文名要能当锚点：" + anchors, anchors.contains("拂墨"));
        assertTrue("介绍里的括注也要收进来：" + anchors, anchors.contains("FlowMore"));
        assertNull("只写中文名应当通过：" + bodyFor(plan, "拂墨"),
                WatchaAiCopywriter.rejectReview(Collections.singletonList(bodyFor(plan, "拂墨")),
                        "", source, anchors, plan));
    }

    @Test
    public void stillRejectsWhenNeitherNameIsMentioned() {
        String source = "FlowMore（拂墨）为你配备一支 AI 专家团队，从全网信息搜集、多语言撰稿到视觉设计，"
                + "你只需下达指令，剩下的交给 Agent。";
        List<String> anchors = WatchaAiCopywriter.anchorsFor("Flowmore (拂墨)", source);
        WatchaReviewPlan plan = singleParagraphPlan();

        assertEquals("没有带上产品材料", WatchaAiCopywriter.rejectReview(
                Collections.singletonList(bodyFor(plan, "它")), "", source, anchors, plan));
    }

    @Test
    public void foldsWidthCaseAndWhitespaceWhenMatchingAnchors() {
        assertEquals("flowmore(拂墨)", WatchaAiCopywriter.foldForAnchor("  FlowMore （拂墨） "));
        assertEquals("[拂墨]", WatchaAiCopywriter.foldForAnchor("【拂 墨】"));
    }

    /**
     * 归一化必须作用在比较的两边，否则「锚点带空格括号、正文全角括号」照样命中不了。
     * 这条只认归一化：正文里的写法与锚点逐字符不同（大小写、全角括号、空格）。
     */
    @Test
    public void matchesAnchorWrittenWithDifferentWidthAndSpacing() {
        WatchaReviewPlan plan = singleParagraphPlan();
        String body = bodyFor(plan, "FlowMore（拂墨）");

        assertNull("全角括号和小写差异不该判成没提产品：" + body,
                WatchaAiCopywriter.rejectReview(Collections.singletonList(body), "",
                        "一段与写法无关的介绍原文", Collections.singletonList("Flowmore (拂墨)"), plan));
    }

    /**
     * 「秒言 AI 语音输入法」按空格拆会得到「AI」，两个字，任何讲 AI 的正文都能命中，
     * 等于把这条校验废掉。拆出来的片段必须够具体。
     */
    @Test
    public void dropsTooGenericAliasFragments() {
        List<String> aliases = WatchaAiCopywriter.nameAliases("秒言 AI 语音输入法");

        assertFalse("「AI」不该当锚点：" + aliases, aliases.contains("AI"));
        assertTrue(aliases.contains("秒言"));
        assertTrue(aliases.contains("语音输入法"));
        assertFalse(WatchaAiCopywriter.nameAliases("GAUGE").isEmpty());
        assertFalse("四个字母的英文名要保留", WatchaAiCopywriter.nameAliases("Flow").isEmpty());
    }

    /** 凑一段落在计划篇幅内、能通过其余校验的正文，`name` 决定提不提产品。 */
    private static String bodyFor(WatchaReviewPlan plan, String name) {
        StringBuilder text = new StringBuilder(name + "这名字听着像块砚台，打开才知道是让一队 AI 替我跑腿");
        while (text.length() < plan.minChars() + 10) {
            text.append("，我让它把竞品官网翻一遍，顺手改出中英文两版稿子，中间没让我点第二次确认");
        }
        return text.substring(0, Math.min(text.length(), plan.maxChars() - 1));
    }

    private static WatchaReviewPlan singleParagraphPlan() {
        for (long seed = 0; seed < 20000; seed++) {
            WatchaReviewPlan plan = WatchaReviewPlan.plan(seed, 0, 0);
            if (!plan.skip && plan.paragraphs == 1) {
                return plan;
            }
        }
        throw new IllegalStateException("找不到单段计划");
    }
}
