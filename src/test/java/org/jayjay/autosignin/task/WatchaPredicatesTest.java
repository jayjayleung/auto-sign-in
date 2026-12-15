package org.jayjay.autosignin.task;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.junit.Test;

import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 观猹的解析与判定函数测试。
 * <p>
 * 站点返回的 JSON 类型不稳定：同一个布尔字段可能给 {@code true}、{@code "true"}、
 * {@code 1} 或者干脆不给。这些函数负责把各种形态归一，判错的后果是任务状态判断错误
 * （比如把已完成的任务当成未完成，反复去提交）。
 */
public class WatchaPredicatesTest {

    // ==================== 布尔容错 ====================

    @Test
    public void 布尔字段兼容多种形态() {
        assertTrue(WatchaCheckInTask.boolValue(obj("\"v\":true"), "v"));
        assertTrue("字符串 true 也算", WatchaCheckInTask.boolValue(obj("\"v\":\"true\""), "v"));
        assertTrue("数字 1 也算", WatchaCheckInTask.boolValue(obj("\"v\":1"), "v"));
    }

    @Test
    public void 布尔字段的假值形态() {
        assertFalse(WatchaCheckInTask.boolValue(obj("\"v\":false"), "v"));
        assertFalse(WatchaCheckInTask.boolValue(obj("\"v\":\"false\""), "v"));
        assertFalse(WatchaCheckInTask.boolValue(obj("\"v\":0"), "v"));
        assertFalse(WatchaCheckInTask.boolValue(obj("\"v\":null"), "v"));
    }

    @Test
    public void 布尔字段缺失或对象为空时返回false() {
        assertFalse(WatchaCheckInTask.boolValue(obj(""), "v"));
        assertFalse(WatchaCheckInTask.boolValue(null, "v"));
    }

    // ==================== 数字容错 ====================

    @Test
    public void 整数字段兼容数字与字符串() {
        assertEquals(7, WatchaCheckInTask.numberValue(obj("\"v\":7"), "v"));
        assertEquals(7, WatchaCheckInTask.numberValue(obj("\"v\":\"7\""), "v"));
        assertEquals(0, WatchaCheckInTask.numberValue(obj("\"v\":\"abc\""), "v"));
        assertEquals(0, WatchaCheckInTask.numberValue(null, "v"));
    }

    @Test
    public void 整数解析对null与非法值返回零() {
        assertEquals(0, WatchaCheckInTask.intValue(null));
        assertEquals(0, WatchaCheckInTask.intValue("not-a-number"));
        assertEquals(0, WatchaCheckInTask.intValue(""));
        assertEquals(5, WatchaCheckInTask.intValue(5));
        assertEquals(5, WatchaCheckInTask.intValue(5L));
        assertEquals(5, WatchaCheckInTask.intValue("5"));
    }

    @Test
    public void 长整数同样容错() {
        assertEquals(1700000000000L, WatchaCheckInTask.longValue(obj("\"v\":1700000000000"), "v"));
        assertEquals(42L, WatchaCheckInTask.longValue(obj("\"v\":\"42\""), "v"));
        assertEquals(0L, WatchaCheckInTask.longValue(obj(""), "v"));
        assertEquals(0L, WatchaCheckInTask.longValue(null, "v"));
    }

    // ==================== 文本清洗 ====================

    @Test
    public void 文本清洗去掉换行与尖括号() {
        String cleaned = WatchaCheckInTask.sanitize("带\n换行\r\n和<b>标签</b>的文本");

        assertFalse(cleaned.contains("\n"));
        assertFalse(cleaned.contains("\r"));
        assertFalse("尖括号要去掉，避免拼进 HTML 时出问题", cleaned.contains("<"));
        assertTrue(cleaned.contains("带"));
        assertTrue(cleaned.contains("标签"));
    }

    @Test
    public void 文本超长被截断并标记() {
        String longText = "x".repeat(200);

        String cleaned = WatchaCheckInTask.sanitize(longText);

        assertEquals(100 + 3, cleaned.length());
        assertTrue(cleaned.endsWith("..."));
    }

    // ==================== 任务状态判定 ====================

    @Test
    public void 任务已完成认state与status两处() {
        assertTrue("state.reviewed 为真",
                WatchaCheckInTask.reviewFinished(obj("\"state\":{\"reviewed\":true}")));
        assertTrue("status 为 completed",
                WatchaCheckInTask.reviewFinished(obj("\"status\":\"completed\"")));
        assertTrue("status 为 claimable（可领奖，等于已做完）",
                WatchaCheckInTask.reviewFinished(obj("\"status\":\"claimable\"")));
    }

    @Test
    public void 任务未完成时返回false() {
        assertFalse(WatchaCheckInTask.reviewFinished(obj("\"status\":\"in_progress\"")));
        assertFalse(WatchaCheckInTask.reviewFinished(obj("\"state\":{\"reviewed\":false}")));
        assertFalse(WatchaCheckInTask.reviewFinished(obj("")));
    }

