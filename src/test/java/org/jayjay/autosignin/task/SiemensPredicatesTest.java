package org.jayjay.autosignin.task;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 西门子的判定函数测试：登录成败、签到可信度、接口返回解析。
 * <p>
 * 这些函数决定「今天到底签到成功了没有」，判错的代价是两个方向都很难受：
 * 误报成功会让人以为没事、实际没签到；误报失败会触发不必要的重试，
 * 在已被站点锁定的情况下还可能加重风控。
 * <p>
 * 单独成文件而不是塞进 {@code SiemensCheckInTaskTest}：那个文件已经 1942 行、
 * 以本地假站点跑完整流程为主，纯函数判定放在这里更容易读。
 */
public class SiemensPredicatesTest {

    // ==================== 登录结果判定 ====================

    @Test
    public void 登录成功认code与success两个字段() {
        assertTrue(SiemensCheckInTask.isLoginSuccess(JSONUtil.parseObj("{\"code\":\"Operation.Success\"}")));
        assertTrue(SiemensCheckInTask.isLoginSuccess(JSONUtil.parseObj("{\"success\":true}")));
    }

    @Test
    public void 登录失败的各种返回都不算成功() {
        assertFalse(SiemensCheckInTask.isLoginSuccess(null));
        assertFalse(SiemensCheckInTask.isLoginSuccess(JSONUtil.parseObj("{}")));
        assertFalse(SiemensCheckInTask.isLoginSuccess(
                JSONUtil.parseObj("{\"code\":\"Operation.Failure.Password.Error\"}")));
        assertFalse(SiemensCheckInTask.isLoginSuccess(JSONUtil.parseObj("{\"success\":false}")));
    }

    @Test
    public void 登录失败原因优先用服务端文案() {
        assertEquals("密码错误", SiemensCheckInTask.describeLoginFailure(
                JSONUtil.parseObj("{\"message\":\"密码错误\"}")));
    }

    @Test
    public void 登录失败没有文案时给出可读兜底() {
        String plain = SiemensCheckInTask.describeLoginFailure(JSONUtil.parseObj("{}"));
        assertFalse("不能返回空串，通知里会出现空白原因", plain.isEmpty());
        assertFalse(SiemensCheckInTask.describeLoginFailure(null).isEmpty());
    }

    @Test
    public void 认得出ONEID登录页() {
        assertTrue(SiemensCheckInTask.isOneIdLoginPage(
                "<html><script>window.idaas = {}; var idaasAppId = 'x';</script></html>"));
    }

    @Test
    public void 正常页面不会被误判成登录页() {
        assertFalse(SiemensCheckInTask.isOneIdLoginPage("<html>支持中心首页</html>"));
        assertFalse("null 不该抛异常", SiemensCheckInTask.isOneIdLoginPage(null));
        assertFalse("只有其中一个特征不够",
                SiemensCheckInTask.isOneIdLoginPage("<html>window.idaas</html>"));
    }

    // ==================== 签到详情可信度 ====================

    @Test
    public void 没有TodayHaveSign字段一律不可信() {
        assertFalse(SiemensCheckInTask.isTrustedSignDetail(null));
        assertFalse(SiemensCheckInTask.isTrustedSignDetail(JSONUtil.parseObj("{}")));
        assertFalse("缺关键字段说明拿到了错误页",
                SiemensCheckInTask.isTrustedSignDetail(JSONUtil.parseObj("{\"foo\":1}")));
    }

    @Test
    public void 已签到但缺SignDetail时不可信() {
        // 服务端说「已签到」却连账号详情都没有，多半是拿到了错误页或被重定向到登录页。
        // 这种返回不能当成「今天不用签」，否则会漏签一整天。
        assertFalse(SiemensCheckInTask.isTrustedSignDetail(
                JSONUtil.parseObj("{\"TodayHaveSign\":true}")));

        assertTrue("带上有效 UserID 才可信", SiemensCheckInTask.isTrustedSignDetail(JSONUtil.parseObj(
                "{\"TodayHaveSign\":true,\"SignDetail\":{\"UserID\":123}}")));
    }

    @Test
    public void 未签到时必须有有效的UserID才可信() {
        // 未签到且没有 SignDetail：这是「确实没签到」的正常返回
        assertTrue(SiemensCheckInTask.isTrustedSignDetail(
                JSONUtil.parseObj("{\"TodayHaveSign\":false}")));

        // 未签到但有 SignDetail 且带有效 UserID：说明真的读到了账号详情
        assertTrue(SiemensCheckInTask.isTrustedSignDetail(JSONUtil.parseObj(
                "{\"TodayHaveSign\":false,\"SignDetail\":{\"UserID\":123}}")));

        // 未签到但 SignDetail 里的 UserID 无效：这是错误页，不能当成「没签到」去重试
        assertFalse(SiemensCheckInTask.isTrustedSignDetail(JSONUtil.parseObj(
                "{\"TodayHaveSign\":false,\"SignDetail\":{\"UserID\":0}}")));
        assertFalse(SiemensCheckInTask.isTrustedSignDetail(JSONUtil.parseObj(
                "{\"TodayHaveSign\":false,\"SignDetail\":{\"UserName\":\"x\"}}")));
    }

