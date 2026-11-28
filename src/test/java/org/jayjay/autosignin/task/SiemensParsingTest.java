package org.jayjay.autosignin.task;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.junit.Test;

import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 西门子的 HTML 解析与内容相似度判定。
 * <p>
 * 两组都是防线的第一道：
 * <ul>
 *   <li>HTML 解析——站点改版时若解析不出关键字段，后续请求会带着空参数发出去，
 *       表现为「莫名其妙失败」，而不是明确的「页面结构变了」。</li>
 *   <li>相似度——内容与上次太像会被站点判为重复/非原创，那正是三个账号被锁的诱因之一。</li>
 * </ul>
 */
public class SiemensParsingTest {

    // ==================== ASP.NET 表单字段 ====================

    @Test
    public void 取表单隐藏字段() {
        String html = "<form><input type=\"hidden\" name=\"__VIEWSTATE\" value=\"abc123\" />"
                + "<input name=\"__VIEWSTATEGENERATOR\" value=\"DEF\" /></form>";

        assertEquals("abc123", SiemensCheckInTask.inputValue(html, "__VIEWSTATE"));
        assertEquals("DEF", SiemensCheckInTask.inputValue(html, "__VIEWSTATEGENERATOR"));
    }

    @Test
    public void 表单字段缺失时返回空串而不是null() {
        String html = "<form></form>";

        assertEquals("调用方直接拼进请求体，返回 null 会变成字面量 null",
                "", SiemensCheckInTask.inputValue(html, "__VIEWSTATE"));
        assertEquals("", SiemensCheckInTask.inputValue(null, "x"));
    }

    @Test
    public void 属性大小写不敏感() {
        String html = "<input NAME=\"__VIEWSTATE\" VALUE=\"v1\" />";

        assertEquals("v1", SiemensCheckInTask.inputValue(html, "__VIEWSTATE"));
    }

    @Test
    public void 取任意属性值() {
        String html = "<a href=\"/MySupport/MyPrize.aspx\">兑换</a>";

        assertEquals("/MySupport/MyPrize.aspx", SiemensCheckInTask.attributeValue(html, "href"));
        assertNull("属性不存在返回 null，调用方据此判断",
                SiemensCheckInTask.attributeValue(html, "src"));
        assertNull(SiemensCheckInTask.attributeValue(null, "href"));
    }

    // ==================== 可读文本 ====================

    @Test
    public void 可读文本去掉空白() {
        assertEquals("张三", SiemensCheckInTask.readableText("  张三  "));
    }

    @Test
    public void 可读文本拒绝邮箱() {
        // 站点会把登录账号（手机号或邮箱）放在用户名位置，回显到通知里不合适。
        assertNull("含 @ 的文本一律不当作可读用户名",
                SiemensCheckInTask.readableText("user@example.com"));
        assertNull(SiemensCheckInTask.readableText("   "));
        assertNull(SiemensCheckInTask.readableText(null));
    }

    // ==================== 选择器取值 ====================

    @Test
    public void 按选择器取元素文本() {
        String html = "<div><h6 class=\"singleLine\">我是表弟</h6></div>";

        assertEquals("我是表弟", SiemensCheckInTask.elementText(html, "h6.singleLine"));
    }

    @Test
    public void 坏HTML也不会抛异常() {
        // jsoup 容错很强，坏标记会被它尽力解析出一个文本节点而不是报错。
        // 这里只要求「不抛异常、不返回误导性的匹配结果」。
        assertNotNull("坏 HTML 由 jsoup 兜住，不该让整个任务崩",
                SiemensCheckInTask.elementText("<div><", "div"));
        assertNull("选择器匹配不到真实元素时仍要返回 null",
                SiemensCheckInTask.elementText("<div><", "h6.singleLine"));
        assertNull(SiemensCheckInTask.elementText(null, "div"));
    }

    // ==================== 汉字识别 ====================

    @Test
    public void 认得出汉字() {
        assertTrue(SiemensCheckInTask.containsHan("中文"));
        assertFalse(SiemensCheckInTask.containsHan("english"));
        assertFalse(SiemensCheckInTask.containsHan(""));
        assertTrue("中英混排也算", SiemensCheckInTask.containsHan("S7-1500 通讯"));
    }

    // ==================== 奖品金额 ====================

    @Test
    public void 奖品金额按多个候选字段取值() {
        assertEquals(50, SiemensCheckInTask.coinAmount(obj("\"awardCoin\":50")));
        assertEquals(30, SiemensCheckInTask.coinAmount(obj("\"coin\":30")));
        assertEquals(10, SiemensCheckInTask.coinAmount(obj("\"awardValue\":10")));
        assertEquals(5, SiemensCheckInTask.coinAmount(obj("\"awardNum\":5")));
    }

