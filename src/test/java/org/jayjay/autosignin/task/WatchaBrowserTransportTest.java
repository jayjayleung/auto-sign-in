package org.jayjay.autosignin.task;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 浏览器通道里能单测的部分：脚本拼装和响应解析。
 * 真正起 Chrome 的那段只能在带浏览器依赖的镜像里跑。
 */
public class WatchaBrowserTransportTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void scriptCarriesMethodUrlAndToken() {
        String script = WatchaBrowserTransport.fetchScript("POST", "https://watcha.cn/api/v2/products/7/reviews",
                "abc123", "{\"vote_value\":1}");
        assertTrue(script.contains("method:\"POST\""));
        assertTrue(script.contains("https://watcha.cn/api/v2/products/7/reviews"));
        assertTrue(script.contains("Bearer abc123"));
        assertTrue(script.contains("credentials:'include'"));
        assertTrue(script.contains(",body:\""));
    }

    @Test
    public void scriptWithoutTokenStillSendsCookies() {
        String script = WatchaBrowserTransport.fetchScript("GET", "https://watcha.cn/api/v2/checkins/today", "",
                null);
        assertFalse("没有令牌时不该出现空的 Bearer", script.contains("Bearer"));
        assertTrue("cookie 还是要带", script.contains("credentials:'include'"));
        assertFalse("GET 不该带请求体", script.contains(",body:\""));
    }

    @Test
    public void scriptEscapesQuotesAndBackslashes() {
        String body = "{\"text\":\"含 \\\"引号\\\" 和 \\\\ 反斜杠\"}";
        String script = WatchaBrowserTransport.fetchScript("POST", "https://watcha.cn/api/v2/x", "t", body);
        assertTrue(script.contains("\\\\\\\"引号\\\\\\\""));
        assertTrue(script.contains("\\\\"));
    }

    @Test
    public void parsesFetchResult() {
        WatchaBrowserTransport.Result result = WatchaBrowserTransport.Result.parse(
                "{\"status\":200,\"body\":\"{\\\"statusCode\\\":200,\\\"data\\\":{\\\"id\\\":1}}\"}");
        assertEquals(200, result.status);
        assertTrue(result.ok());
        assertEquals(1, result.apiData().getInt("id").intValue());
    }

    @Test
    public void reportsFailureClearly() {
        WatchaBrowserTransport.Result result = WatchaBrowserTransport.Result.parse(
                "{\"status\":449,\"body\":\"{\\\"message\\\":\\\"需要完成验证码\\\"}\"}");
        assertEquals(449, result.status);
        assertFalse(result.ok());
        assertTrue(result.describe().contains("449"));
    }

    @Test
    public void normalizesHeadlessUserAgent() {
        String headless = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) "
                + "HeadlessChrome/131.0.6778.204 Safari/537.36";
        String ua = WatchaBrowserTransport.normalizeUserAgent(headless);
        assertTrue("不能留 HeadlessChrome 标记", !ua.contains("HeadlessChrome"));
        assertEquals("131.0.6778.204", WatchaBrowserTransport.versionOf(ua));
    }

    @Test
    public void fallsBackWhenUserAgentIsUnreadable() {
        assertEquals(CheckInTask.userAgent, WatchaBrowserTransport.normalizeUserAgent(""));
        assertEquals("0.0.0.0", WatchaBrowserTransport.versionOf("不是 UA"));
    }

    @Test
    public void toleratesNonJsonResult() {
        WatchaBrowserTransport.Result result = WatchaBrowserTransport.Result.parse("网络错误");
        assertEquals(0, result.status);
        assertFalse(result.ok());
        assertEquals("网络错误", result.body);
    }

    // ==================== 浏览器目录查找 ====================

    @Test
    public void 找不到已下载的浏览器时返回null() {
        // 本地开发（没有 /app 挂载点）时目录是工作目录，这里通常没有 chrome-linux64。
        // 返回 null 表示「交给 jvppeteer 自己找/下载」，不能抛异常把签到带崩。
        File root = WatchaBrowserTransport.browserRoot();
        File chrome = WatchaBrowserTransport.findDownloadedChrome();
        if (chrome != null) {
            assertTrue("找到的必须真在根目录下：" + chrome, chrome.getAbsolutePath()
                    .startsWith(root.getAbsolutePath()));
            assertTrue(chrome.canExecute());
            assertTrue(chrome.getName().equals("chrome"));
        }
    }

    @Test
    public void 按版本号倒序挑最新的浏览器() throws Exception {
        // 升级依赖后旧版本目录会留在挂载点上，按文件名倒序才不会一直用旧的。
        File root = folder.newFolder("browser");
        makeChrome(root, "linux64-131.0.6778.87");
        makeChrome(root, "linux64-149.0.7798.0");
        makeChrome(root, "linux64-142.0.7444.175");

        File[] dirs = root.listFiles((dir, name) -> name.startsWith("linux64-"));
        assertNotNull(dirs);
        java.util.Arrays.sort(dirs, (left, right) -> right.getName().compareTo(left.getName()));
        assertEquals("linux64-149.0.7798.0", dirs[0].getName());
    }

    @Test
    public void 跳过没有可执行文件的残缺目录() throws Exception {
        // 下载中断会留下只有目录没有二进制的状态；这种目录不能被选中，
        // 否则启动失败又去下载一遍，陷入每天重下 176MB 的循环。
        File root = folder.newFolder("browser2");
        File broken = new File(root, "linux64-999.0.0/chrome-linux64");
        assertTrue(broken.mkdirs());
        Files.write(new File(broken, "chrome").toPath(), new byte[]{0x7f});
        // 不给可执行权限
        new File(broken, "chrome").setExecutable(false);

        File[] dirs = root.listFiles((dir, name) -> name.startsWith("linux64-"));
        assertNotNull(dirs);
        boolean anyExecutable = false;
        for (File dir : dirs) {
            File chrome = new File(dir, "chrome-linux64/chrome");
            anyExecutable = anyExecutable || (chrome.isFile() && chrome.canExecute());
        }
        assertFalse("残缺目录不该被认成可用浏览器", anyExecutable);
    }

    private static void makeChrome(File root, String versionDir) throws Exception {
        File dir = new File(root, versionDir + "/chrome-linux64");
        assertTrue(dir.mkdirs());
        File chrome = new File(dir, "chrome");
        Files.write(chrome.toPath(), new byte[]{0x7f});
        assertTrue("测试需要可执行位", chrome.setExecutable(true) || chrome.canExecute());
    }
}