    @Test
    public void 已关闭状态认三种取值() {
        assertTrue(WatchaCheckInTask.isClosed("paused"));
        assertTrue(WatchaCheckInTask.isClosed("expired"));
        assertTrue(WatchaCheckInTask.isClosed("locked"));
        assertFalse(WatchaCheckInTask.isClosed("active"));
        assertFalse(WatchaCheckInTask.isClosed(null));
    }

    // ==================== 中文与推荐列表 ====================

    @Test
    public void 认得出中文() {
        assertTrue(WatchaCheckInTask.containsChinese("含中文"));
        assertFalse(WatchaCheckInTask.containsChinese("pure english"));
        assertFalse(WatchaCheckInTask.containsChinese(""));
    }

    @Test
    public void 推荐产品ID只保留正整数() {
        Set<Integer> ids = WatchaCheckInTask.recommendedIds(
                obj("\"state\":{\"product_ids\":[1,\"2\",0,-3,null,\"x\"]}"));

        assertEquals("0、负数、非数字都要丢掉", 2, ids.size());
        assertTrue(ids.contains(1));
        assertTrue(ids.contains(2));
    }

    @Test
    public void 没有推荐列表时返回空集合而不是报错() {
        assertTrue(WatchaCheckInTask.recommendedIds(null).isEmpty());
        assertTrue(WatchaCheckInTask.recommendedIds(obj("")).isEmpty());
        assertTrue(WatchaCheckInTask.recommendedIds(obj("\"state\":{}")).isEmpty());
    }

    // ==================== 领奖与分类 ====================

    @Test
    public void 领奖请求体只带有效的任务实例号() {
        JSONObject body = WatchaCheckInTask.claimBody(obj("\"quest_instance_id\":12345"));

        assertEquals(12345L, body.getLong("instance_id").longValue());
    }

    @Test
    public void 没有任务实例号时不带该字段() {
        // 缺失或非正数都不该往请求体里塞一个无效的 instance_id
        assertFalse(WatchaCheckInTask.claimBody(obj("")).containsKey("instance_id"));
        assertFalse(WatchaCheckInTask.claimBody(obj("\"quest_instance_id\":0")).containsKey("instance_id"));
        assertFalse(WatchaCheckInTask.claimBody(obj("\"quest_instance_id\":-1")).containsKey("instance_id"));
    }

    @Test
    public void 产品分类用顿号连接() {
        String text = WatchaCheckInTask.categoryText(
                obj("\"categories\":[{\"name\":\"开发工具\"},{\"name\":\"AI\"}]"));

        assertEquals("开发工具、AI", text);
    }

    @Test
    public void 产品分类跳过空项() {
        String text = WatchaCheckInTask.categoryText(
                obj("\"categories\":[{\"name\":\"工具\"},{},{\"name\":\"  \"},{\"name\":\"效率\"}]"));

        assertEquals("工具、效率", text);
    }

    @Test
    public void 没有产品分类时返回空串() {
        assertEquals("", WatchaCheckInTask.categoryText(obj("")));
        assertEquals("", WatchaCheckInTask.categoryText(obj("\"categories\":[]")));
    }

    @Test
    public void 周进度保留零值且不把缺失和无效值报成零() {
        assertEquals(Integer.valueOf(0), WatchaCheckInTask.weeklyCount(obj("\"state\":{\"count\":0}")));
        assertEquals(Integer.valueOf(2), WatchaCheckInTask.weeklyCount(obj("\"state\":{\"count\":\"2\"}")));
        assertEquals(Integer.valueOf(3), WatchaCheckInTask.weeklyCount(obj("\"state\":{\"count\":5}")));
        assertNull(WatchaCheckInTask.weeklyCount(obj("\"state\":{}")));
        assertNull(WatchaCheckInTask.weeklyCount(obj("\"state\":\"bad\"")));
        assertNull(WatchaCheckInTask.weeklyCount(obj("\"state\":{\"count\":\"bad\"}")));
        assertNull(WatchaCheckInTask.weeklyCount(obj("\"status\":\"expired\",\"state\":{\"count\":2}")));
        assertNull(WatchaCheckInTask.weeklyCount(null));
    }

    @Test
    public void 领取成功但没有瓜子数时只报已领取() {
        assertEquals("15 瓜子", WatchaCheckInTask.rewardAmount(15));
        assertEquals("已领取", WatchaCheckInTask.rewardAmount(0));
        assertEquals("已领取", WatchaCheckInTask.rewardAmount(-5));
        assertEquals("已领取", WatchaCheckInTask.rewardAmount(null));
    }

    @Test
    public void 只有带请求体的方法才需要ContentType与Origin() {
        assertTrue(WatchaCheckInTask.sendsBody(cn.hutool.http.HttpRequest.post("https://a.com")));
        assertTrue(WatchaCheckInTask.sendsBody(cn.hutool.http.HttpRequest.put("https://a.com")));
        assertFalse("GET 不该带 Content-Type，那是浏览器不会做的事",
                WatchaCheckInTask.sendsBody(cn.hutool.http.HttpRequest.get("https://a.com")));
        assertFalse(WatchaCheckInTask.sendsBody(null));
    }

    private static JSONObject obj(String body) {
        String text = body.trim().isEmpty() ? "{}" : "{" + body + "}";
        return JSONUtil.parseObj(text);
    }
}