    @Test
    public void 奖品金额缺失或为零时返回零() {
        assertEquals(0, SiemensCheckInTask.coinAmount(obj("")));
        assertEquals(0, SiemensCheckInTask.coinAmount(obj("\"awardCoin\":0")));
        assertEquals("负数不是有效金额", 0, SiemensCheckInTask.coinAmount(obj("\"coin\":-5")));
    }

    // ==================== 内容相似度 ====================

    @Test
    public void 完全相同的文本相似度为1() {
        assertEquals(1.0, SiemensContentMatch.similarity("今天调试了 S7-1500 的通讯", "今天调试了 S7-1500 的通讯"), 0.001);
    }

    @Test
    public void 完全不同的文本相似度接近0() {
        double score = SiemensContentMatch.similarity("变频器报警排查", "组态软件安装步骤");
        assertTrue("不相关内容不该被判重复，实际 " + score, score < 0.3);
    }

    @Test
    public void 相似度对空文本返回零() {
        assertEquals(0.0, SiemensContentMatch.similarity("", "有内容"), 0.001);
        assertEquals(0.0, SiemensContentMatch.similarity("有内容", ""), 0.001);
        assertEquals(0.0, SiemensContentMatch.similarity(null, null), 0.001);
    }

    @Test
    public void 相似度忽略空白差异() {
        // 相似度按「去空白后的三字切片」算，标点仍参与比较。
        double score = SiemensContentMatch.similarity("S7-1500 通讯 超时", "S7-1500通讯超时");

        assertEquals("只差空白的内容应判为完全相同", 1.0, score, 0.001);
    }

    @Test
    public void 标点差异会降低相似度但不至于判为无关() {
        double score = SiemensContentMatch.similarity("S7-1500, 通讯 超时!", "S7-1500 通讯 超时");

        assertTrue("标点打断了部分切片，实际 " + score, score > 0.5);
        assertTrue(score < 1.0);
    }

    @Test
    public void 二元组按两字切片并忽略中文标点() {
        Set<String> pairs = SiemensContentMatch.bigrams("调试，通讯");

        assertEquals("中文逗号被清掉后只剩这三个两字切片", 3, pairs.size());
        assertTrue(pairs.contains("调试"));
        assertTrue(pairs.contains("试通"));
        assertTrue(pairs.contains("通讯"));
    }

    @Test
    public void 三元组切分忽略空白() {
        Set<String> shingles = SiemensContentMatch.shingles("abc def");

        assertTrue("空白会被去掉，abc 与 def 拼在一起", shingles.contains("abc"));
        assertTrue(shingles.contains("cde"));
    }

    // ==================== 技术锚点 ====================

    @Test
    public void 从原文提取技术锚点() {
        List<String> anchors = SiemensContentMatch.technicalAnchors(
                "S7-1500 通过 PROFINET 连接 ET200SP，报错 F07452");

        assertTrue("型号要能提出来", anchors.stream().anyMatch(a -> a.contains("1500")));
        assertTrue(anchors.stream().anyMatch(a -> a.toUpperCase().contains("PROFINET")));
        assertTrue("故障码也是锚点", anchors.stream().anyMatch(a -> a.contains("F07452")));
    }

    @Test
    public void 技术锚点不含纯中文() {
        List<String> anchors = SiemensContentMatch.technicalAnchors("这是一段纯中文描述");

        assertTrue("中文词不是技术锚点", anchors.isEmpty());
    }

    @Test
    public void 回帖必须提到原文的技术锚点() {
        String source = "S7-1500 通过 PROFINET 连 ET200SP 时报 F07452";

        assertTrue(SiemensContentMatch.sharesTechnicalAnchor(
                "可以查一下 1500 的 PROFINET 诊断记录，F07452 一般是站地址冲突", source));
        assertFalse("通篇套话、一个技术词都没有的不算贴合",
                SiemensContentMatch.sharesTechnicalAnchor("建议联系厂家技术支持", source));
    }

    @Test
    public void 原文没有技术锚点时不做锚点校验() {
        assertFalse("原文是纯中文，没有可比对的锚点",
                SiemensContentMatch.sharesTechnicalAnchor("随便什么回复", "纯中文的原帖内容"));
    }

    private static JSONObject obj(String body) {
        String text = body.trim().isEmpty() ? "{}" : "{" + body + "}";
        return JSONUtil.parseObj(text);
    }
}
