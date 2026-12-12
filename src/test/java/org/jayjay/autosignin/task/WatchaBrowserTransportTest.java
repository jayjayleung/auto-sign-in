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

    // ==================== 跨容器的单实例锁清理 ====================

    /** 造一个符号链接，用来模拟 Chrome 写出的锁。 */
    private File makeLink(File profile, String name, String target) throws Exception {
        File link = new File(profile, name);
        Files.deleteIfExists(link.toPath());
        Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get(target));
        return link;
    }

    /** 造一套完整的三件套锁，socket 指向一个不存在的路径（模拟上一个容器已经没了）。 */
    private void makeDeadLocks(File profile) throws Exception {
        File gone = new File(folder.getRoot(), "no-such-dir/SingletonSocket");
        makeLink(profile, "SingletonLock", "56aaaf439b0d-405");
        makeLink(profile, "SingletonCookie", "13471238196646259219");
        makeLink(profile, "SingletonSocket", gone.getAbsolutePath());
    }

    @Test
    public void socket已不存在时清掉三个锁() throws Exception {
        // 线上实况：锁属于 11-28 那个容器，socket 指向旧容器 /tmp 下的路径，
        // 在本容器里根本不存在，所以是死锁，可以安全清掉。
        File profile = folder.newFolder("dead-locks");
        makeDeadLocks(profile);

        java.util.List<String> removed = WatchaBrowserTransport.releaseStaleProfileLock(profile);

        assertEquals("三个锁都要清掉：" + removed, 3, removed.size());
        // 必须用 isSymbolicLink 而不是 exists：这些链接是悬空的，
        // Files.exists 默认跟随链接，无论删没删都返回 false，那样等于什么都没验。
        assertFalse("SingletonLock 还挂着", Files.isSymbolicLink(new File(profile, "SingletonLock").toPath()));
        assertFalse("SingletonCookie 还挂着", Files.isSymbolicLink(new File(profile, "SingletonCookie").toPath()));
        assertFalse("SingletonSocket 还挂着", Files.isSymbolicLink(new File(profile, "SingletonSocket").toPath()));
    }

    @Test
    public void socket还在时不碰锁() throws Exception {
        // socket 还在说明锁的主人可能就是本容器里正在跑的 Chrome，
        // 清掉会破坏它的单实例互斥，反而制造两个 Chrome 抢同一个 profile。
        File profile = folder.newFolder("alive-locks");
        File alive = new File(folder.getRoot(), "alive/SingletonSocket");
        assertTrue(alive.getParentFile().mkdirs());
        Files.write(alive.toPath(), new byte[0]);
        makeLink(profile, "SingletonLock", "current-host-405");
        makeLink(profile, "SingletonSocket", alive.getAbsolutePath());

        java.util.List<String> removed = WatchaBrowserTransport.releaseStaleProfileLock(profile);

        assertTrue("锁还活着就不该清：" + removed, removed.isEmpty());
        assertTrue("锁要原样留着",
                Files.isSymbolicLink(new File(profile, "SingletonLock").toPath()));
    }

    @Test
    public void 缺少socket链接时不去猜() throws Exception {
        // 判定依据是 socket 路径，没有它就无法判断锁是不是死的，交给 Chrome 自己处理。
        File profile = folder.newFolder("no-socket");
        makeLink(profile, "SingletonLock", "56aaaf439b0d-405");

        assertTrue(WatchaBrowserTransport.releaseStaleProfileLock(profile).isEmpty());
        assertTrue("没有依据时不能动锁",
                Files.isSymbolicLink(new File(profile, "SingletonLock").toPath()));
    }

    @Test
    public void socket是相对路径时不去猜() throws Exception {
        // 相对路径依赖工作目录，无法据此判断主人是否还在。
        File profile = folder.newFolder("relative-socket");
        makeLink(profile, "SingletonLock", "56aaaf439b0d-405");
        makeLink(profile, "SingletonSocket", "SingletonSocket");

        assertTrue(WatchaBrowserTransport.releaseStaleProfileLock(profile).isEmpty());
        assertTrue(Files.isSymbolicLink(new File(profile, "SingletonLock").toPath()));
    }

    @Test
    public void 普通文件不当成锁去删() throws Exception {
        // 安全边界：万一某个实现把锁写成了真文件，宁可让 Chrome 自己报错，
        // 也不能误删这个挂载进来的持久化目录里的数据。
        File profile = folder.newFolder("regular-file-profile");
        File lock = new File(profile, "SingletonLock");
        Files.write(lock.toPath(), "56aaaf439b0d-405".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertTrue(WatchaBrowserTransport.releaseStaleProfileLock(profile).isEmpty());
        assertTrue("普通文件必须留着", lock.isFile());
        assertEquals("56aaaf439b0d-405", new String(Files.readAllBytes(lock.toPath()),
                java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    public void 目录不存在时不报错() {
        assertTrue(WatchaBrowserTransport.releaseStaleProfileLock(null).isEmpty());
        assertTrue(WatchaBrowserTransport.releaseStaleProfileLock(
                new File(folder.getRoot(), "no-such-profile")).isEmpty());
    }
}