    // ==================== 签到请求返回解析 ====================

    @Test
    public void 布尔与数字字面量按成功处理() {
        assertTrue(SiemensCheckInTask.signedSuccessfully("true"));
        assertTrue(SiemensCheckInTask.signedSuccessfully("TRUE"));
        assertTrue(SiemensCheckInTask.signedSuccessfully("1"));
    }

    @Test
    public void 空值与falsy字面量按失败处理() {
        assertFalse(SiemensCheckInTask.signedSuccessfully(null));
        assertFalse(SiemensCheckInTask.signedSuccessfully(""));
        assertFalse(SiemensCheckInTask.signedSuccessfully("false"));
        assertFalse(SiemensCheckInTask.signedSuccessfully("0"));
    }

    @Test
    public void JSON返回按TodayHaveSign判定() {
        assertTrue(SiemensCheckInTask.signedSuccessfully("{\"TodayHaveSign\":true}"));
        assertFalse(SiemensCheckInTask.signedSuccessfully("{\"TodayHaveSign\":false}"));
    }

    @Test
    public void JSON返回的success为false时判失败() {
        assertFalse(SiemensCheckInTask.signedSuccessfully("{\"success\":false}"));
        assertTrue("没写 success 只有其他字段时不算明确失败",
                SiemensCheckInTask.signedSuccessfully("{\"success\":true}"));
    }

    @Test
    public void JSON返回的status为1才算成功() {
        assertTrue(SiemensCheckInTask.signedSuccessfully("{\"status\":1}"));
        assertFalse(SiemensCheckInTask.signedSuccessfully("{\"status\":0}"));
    }

    @Test
    public void 非JSON文本靠成功字样兜底() {
        assertTrue(SiemensCheckInTask.signedSuccessfully("签到成功"));
        assertFalse("没有成功字样就不能当成成功",
                SiemensCheckInTask.signedSuccessfully("系统繁忙，请稍后再试"));
    }

    @Test
    public void 看起来像JSON但解析失败时走文本兜底() {
        // 半截 JSON：parseObject 返回 null，落到 contains("成功") 判断
        assertTrue(SiemensCheckInTask.signedSuccessfully("{\"broken\": 签到成功"));
        assertFalse(SiemensCheckInTask.signedSuccessfully("{\"broken\":"));
    }

    // ==================== 返回体工具 ====================

    @Test
    public void 解析JSON对非法输入返回null() {
        assertEquals(null, SiemensCheckInTask.parseObject(null));
        assertEquals(null, SiemensCheckInTask.parseObject(""));
        assertEquals(null, SiemensCheckInTask.parseObject("not json"));
        assertEquals("v", SiemensCheckInTask.parseObject("{\"k\":\"v\"}").getStr("k"));
    }

    @Test
    public void 摘要长度受限且单行() {
        String longText = "x".repeat(500);

        String summary = SiemensCheckInTask.abbreviate(longText);

        assertTrue("太长的返回体不该整个塞进日志", summary.length() < longText.length());
        assertFalse(summary.contains("\n"));
    }

    @Test
    public void 摘要对短文本原样返回() {
        assertEquals("ok", SiemensCheckInTask.abbreviate("ok"));
        assertEquals("", SiemensCheckInTask.abbreviate(null));
    }

    @Test
    public void 整数解析对非法输入返回null() {
        assertEquals(Integer.valueOf(42), SiemensCheckInTask.parseIntOrNull("42"));
        assertEquals(Integer.valueOf(42), SiemensCheckInTask.parseIntOrNull(" 42 "));
        assertEquals(null, SiemensCheckInTask.parseIntOrNull("abc"));
        assertEquals(null, SiemensCheckInTask.parseIntOrNull(""));
        assertEquals(null, SiemensCheckInTask.parseIntOrNull(null));
    }

    @Test
    public void 标题清理去掉标题前缀并截断() {
        assertEquals("S7-1500 通讯超时", SiemensCheckInTask.cleanTitle("标题：S7-1500 通讯超时"));
        assertEquals("S7-1500 通讯超时", SiemensCheckInTask.cleanTitle("标题:S7-1500 通讯超时"));
        assertEquals("无前缀原样返回", SiemensCheckInTask.cleanTitle("无前缀原样返回"));
    }

    @Test
    public void 标题超过四十字被截断() {
        String longTitle = "标".repeat(60);

        assertEquals(40, SiemensCheckInTask.cleanTitle(longTitle).length());
    }

    @Test
    public void 标题清理对null返回空串() {
        assertEquals("", SiemensCheckInTask.cleanTitle(null));
    }

    @Test
    public void 相对地址按当前页面解析成绝对地址() {
        assertEquals("https://a.com/b/c",
                SiemensCheckInTask.resolveUrl("https://a.com/b/", "c"));
        assertEquals("https://a.com/c",
                SiemensCheckInTask.resolveUrl("https://a.com/b/", "/c"));
        assertEquals("https://other.com/x",
                SiemensCheckInTask.resolveUrl("https://a.com/b/", "https://other.com/x"));
    }
}
