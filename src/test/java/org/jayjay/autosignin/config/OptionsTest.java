package org.jayjay.autosignin.config;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 配置读取的测试。
 * <p>
 * 这里钉的是「留空取默认」「非法值回落」这类语义——改造前它散在各站点的
 * 私有方法里各实现一遍，行为并不完全一致。
 */
public class OptionsTest {

    private static Options of(String... pairs) {
        Map<String, String> values = new HashMap<String, String>();
        for (int index = 0; index + 1 < pairs.length; index += 2) {
            values.put(pairs[index], pairs[index + 1]);
        }
        return Options.of(values);
    }

    // ==================== 文本 ====================

    @Test
    public void 未设置的键返回默认值() {
        assertEquals("fallback", of().text("MISSING", "fallback"));
        assertNull(of().text("MISSING", null));
    }

    @Test
    public void 空值与全是空白都视为没配() {
        assertEquals("fallback", of("A", "").text("A", "fallback"));
        assertEquals("fallback", of("A", "   ").text("A", "fallback"));
    }

    @Test
    public void 文本值会去掉首尾空白() {
        assertEquals("value", of("A", "  value  ").text("A", null));
    }

    @Test
    public void has区分已配与没配() {
        assertTrue(of("A", "x").has("A"));
        assertFalse(of("A", "").has("A"));
        assertFalse(of("A", "  ").has("A"));
        assertFalse(of().has("A"));
    }

    // ==================== 开关 ====================

    @Test
    public void 开关留空时取默认值() {
        assertTrue("默认开启的键留空应为开", of().flag("A", true));
        assertFalse("默认关闭的键留空应为关", of().flag("A", false));
        assertTrue(of("A", "").flag("A", true));
    }

    @Test
    public void 开关只认false和0为关() {
        assertFalse(of("A", "false").flag("A", true));
        assertFalse(of("A", "FALSE").flag("A", true));
        assertFalse(of("A", "0").flag("A", true));
        assertTrue("其它任何值都算开，与各站点原有判断一致", of("A", "yes").flag("A", false));
        assertTrue(of("A", "1").flag("A", false));
    }

    @Test
    public void 严格开关拒绝猜测非法值() {
        assertEquals(Boolean.TRUE, of("A", "true").strictFlag("A"));
        assertEquals(Boolean.TRUE, of("A", "1").strictFlag("A"));
        assertEquals(Boolean.FALSE, of("A", "false").strictFlag("A"));
        assertEquals(Boolean.FALSE, of("A", "0").strictFlag("A"));
        assertNull("留空没有意见", of().strictFlag("A"));
        assertNull("拼错的值不猜", of("A", "ture").strictFlag("A"));
    }

    // ==================== 数字 ====================

    @Test
    public void 整数非法时回落默认值() {
        assertEquals(26, of().integer("A", 26));
        assertEquals(30, of("A", "30").integer("A", 26));
        assertEquals("非法内容不该让程序崩", 26, of("A", "abc").integer("A", 26));
        assertEquals(26, of("A", "").integer("A", 26));
    }

    @Test
    public void 小数非法时回落默认值() {
        assertEquals("合法值要原样取到", 0.25, of("A", "0.25").decimal("A", 0.3), 0.0001);
        assertEquals("非法内容不该让程序崩", 0.3, of("A", "x").decimal("A", 0.3), 0.0001);
        assertEquals(0.3, of().decimal("A", 0.3), 0.0001);
        assertEquals(0.3, of("A", "").decimal("A", 0.3), 0.0001);
    }

    // ==================== 列表 ====================

    @Test
    public void 逗号列表自动去空白与空项() {
        assertEquals(Arrays.asList("a", "b", "c"),
                of("A", " a , b ,, c ").list("A"));
        assertTrue(of().list("A").isEmpty());
        assertTrue(of("A", "   ").list("A").isEmpty());
    }

    // ==================== 只读 ====================

    @Test
    public void 空配置不抛异常() {
        Options empty = Options.empty();
        assertEquals("x", empty.text("A", "x"));
        assertFalse(empty.flag("A", false));
        assertEquals(5, empty.integer("A", 5));
        assertTrue(empty.asMap().isEmpty());
    }

    @Test(expected = UnsupportedOperationException.class)
    public void 底层视图不可修改() {
        Options.of(new HashMap<String, String>()).asMap().put("A", "b");
    }

    @Test
    public void 传入null按空配置处理() {
        assertEquals("x", Options.of(null).text("A", "x"));
    }
}
