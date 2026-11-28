package org.jayjay.autosignin.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 共用字符串工具的测试。
 * <p>
 * 这三个函数以前在每个站点各有一份，且行为不完全一致：
 * {@code encode} 一份处理 null 一份不处理，{@code trimTrailingSlash}
 * 一个只去一个斜杠、一个去全部。这里钉住收敛后的统一行为。
 */
public class TextUtilTest {

    // ==================== safeMessage ====================

    @Test
    public void 空值给占位而不是空串() {
        assertEquals("未知错误", TextUtil.safeMessage(null));
        assertEquals("未知错误", TextUtil.safeMessage(""));
        assertEquals("未知错误", TextUtil.safeMessage("   "));
    }

    @Test
    public void 换行被压成空格以保住一行一条的排版() {
        String message = TextUtil.safeMessage("第一行\n第二行\r\n第三行");

        assertFalse("通知与日志里不能出现换行", message.contains("\n"));
        assertFalse(message.contains("\r"));
        assertEquals("第一行 第二行 第三行", message);
    }

    @Test
    public void 超长消息被截断并标记() {
        StringBuilder longText = new StringBuilder();
        for (int index = 0; index < 100; index++) {
            longText.append("abcde");
        }

        String message = TextUtil.safeMessage(longText.toString());

        assertEquals(160 + 3, message.length());
        assertTrue(message.endsWith("..."));
    }

    @Test
    public void 恰好等于上限时不截断() {
        String text = "x".repeat(160);

        assertEquals(text, TextUtil.safeMessage(text));
    }

    // ==================== encode ====================

    @Test
    public void 特殊字符按UTF8编码() {
        assertEquals("%E4%B8%AD%E6%96%87", TextUtil.encode("中文"));
        // URLEncoder 是 form 编码：空格编成 +，不是 %20。
        assertEquals("a+b", TextUtil.encode("a b"));
        assertEquals("a%26b%3Dc", TextUtil.encode("a&b=c"));
    }

    @Test
    public void null编码成空串而不是抛异常() {
        assertEquals("", TextUtil.encode(null));
    }

    @Test
    public void 普通字符原样返回() {
        assertEquals("abc123-_.", TextUtil.encode("abc123-_."));
    }

    // ==================== trimTrailingSlash ====================

    @Test
    public void 去掉末尾所有斜杠() {
        assertEquals("https://a.com", TextUtil.trimTrailingSlash("https://a.com/"));
        assertEquals("https://a.com", TextUtil.trimTrailingSlash("https://a.com///"));
        assertEquals("https://a.com", TextUtil.trimTrailingSlash("  https://a.com/  "));
    }

    @Test
    public void 没有末尾斜杠时保持不变() {
        assertEquals("https://a.com", TextUtil.trimTrailingSlash("https://a.com"));
        assertEquals("https://a.com/v1", TextUtil.trimTrailingSlash("https://a.com/v1"));
    }

    @Test
    public void 空值返回空串而不是猜一个默认站点() {
        assertEquals("", TextUtil.trimTrailingSlash(null));
        assertEquals("", TextUtil.trimTrailingSlash(""));
        assertEquals("", TextUtil.trimTrailingSlash("/"));
        assertEquals("", TextUtil.trimTrailingSlash("   "));
    }

    @Test
    public void 拼接路径不会出现双斜杠() {
        String base = TextUtil.trimTrailingSlash("https://a.com/v1/");

        assertEquals("https://a.com/v1/checkin", base + "/checkin");
    }
}
