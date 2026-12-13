package org.jayjay.autosignin.dashboard;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import org.jayjay.autosignin.config.OptionSpec;
import org.jayjay.autosignin.entity.MessageBlock;
import org.jayjay.autosignin.entity.NotificationSection;
import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.history.RunHistory;
import org.jayjay.autosignin.state.SiteStatus;
import org.jayjay.autosignin.state.StatusWriter;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 看板聚合的测试。全部用临时目录造状态，不碰真实 state、网络和凭证。
 * <p>
 * 站点状态一律通过 {@link StatusWriter} 写快照再读，与生产路径一致；
 * 这里不再出现任何站点的私有文件名或字段名——那些知识已经归站点侧了。
 */
public class DashboardStateTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Path stateRoot;
    private Path configDir;
    private Path instanceDir;
    private DashboardState state;

    private void prepare() throws Exception {
        stateRoot = folder.newFolder("state").toPath();
        configDir = folder.newFolder("config").toPath();
        instanceDir = stateRoot.resolve("auto-sign-in");
        Files.createDirectories(instanceDir);
        state = new DashboardState(stateRoot, Arrays.asList("auto-sign-in"), configDir);
    }

    private void prepareWithSpecs(List<OptionSpec> specs) throws Exception {
        prepare();
        state = new DashboardState(stateRoot, Arrays.asList("auto-sign-in"), configDir, specs);
    }

    private JSONObject instanceSummary() {
        return state.instance("auto-sign-in").summary();
    }

    private JSONObject instanceDetail() {
        return state.instanceDetail("auto-sign-in", 10, 3, 200);
    }

    /** 写一份最简快照，只有等级与问题。 */
    private void writeStatus(String site, SiteStatus.Level level, String... problems) throws Exception {
        SiteStatus.Builder builder = SiteStatus.builder(site).title(site).level(level);
        for (String problem : problems) {
            builder.problem(problem);
        }
        StatusWriter.write(instanceDir, builder.build());
    }

    private static String today() {
        return LocalDate.now(SHANGHAI).toString();
    }

    // ==================== 站点快照 ====================

    @Test
    public void 站点快照被读进概要并带上级别() throws Exception {
        prepare();
        writeStatus("siemens", SiteStatus.Level.WARN, "账号被站点锁定");

        JSONObject summary = instanceSummary();
        JSONArray sites = summary.getJSONArray("sites");

        assertEquals(1, sites.size());
        JSONObject siemens = sites.getJSONObject(0);
        assertEquals("siemens", siemens.getStr("site"));
        assertTrue(siemens.getBool("available"));
        assertEquals("WARN", siemens.getStr("level"));
        assertEquals("WARN", summary.getStr("level"));
        assertEquals("账号被站点锁定", summary.getJSONArray("problems").getStr(0));
    }

    @Test
    public void 最严重的站点决定实例级别() throws Exception {
        prepare();
        writeStatus("modb", SiteStatus.Level.OK);
        writeStatus("siemens", SiteStatus.Level.BAD);

        assertEquals("BAD", instanceSummary().getStr("level"));
    }

    @Test
    public void 没有快照时列表为空且等级为未知() throws Exception {
        prepare();

        JSONArray sites = instanceSummary().getJSONArray("sites");

        assertEquals(0, sites.size());
        assertEquals("没有快照不能显示成正常", "MUTE", instanceSummary().getStr("level"));
    }

    @Test
    public void 快照损坏时如实标记不可读() throws Exception {
        prepare();
        Path dir = StatusWriter.directory(instanceDir);
        Files.createDirectories(dir);
        Files.write(dir.resolve("siemens.json"), "{\"schema\":1,\"site\":\"siem"
                .getBytes(StandardCharsets.UTF_8));

        JSONArray sites = instanceSummary().getJSONArray("sites");

        assertEquals(1, sites.size());
        assertFalse("坏快照不能显示成正常", sites.getJSONObject(0).getBool("available"));
        assertNotNull(sites.getJSONObject(0).getStr("reason"));
        assertTrue("不可读要进问题列表",
                instanceSummary().getJSONArray("problems").getStr(0).contains("状态不可读"));
    }

    @Test
    public void 版本不兼容时明确说明原因() throws Exception {
        prepare();
        JSONObject json = SiteStatus.builder("siemens").level(SiteStatus.Level.OK).build().toJson();
        json.set("schema", 99);
        Path dir = StatusWriter.directory(instanceDir);
        Files.createDirectories(dir);
        Files.write(dir.resolve("siemens.json"), json.toString().getBytes(StandardCharsets.UTF_8));

        JSONObject site = instanceSummary().getJSONArray("sites").getJSONObject(0);

        assertFalse(site.getBool("available"));
        assertTrue(site.getStr("reason").contains("版本不兼容"));
    }

    @Test
    public void 卡片字段与表格原样传给前端() throws Exception {
        prepare();
        StatusWriter.write(instanceDir, SiteStatus.builder("siemens")
                .title("西门子签到")
                .level(SiteStatus.Level.WARN)
                .card(SiteStatus.Card.of("签到", Arrays.asList(
                        SiteStatus.Field.of("今日已执行", "是", SiteStatus.Level.OK),
                        SiteStatus.Field.of("故事连败", "2", SiteStatus.Level.BAD))))
                .card(SiteStatus.Card.of("站点锁定",
                        Collections.singletonList(SiteStatus.Field.of("持续时间", "已 3 天")),
                        new SiteStatus.Table(Arrays.asList("探测时间", "结果"),
                                Arrays.asList(Arrays.asList("2026-11-27 12:00", "被锁定")))))
                .build());

        JSONObject site = instanceSummary().getJSONArray("sites").getJSONObject(0);
        JSONArray cards = site.getJSONArray("cards");

        assertEquals(2, cards.size());
        JSONObject sign = cards.getJSONObject(0);
        assertEquals("签到", sign.getStr("title"));
        assertEquals("BAD", sign.getJSONArray("fields").getJSONObject(1).getStr("level"));

        JSONObject lock = cards.getJSONObject(1);
        JSONObject table = lock.getJSONObject("table");
        assertEquals("探测时间", table.getJSONArray("columns").getStr(0));
        assertEquals("被锁定", table.getJSONArray("rows").getJSONArray(0).getStr(1));
    }

    @Test
    public void 新增一个站点只要写快照就能出现在页面() throws Exception {
        prepare();
        writeStatus("newcomer", SiteStatus.Level.OK);

        JSONObject site = instanceSummary().getJSONArray("sites").getJSONObject(0);

        assertEquals("新增站点不需要改看板任何一行", "newcomer", site.getStr("site"));
        assertTrue(site.getBool("available"));
    }

    /**
     * 快照时间必须能被 {@code RunHistory.displayTime} 解析成「yyyy-MM-dd HH:mm:ss」。
     * <p>
     * 曾经用 {@code ZonedDateTime.toString()} 生成时间，会带上 {@code [Asia/Shanghai]}，
     * displayTime 解析失败就原样返回，页面上出现一长串 ISO 文本。
     */
    @Test
    public void 快照时间被格式化成可读文本() throws Exception {
        prepare();
        StatusWriter.write(instanceDir, SiteStatus.builder("siemens")
                .updatedAt("2026-11-27T12:00:03+08:00")
                .build());

        String updatedAt = instanceSummary().getJSONArray("sites").getJSONObject(0).getStr("updatedAt");

        assertEquals("2026-11-27 12:00:03", updatedAt);
    }

    @Test
    public void 快照里不含任何配置值() throws Exception {
        prepare();
        // 造一份带真实口令的 env，确认它不会因为快照机制跑到接口里
        Files.write(configDir.resolve(".env"),
                ("SIEMENS_PASSWORD=super-secret-value\n"
                        + "WATCHA_PASSWORD=another-secret\n").getBytes(StandardCharsets.UTF_8));
        writeStatus("siemens", SiteStatus.Level.OK);

        String dump = instanceDetail().toString();

        assertFalse("配置值绝不能出现在接口响应里", dump.contains("super-secret-value"));
        assertFalse(dump.contains("another-secret"));
    }

    @Test
    public void 概览汇总各级别实例数() throws Exception {
        prepare();
        state = new DashboardState(stateRoot, Arrays.asList("auto-sign-in", "auto-sign-in-fanfan"),
                configDir);
        Files.createDirectories(stateRoot.resolve("auto-sign-in-fanfan"));
        writeStatus("siemens", SiteStatus.Level.BAD);
        StatusWriter.write(stateRoot.resolve("auto-sign-in-fanfan"),
                SiteStatus.builder("watcha").level(SiteStatus.Level.WARN).build());

        JSONObject totals = state.overview().getJSONObject("totals");

        assertEquals(2, totals.getInt("instances").intValue());
        assertEquals(1, totals.getInt("bad").intValue());
        assertEquals(1, totals.getInt("warn").intValue());
    }

    // ==================== 配置矩阵 ====================

    @Test
    public void 配置矩阵只输出有无不输出值() throws Exception {
        prepareWithSpecs(Arrays.asList(
                OptionSpec.secret("SIEMENS_USERNAME", "西门子", "账号"),
                OptionSpec.secret("SIEMENS_PASSWORD", "西门子", "密码")));
        Files.write(configDir.resolve(".env"),
                "SIEMENS_USERNAME=bob\nSIEMENS_PASSWORD=hunter2\n".getBytes(StandardCharsets.UTF_8));

        JSONObject config = instanceDetail().getJSONObject("config");
        String dump = config.toString();

        assertTrue(config.getBool("found"));
        assertEquals(2, config.getJSONArray("groups").getJSONObject(0).getInt("present").intValue());
        assertFalse(dump.contains("bob"));
        assertFalse(dump.contains("hunter2"));
    }

    @Test
    public void 开关空值显示与实际默认值一致() throws Exception {
        prepareWithSpecs(Arrays.asList(
                OptionSpec.switchSpec("SIEMENS_DAILY_TASKS", "西门子", true),
                OptionSpec.switchSpec("WATCHA_PUBLISH_POST", "观猹", false)));
        Files.write(configDir.resolve(".env"), "".getBytes(StandardCharsets.UTF_8));

        JSONArray switches = instanceDetail().getJSONObject("config").getJSONArray("switches");

        assertEquals("默认(开)", switches.getJSONObject(0).getStr("value"));
        assertEquals("默认(关)", switches.getJSONObject(1).getStr("value"));
    }

    @Test
    public void 配置分组按站点声明聚合() throws Exception {
        prepareWithSpecs(Arrays.asList(
                OptionSpec.secret("SIEMENS_USERNAME", "西门子", "账号"),
                OptionSpec.secret("SIEMENS_PASSWORD", "西门子", "密码"),
                OptionSpec.secret("WATCHA_USERNAME", "观猹", "账号")));
        Files.write(configDir.resolve(".env"),
                "SIEMENS_USERNAME=bob\n".getBytes(StandardCharsets.UTF_8));

        JSONArray groups = instanceDetail().getJSONObject("config").getJSONArray("groups");

        assertEquals(2, groups.size());
        assertEquals("西门子", groups.getJSONObject(0).getStr("name"));
        assertEquals(1, groups.getJSONObject(0).getInt("present").intValue());
        assertEquals(2, groups.getJSONObject(0).getInt("total").intValue());
        assertEquals("观猹", groups.getJSONObject(1).getStr("name"));
        assertEquals(0, groups.getJSONObject(1).getInt("present").intValue());
    }

    @Test
    public void 配置对比多实例并排且不漏值() throws Exception {
        prepare();
        state = new DashboardState(stateRoot, Arrays.asList("auto-sign-in", "auto-sign-in-fanfan"),
                configDir, Arrays.asList(OptionSpec.secret("SIEMENS_USERNAME", "西门子", "账号"),
                OptionSpec.switchSpec("SIEMENS_ENABLED", "西门子", true)));
        Files.createDirectories(stateRoot.resolve("auto-sign-in-fanfan"));
        Files.write(configDir.resolve(".env"),
                "SIEMENS_USERNAME=bob\nSIEMENS_ENABLED=false\n".getBytes(StandardCharsets.UTF_8));
        Files.write(configDir.resolve(".env.fanfan"),
                "SIEMENS_USERNAME=alice\n".getBytes(StandardCharsets.UTF_8));

        JSONObject compare = state.configComparison();

        assertEquals(2, compare.getJSONArray("instances").size());
        JSONArray groupRow = compare.getJSONArray("groups").getJSONObject(0).getJSONArray("cells");
        // .env 里两个「西门子」组的键都配了，.env.fanfan 只配了一个
        assertEquals(2, groupRow.getJSONObject(0).getInt("present").intValue());
        assertEquals(1, groupRow.getJSONObject(1).getInt("present").intValue());
        JSONArray switchRow = compare.getJSONArray("switches").getJSONObject(0).getJSONArray("cells");
        assertEquals("关", switchRow.getJSONObject(0).getStr("value"));
        assertEquals("默认(开)", switchRow.getJSONObject(1).getStr("value"));
        assertFalse(compare.toString().contains("bob"));
        assertFalse(compare.toString().contains("alice"));
    }

    // ==================== 运行记录 ====================

    @Test
    public void 状态目录不存在时实例标记为不可用() throws Exception {
        prepare();
        Files.delete(instanceDir);

        JSONObject summary = instanceSummary();

        assertFalse(summary.getBool("available"));
        assertEquals("状态目录不存在", summary.getStr("reason"));
    }

    @Test
    public void 白名单外的实例名一律拒绝() throws Exception {
        prepare();

        assertNull(state.instance("../etc"));
        assertNull(state.instance("not-in-list"));
    }

    @Test
    public void 概览汇总今日运行与异常数() throws Exception {
        prepare();
        List<NotificationSection> sections = Arrays.asList(
                new NotificationSection("墨天轮签到",
                        Collections.singletonList(MessageBlock.text("签到成功")), SiteResult.OK),
                new NotificationSection("TiDB 签到",
                        Collections.singletonList(MessageBlock.text("登录失败")), SiteResult.FAILED));
        // 用「今天固定时刻」而不是 Instant.now()：本用例要断言这条记录算今天，
        // 而 now + 30 秒在零点前 30 秒内会落到明天，isToday 变 false。
        // 这个窗口一分钟都不到，但线上 CI 每天跑一次，迟早会撞上。
        java.time.ZonedDateTime start = LocalDate.now(SHANGHAI).atStartOfDay(SHANGHAI)
                .plusHours(12);
        RunHistory.record(instanceDir, sections, start.toInstant(), start.plusSeconds(30).toInstant());

        JSONObject overview = state.overview();
        JSONObject totals = overview.getJSONObject("totals");

        assertEquals(1, totals.getInt("withTodayRecord").intValue());
        assertEquals(1, totals.getInt("exceptions").intValue());
        assertTrue(overview.getJSONArray("instances").getJSONObject(0)
                .getJSONObject("lastRun").getBool("isToday"));
    }

    @Test
    public void 跨零点的记录按结束时间算今天() throws Exception {
        prepare();
        // 昨天 23:50 开始，今天 00:10 结束：算今天
        java.time.ZonedDateTime start = LocalDate.now(SHANGHAI).atStartOfDay(SHANGHAI)
                .minusMinutes(20);
        java.time.ZonedDateTime finish = LocalDate.now(SHANGHAI).atStartOfDay(SHANGHAI)
                .plusMinutes(10);
        RunHistory.record(instanceDir,
                Collections.singletonList(new NotificationSection("墨天轮签到",
                        Collections.singletonList(MessageBlock.text("签到成功")), SiteResult.OK)),
                start.toInstant(), finish.toInstant());

        assertTrue(instanceSummary().getBool("ranToday"));
    }

    @Test
    public void 运行历史跨实例按时间倒序并支持只看失败() throws Exception {
        prepare();
        state = new DashboardState(stateRoot, Arrays.asList("auto-sign-in", "auto-sign-in-fanfan"),
                configDir);
        Path fanfan = stateRoot.resolve("auto-sign-in-fanfan");
        Files.createDirectories(fanfan);
        Instant base = Instant.parse(today() + "T01:00:00Z");
        RunHistory.record(instanceDir, Collections.singletonList(new NotificationSection("墨天轮签到",
                Collections.singletonList(MessageBlock.text("签到成功")), SiteResult.OK)),
                base, base.plusSeconds(10));
        RunHistory.record(fanfan, Collections.singletonList(new NotificationSection("墨天轮签到",
                Collections.singletonList(MessageBlock.text("签到失败")), SiteResult.FAILED)),
                base.plusSeconds(3600), base.plusSeconds(3610));

        JSONObject all = state.runs(0, 10, false, "all");
        assertEquals(2, all.getJSONArray("runs").size());
        assertEquals("auto-sign-in-fanfan", all.getJSONArray("runs").getJSONObject(0).getStr("instance"));

        JSONObject failed = state.runs(0, 10, true, "all");
        assertEquals(1, failed.getJSONArray("runs").size());
        assertEquals(1, failed.getJSONArray("runs").getJSONObject(0).getInt("exceptionCount").intValue());
    }

    @Test
    public void 运行历史分页不重复不遗漏() throws Exception {
        prepare();
        Instant base = Instant.parse(today() + "T01:00:00Z");
        for (int index = 0; index < 5; index++) {
            RunHistory.record(instanceDir, Collections.singletonList(new NotificationSection("墨天轮签到",
                    Collections.singletonList(MessageBlock.text("签到成功")), SiteResult.OK)),
                    base.plusSeconds(index * 60), base.plusSeconds(index * 60 + 10));
        }

        JSONObject first = state.runs(0, 2, false, "all");
        JSONObject second = state.runs(2, 2, false, "all");

        assertEquals(2, first.getJSONArray("runs").size());
        assertEquals(2, second.getJSONArray("runs").size());
        assertFalse(first.getJSONArray("runs").getJSONObject(0).getStr("file")
                .equals(second.getJSONArray("runs").getJSONObject(0).getStr("file")));
    }

    @Test
    public void 单条运行详情包含分组结果() throws Exception {
        prepare();
        RunHistory.record(instanceDir, Arrays.asList(new NotificationSection("墨天轮签到",
                Collections.singletonList(MessageBlock.text("签到成功")), SiteResult.OK)),
                Instant.now(), Instant.now().plusSeconds(5));

        String file = RunHistory.list(instanceDir).get(0);
        JSONObject run = state.run("auto-sign-in", file);

        assertNotNull(run);
        assertEquals("auto-sign-in", run.getStr("instance"));
        assertEquals(1, run.getJSONArray("sections").size());
        assertEquals("墨天轮签到", run.getJSONArray("sections").getJSONObject(0).getStr("title"));
    }

    // ==================== 日志 ====================

    @Test
    public void 日志尾部可在看板读取() throws Exception {
        prepare();
        Path logDir = instanceDir.resolve(RunHistory.LOG_DIR_NAME);
        Files.createDirectories(logDir);
        StringBuilder content = new StringBuilder();
        for (int index = 0; index < 50; index++) {
            content.append("第 ").append(index).append(" 行\n");
        }
        Files.write(logDir.resolve("2026-11-27.log"), content.toString().getBytes(StandardCharsets.UTF_8));

        JSONArray logs = instanceDetail().getJSONArray("logs");

        assertEquals(1, logs.size());
        assertTrue(logs.getJSONObject(0).getStr("tail").contains("第 49 行"));
    }

    @Test
    public void 日志尾部滤掉浏览器解压噪声() throws Exception {
        prepare();
        Path logDir = instanceDir.resolve(RunHistory.LOG_DIR_NAME);
        Files.createDirectories(logDir);
        Files.write(logDir.resolve("2026-11-27.log"),
                ("[INFO]   inflating: chrome-linux/nacl_helper\n"
                        + "[INFO] + 安装完成\n"
                        + "[墨天轮] 签到任务开始\n").getBytes(StandardCharsets.UTF_8));

        String tail = instanceDetail().getJSONArray("logs").getJSONObject(0).getStr("tail");

        assertFalse(tail.contains("inflating"));
        assertFalse(tail.contains("安装完成"));
        assertTrue(tail.contains("签到任务开始"));
    }

    // ==================== env 解析 ====================

    @Test
    public void 环境文件解析处理引号与导出前缀() throws Exception {
        Path env = folder.newFile("test.env").toPath();
        Files.write(env, ("# 注释\n"
                + "export A=1\n"
                + "B='quoted'\n"
                + "C=\"double\"\n"
                + "D=\n").getBytes(StandardCharsets.UTF_8));

        java.util.Map<String, String> values = ConfigMatrix.parseEnv(env);

        assertEquals("1", values.get("A"));
        assertEquals("quoted", values.get("B"));
        assertEquals("double", values.get("C"));
        assertEquals("", values.get("D"));
        assertFalse(values.containsKey("# 注释"));
    }

    @Test
    public void 空文件与不存在的文件都能安全解析() throws Exception {
        Path empty = folder.newFile("empty.env").toPath();

        assertTrue(ConfigMatrix.parseEnv(empty).isEmpty());
        assertTrue(ConfigMatrix.parseEnv(empty.resolveSibling("missing.env")).isEmpty());
    }

    // ==================== 按配置关闭 vs 状态未知 ====================

    @Test
    public void 关闭的站点不会把实例拉成未知() throws Exception {
        // 这正是 fanfan / no1 的实际情况：两个站点开着且正常，其余按配置关闭。
        prepare();
        writeStatus("tidb", SiteStatus.Level.OK);
        writeStatus("yonghong", SiteStatus.Level.OK);
        closedStatus("siemens");
        closedStatus("watcha");

        JSONObject summary = instanceSummary();

        assertEquals("有站点正常时，关闭的站点不该压低整体级别", "OK", summary.getStr("level"));
        assertTrue("实例仍然是开着的", summary.getBool("enabled"));
    }

    @Test
    public void 全部关闭时实例标记为已关闭而不是未知() throws Exception {
        prepare();
        closedStatus("modb");
        closedStatus("tidb");

        JSONObject summary = instanceSummary();

        assertFalse("全部关闭就是没在跑", summary.getBool("enabled"));
        assertEquals("MUTE", summary.getStr("level"));
        assertTrue("关闭不该进问题列表", summary.getJSONArray("problems").isEmpty());
    }

    @Test
    public void 关闭的站点仍如实显示在站点列表里() throws Exception {
        prepare();
        closedStatus("watcha");

        JSONObject site = instanceSummary().getJSONArray("sites").getJSONObject(0);

        assertFalse("前端据此显示「已关闭」", site.getBool("applied"));
        assertEquals("MUTE", site.getStr("level"));
        assertEquals("已按配置关闭", site.getStr("headline"));
    }

    @Test
    public void 快照不可读仍参与健康度() throws Exception {
        // 读不出来是「不知道」，不能像关闭那样被排除掉，否则坏掉的站点会被静默忽略。
        prepare();
        writeStatus("tidb", SiteStatus.Level.OK);
        Path dir = StatusWriter.directory(instanceDir);
        Files.createDirectories(dir);
        Files.write(dir.resolve("siemens.json"), "{broken".getBytes(StandardCharsets.UTF_8));

        JSONObject summary = instanceSummary();

        assertTrue("坏快照要拉高级别", "MUTE".equals(summary.getStr("level"))
                || "WARN".equals(summary.getStr("level")));
        assertTrue(summary.getJSONArray("problems").toString().contains("状态不可读"));
    }

    // ==================== 过期阈值 ====================

    @Test
    public void 过期阈值由入口注入而不是前端硬编码() throws Exception {
        prepare();
        state = new DashboardState(stateRoot, Arrays.asList("auto-sign-in"), configDir,
                Collections.<OptionSpec>emptyList(), 26);

        assertEquals(26, state.overview().getInt("staleHours").intValue());
        assertEquals(26, state.instanceList().getInt("staleHours").intValue());
    }

    @Test
    public void 实例详情也带过期阈值() throws Exception {
        prepare();
        writeStatus("tidb", SiteStatus.Level.OK);

        assertEquals(DashboardState.DEFAULT_STALE_HOURS,
                instanceDetail().getInt("staleHours").intValue());
    }

    // ==================== 运行态 ====================

    @Test
    public void 有计划时间且没过宽限时不算漏跑() throws Exception {
        prepare();
        // 取一分钟前的时刻当计划时间：加上 60 分钟宽限必然还没过，所以一定不是漏跑。
        java.time.LocalTime planned = java.time.LocalTime.now(SHANGHAI).minusMinutes(1);
        writeRunState(false, planned.getMinute() + " " + planned.getHour() + " * * *", null);

        assertEquals("notDue", instanceSummary().getStr("runState"));
    }

    @Test
    public void 正在运行显示为运行中而不是未跑() throws Exception {
        prepare();
        writeRunState(true, "0 0 * * *", Instant.now().minusSeconds(120));

        assertEquals("running", instanceSummary().getStr("runState"));
        assertFalse("跑着呢，不能说今天没跑", instanceSummary().getBool("ranToday"));
    }

    @Test
    public void 标记着在跑但早已超时算上次未正常结束() throws Exception {
        prepare();
        // 4 小时前标了 running 却一直没结束：进程被 kill 或容器重建了。
        writeRunState(true, "0 0 * * *", Instant.now().minusSeconds(4 * 3600));

        assertEquals("interrupted", instanceSummary().getStr("runState"));
    }

    @Test
    public void 今天已完成时运行态是done() throws Exception {
        prepare();
        RunHistory.record(instanceDir, Collections.singletonList(new NotificationSection("墨天轮签到",
                Collections.singletonList(MessageBlock.text("签到成功")), SiteResult.OK)),
                Instant.now().minusSeconds(60), Instant.now());

        JSONObject summary = instanceSummary();

        assertEquals("done", summary.getStr("runState"));
        assertTrue(summary.getBool("ranToday"));
    }

    @Test
    public void 完全没有记录时运行态是未知() throws Exception {
        prepare();

        assertEquals("新部署不该立刻标红", "unknown", instanceSummary().getStr("runState"));
    }

    // ==================== 运行记录语义 ====================

    @Test
    public void 运行记录写入分组状态() throws Exception {
        prepare();
        RunHistory.record(instanceDir, Arrays.asList(
                new NotificationSection("墨天轮签到",
                        Collections.singletonList(MessageBlock.text("签到成功")), SiteResult.OK),
                new NotificationSection("观猹签到",
                        Collections.singletonList(MessageBlock.text("被禁言")), SiteResult.RESTRICTED)),
                Instant.now(), Instant.now().plusSeconds(5));

        JSONArray sections = instanceDetail().getJSONArray("history")
                .getJSONObject(0).getJSONArray("sections");
        // 详情页的 history 已压缩成摘要，完整分组走单条运行详情。
        assertNull("摘要里不带完整分组", sections);

        String file = RunHistory.list(instanceDir).get(0);
        JSONArray raw = state.run("auto-sign-in", file).getJSONArray("sections");

        assertEquals("OK", raw.getJSONObject(0).getStr("status"));
        assertEquals("RESTRICTED", raw.getJSONObject(1).getStr("status"));
    }

    @Test
    public void 实例详情的历史带站点名且不带完整正文() throws Exception {
        prepare();
        RunHistory.record(instanceDir, Arrays.asList(
                new NotificationSection("墨天轮签到",
                        Collections.singletonList(MessageBlock.text("签到成功")), SiteResult.OK),
                new NotificationSection("TiDB 签到",
                        Collections.singletonList(MessageBlock.text("登录失败")), SiteResult.FAILED)),
                Instant.now(), Instant.now().plusSeconds(5));

        JSONObject row = instanceDetail().getJSONArray("history").getJSONObject(0);

        assertEquals("站点列以前永远是空的", 2, row.getJSONArray("sectionTitles").size());
        assertEquals("墨天轮签到", row.getJSONArray("sectionTitles").getStr(0));
        assertNull("列表行不该拖整份 console", row.getStr("console"));
        assertNull(row.getJSONArray("sections"));
    }

    /** 写一份「按配置关闭」的快照。 */
    private void closedStatus(String site) throws Exception {
        StatusWriter.write(instanceDir, SiteStatus.builder(site)
                .title(site)
                .level(SiteStatus.Level.MUTE)
                .applied(false)
                .headline("已按配置关闭")
                .build());
    }

    /** 写一份运行态文件；schedule 传 null 表示模拟老版本没写过计划时间。 */
    private void writeRunState(boolean running, String schedule, Instant startedAt) throws Exception {
        JSONObject json = new JSONObject().set("running", running);
        if (startedAt != null) {
            json.set("startedAt", startedAt.atZone(SHANGHAI).toOffsetDateTime().toString());
        }
        if (schedule != null) {
            json.set("schedule", schedule);
        }
        Files.write(instanceDir.resolve("run-state.json"), json.toString().getBytes(StandardCharsets.UTF_8));
    }
}
