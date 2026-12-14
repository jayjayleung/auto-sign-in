package org.jayjay.autosignin.site;

import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.state.SiteStatus;
import org.jayjay.autosignin.state.StatusWriter;
import org.jayjay.autosignin.util.Clock;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 站点状态快照的组装测试。
 * <p>
 * 用临时目录造状态文件，不碰真实 state。重点钉住两条语义：
 * 「按配置关闭」不等于「有问题」，以及阈值判定归站点而不是看板。
 */
public class SiteStatusBuildTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Path stateDir;

    private Path prepare() throws Exception {
        stateDir = folder.newFolder("state").toPath();
        return stateDir;
    }

    // ==================== 按配置关闭 ====================

    @Test
    public void 西门子按配置关闭时不报今日未执行() throws Exception {
        Path dir = prepare();

        SiteStatus status = SiemensStatus.build(dir, null, SiteResult.SKIPPED);

        assertEquals("关闭是主动选择，不该显示成异常", SiteStatus.Level.MUTE, status.level());
        assertEquals("已按配置关闭", status.headline());
        assertTrue("关闭时不该有「今日未执行」这类问题", status.problems().isEmpty());
    }

    @Test
    public void 西门子关闭时锁定不计入问题列表() throws Exception {
        Path dir = prepare();
        writeLock(dir, "\"status\":\"locked\",\"checkedAt\":\"2026-11-28T12:00:00+08:00\"");

        SiteStatus status = SiemensStatus.build(dir, null, SiteResult.SKIPPED);

        assertFalse("关闭期间锁定不影响任何事，只作展示",
                status.problems().toString().contains("锁定"));
        assertEquals(SiteStatus.Level.MUTE, status.level());
    }

    @Test
    public void 西门子开启且锁定才算需要处理() throws Exception {
        Path dir = prepare();
        writeLock(dir, "\"status\":\"locked\",\"checkedAt\":\"2026-11-28T12:00:00+08:00\"");

        SiteStatus status = SiemensStatus.build(dir, null, SiteResult.OK);

        assertEquals(SiteStatus.Level.BAD, status.level());
        assertTrue(status.problems().toString().contains("账号被站点锁定"));
    }

    @Test
    public void 西门子关闭时锁定与连败都不升级级别() throws Exception {
        Path dir = prepare();
        writeLock(dir, "\"status\":\"locked\",\"checkedAt\":\"2026-11-28T12:00:00+08:00\"");
        Files.write(dir.resolve("siemens-story-streak-abc.txt"), "5".getBytes(StandardCharsets.UTF_8));

        SiteStatus status = SiemensStatus.build(dir, null, SiteResult.SKIPPED);

        assertEquals("关闭期间历史遗留的连败与锁定不影响任何动作",
                SiteStatus.Level.MUTE, status.level());
        assertTrue(status.problems().isEmpty());
    }

    @Test
    public void 简单站点按配置关闭显示为未知而不是有问题() throws Exception {
        Path dir = prepare();

        SiteStatus status = SimpleStatus.build(dir, "modb", "墨天轮签到", SiteResult.SKIPPED);

        assertEquals(SiteStatus.Level.MUTE, status.level());
        assertEquals("已按配置关闭", status.headline());
        assertTrue(status.problems().isEmpty());
    }

    @Test
    public void 观猹按配置关闭显示为未知() throws Exception {
        Path dir = prepare();

        SiteStatus status = WatchaStatus.build(dir, SiteResult.SKIPPED);

        assertEquals(SiteStatus.Level.MUTE, status.level());
        assertEquals("已按配置关闭", status.headline());
    }

    @Test
    public void 按配置关闭的站点声明自己不参与健康度() throws Exception {
        // level=MUTE 表达「不是异常」，applied=false 表达「不参与实例级健康度」。
        // 两者缺一，关掉两个站点的实例就会被显示成灰色「未知」。
        Path dir = prepare();

        assertFalse("西门子关闭时不参与", SiemensStatus.build(dir, null, SiteResult.SKIPPED).applied());
        assertFalse("观猹关闭时不参与", WatchaStatus.build(dir, SiteResult.SKIPPED).applied());
        assertFalse("简单站点关闭时不参与",
                SimpleStatus.build(dir, "modb", "墨天轮签到", SiteResult.SKIPPED).applied());
    }

    @Test
    public void 正常执行的站点声明自己参与健康度() throws Exception {
        Path dir = prepare();

        assertTrue(SiemensStatus.build(dir, null, SiteResult.OK).applied());
        assertTrue(WatchaStatus.build(dir, SiteResult.OK).applied());
        assertTrue(SimpleStatus.build(dir, "modb", "墨天轮签到", SiteResult.OK).applied());
    }

    // ==================== 阈值归站点 ====================

    @Test
    public void 故事连败阈值由站点判定() throws Exception {
        Path dir = prepare();
        Files.write(dir.resolve("siemens-story-streak-abc.txt"), "2".getBytes(StandardCharsets.UTF_8));

        SiteStatus status = SiemensStatus.build(dir, null, SiteResult.OK);

        SiteStatus.Field streak = fieldOf(status, "签到", "故事连败");
        assertEquals("2 次连败该标红", SiteStatus.Level.BAD, streak.level());
        assertTrue(status.problems().toString().contains("故事帖连败 2"));
    }

    @Test
    public void 故事连败一次只提示不报错() throws Exception {
        Path dir = prepare();
        Files.write(dir.resolve("siemens-story-streak-abc.txt"), "1".getBytes(StandardCharsets.UTF_8));

        SiteStatus status = SiemensStatus.build(dir, null, SiteResult.OK);

        assertEquals(SiteStatus.Level.WARN, fieldOf(status, "签到", "故事连败").level());
        assertFalse("一次连败还没到要关掉的阈值", status.problems().toString().contains("连败"));
    }

    @Test
    public void 猹评strikes达到上限才算停写() throws Exception {
        Path dir = prepare();
        Files.write(dir.resolve("watcha-review-ledger.json"),
                "{\"strikes\":2,\"published\":[]}".getBytes(StandardCharsets.UTF_8));

        SiteStatus status = WatchaStatus.build(dir, SiteResult.OK);

        assertEquals(SiteStatus.Level.BAD, status.level());
        assertTrue(status.problems().toString().contains("猹评已停写"));
    }

    @Test
    public void 猹评台账坏掉按停写处理() throws Exception {
        Path dir = prepare();
        Files.write(dir.resolve("watcha-review-ledger.json"), "{broken".getBytes(StandardCharsets.UTF_8));

        SiteStatus status = WatchaStatus.build(dir, SiteResult.OK);

        assertEquals("台账坏了不能显示成无违规", SiteStatus.Level.BAD, status.level());
        assertTrue(status.problems().toString().contains("台账读不出来"));
    }

    @Test
    public void 停写期满后看板不再显示已停写() throws Exception {
        // 任务侧到期会自动清零恢复；看板若仍只看 strikes，页面会一直红着，和实际发布行为不一致。
        Path dir = prepare();
        String eightDaysAgo = LocalDate.now(Clock.SHANGHAI).minusDays(8).toString();
        Files.write(dir.resolve("watcha-review-ledger.json"),
                ("{\"strikes\":2,\"paused_since\":\"" + eightDaysAgo + "\",\"published\":[]}")
                        .getBytes(StandardCharsets.UTF_8));

        SiteStatus status = WatchaStatus.build(dir, SiteResult.OK);

        assertFalse("停写已满 7 天，不该再报已停写：" + status.problems(),
                status.problems().toString().contains("猹评已停写"));
    }

    @Test
    public void 停写期内的看板给出确定的恢复日期() throws Exception {
        Path dir = prepare();
        String threeDaysAgo = LocalDate.now(Clock.SHANGHAI).minusDays(3).toString();
        String expected = LocalDate.now(Clock.SHANGHAI).plusDays(4).toString();
        Files.write(dir.resolve("watcha-review-ledger.json"),
                ("{\"strikes\":2,\"paused_since\":\"" + threeDaysAgo + "\",\"published\":[]}")
                        .getBytes(StandardCharsets.UTF_8));

        SiteStatus status = WatchaStatus.build(dir, SiteResult.OK);

        assertEquals(SiteStatus.Level.BAD, status.level());
        assertTrue("恢复日期要以 paused_since 为准，不能跟着今天漂：" + status.problems(),
                status.problems().toString().contains(expected));
    }

    @Test
    public void 旧台账缺paused_since时不给漂移的日期() {
        // 升级兼容：旧台账缺字段时不能因为解析不到日期就放开。
        assertTrue(WatchaStatus.pausedNow(2, null));
        assertFalse("strikes 不够阈值不算停写", WatchaStatus.pausedNow(1, null));
        // 但不能编一个「今天+7」的日期：那会每天往后漂，页面上永远还有一周才恢复。
        assertNull("不知道停写从哪天开始就不要给日期", WatchaStatus.pausedUntil(2, null));
        assertNull(WatchaStatus.pausedUntil(1, "2026-12-01"));
        assertEquals("有真实开始日时按它起算",
                LocalDate.parse("2026-12-01").plusDays(7).toString(),
                WatchaStatus.pausedUntil(2, "2026-12-01"));
        assertNull("日期写坏时也不编", WatchaStatus.pausedUntil(2, "not-a-date"));
    }

    // ==================== 站点处罚（限期禁言） ====================

    @Test
    public void 禁言期内看板是提示级别而不是故障() throws Exception {
        // 签到照常成功，只有猹评被站点停掉。报成 BAD 会让人以为账号出了问题，
        // 但它其实是站点给的限期处罚，到期自己解除。
        Path dir = prepare();
        writeRestriction(dir, -3600, 86400);

        SiteStatus status = WatchaStatus.build(dir, SiteResult.RESTRICTED);

        assertEquals(SiteStatus.Level.WARN, status.level());
        assertEquals("站点禁言中", status.headline());
        assertTrue("要说清是禁言：" + status.problems(),
                status.problems().toString().contains("猹评被站点禁言"));
        SiteStatus.Field state = fieldOf(status, "站点处罚", "状态");
        assertEquals("禁言中", state.value());
        assertEquals(SiteStatus.Level.WARN, state.level());
    }

    @Test
    public void 禁言给出去掉时区的解封时间也能显示() throws Exception {
        // 站点给的是不带偏移量的本地时间，手写文件时也可能不带；按上海时区解释。
        Path dir = prepare();
        Files.write(dir.resolve("watcha-restriction.json"),
                ("{\"source\":\"site\",\"kind\":\"muted\",\"reason\":\"你已被监猹委封禁\","
                        + "\"since\":\"2026-12-05T19:09:52+08:00\","
                        + "\"until\":\"2026-12-11T19:09:52\"}")
                        .getBytes(StandardCharsets.UTF_8));

        SiteStatus status = WatchaStatus.build(dir, SiteResult.RESTRICTED);

        assertEquals("2026-12-11 19:09:52",
                fieldOf(status, "站点处罚", "解封时间").value());
    }

    @Test
    public void 禁言过期后不再报警() throws Exception {
        // 到期不清理就会变成永久停写：页面天天红着，实际早已可以发。
        Path dir = prepare();
        writeSession(dir);
        writeRestriction(dir, -3 * 86400, -60);

        SiteStatus status = WatchaStatus.build(dir, SiteResult.OK);

        assertEquals(SiteStatus.Level.OK, status.level());
        assertEquals("正常", status.headline());
        assertEquals("已结束", fieldOf(status, "站点处罚", "状态").value());
        assertFalse("过期了不该再报禁言：" + status.problems(),
                status.problems().toString().contains("禁言"));
    }

    @Test
    public void 禁言卡与台账卡分开显示() throws Exception {
        // 两者语义不同，混在一起就分不清「站点在停」还是「我们自己熔断」。
        Path dir = prepare();
        writeRestriction(dir, -3600, 86400);
        Files.write(dir.resolve("watcha-review-ledger.json"),
                "{\"strikes\":0,\"published\":[]}".getBytes(StandardCharsets.UTF_8));

        SiteStatus status = WatchaStatus.build(dir, SiteResult.RESTRICTED);

        assertEquals("0", fieldOf(status, "猹评台账", "strikes").value());
        assertEquals("禁言中", fieldOf(status, "站点处罚", "状态").value());
        assertEquals("正常", fieldOf(status, "猹评台账", "状态").value());
    }

    @Test
    public void 处罚记录坏掉按仍在禁言处理() throws Exception {        Path dir = prepare();
        Files.write(dir.resolve("watcha-restriction.json"), "{broken".getBytes(StandardCharsets.UTF_8));

        SiteStatus status = WatchaStatus.build(dir, SiteResult.RESTRICTED);

        assertEquals("读不出来不能显示成已解封", SiteStatus.Level.BAD, status.level());
        assertTrue(status.problems().toString().contains("处罚记录读不出来"));
    }

    @Test
    public void 没有处罚记录时不显示处罚卡() throws Exception {
        Path dir = prepare();

        SiteStatus status = WatchaStatus.build(dir, SiteResult.OK);

        for (SiteStatus.Card card : status.cards()) {
            assertFalse("没记录过就不该有这张卡：" + card.title(), "站点处罚".equals(card.title()));
        }
    }

    // ==================== 站点警告（还没封，只是给了整改窗口） ====================

    @Test
    public void 警告期内看板标成停写中而不是已封禁() throws Exception {
        Path dir = prepare();
        writeWarning(dir, -3600, 6 * 86400);

        SiteStatus status = WatchaStatus.build(dir, SiteResult.RESTRICTED);

        assertEquals(SiteStatus.Level.WARN, status.level());
        assertEquals("站点警告停写中", status.headline());
        assertTrue("要说清是警告：" + status.problems(),
                status.problems().toString().contains("站点警告"));
        SiteStatus.Field state = fieldOf(status, "站点警告", "状态");
        assertEquals("停写中", state.value());
        assertEquals(SiteStatus.Level.WARN, state.level());
    }

    @Test
    public void 警告卡与处罚卡分开显示() throws Exception {
        // 两种情况可能同时存在（先警告、再被封）。页面上必须能分清「谁在停手」，
        // 否则解封后看到还在停写会以为站点没放行。
        Path dir = prepare();
        writeWarning(dir, -8 * 86400, -60);
        writeRestriction(dir, -3600, 86400);

        SiteStatus status = WatchaStatus.build(dir, SiteResult.RESTRICTED);

        assertEquals("警告已过期", "已结束", fieldOf(status, "站点警告", "状态").value());
        assertEquals("处罚仍在生效", "禁言中", fieldOf(status, "站点处罚", "状态").value());
    }

    @Test
    public void 警告过期后不再报警() throws Exception {
        Path dir = prepare();
        writeSession(dir);
        writeWarning(dir, -8 * 86400, -60);

        SiteStatus status = WatchaStatus.build(dir, SiteResult.OK);

        assertEquals(SiteStatus.Level.OK, status.level());
        assertEquals("正常", status.headline());
        assertEquals("已结束", fieldOf(status, "站点警告", "状态").value());
        assertFalse("过期了不该再报警告：" + status.problems(),
                status.problems().toString().contains("警告"));
    }

    @Test
    public void 警告记录坏掉按仍在停写处理() throws Exception {
        Path dir = prepare();
        Files.write(dir.resolve("watcha-warning.json"),
                "{broken".getBytes(StandardCharsets.UTF_8));

        SiteStatus status = WatchaStatus.build(dir, SiteResult.RESTRICTED);

        assertEquals("读不出来不能显示成已恢复", SiteStatus.Level.BAD, status.level());
        assertTrue(status.problems().toString().contains("警告记录读不出来"));
    }

    // ==================== 锁定时长 ====================

    @Test
    public void 锁定时长从首次发现算到今天() {
        java.time.LocalDate today = java.time.LocalDate.now(org.jayjay.autosignin.util.Clock.SHANGHAI);
        String firstSeen = today.minusDays(3).atTime(10, 0)
                .atZone(org.jayjay.autosignin.util.Clock.SHANGHAI).toOffsetDateTime().toString();

        Long days = SiemensStatus.lockedDays(firstSeen, "");

        assertEquals(Long.valueOf(3L), days);
    }

    @Test
    public void 解锁后时长按恢复日算() {
        java.time.LocalDate today = java.time.LocalDate.now(org.jayjay.autosignin.util.Clock.SHANGHAI);
        String firstSeen = today.minusDays(5).atTime(10, 0)
                .atZone(org.jayjay.autosignin.util.Clock.SHANGHAI).toOffsetDateTime().toString();
        String unlocked = today.minusDays(2).atTime(10, 0)
                .atZone(org.jayjay.autosignin.util.Clock.SHANGHAI).toOffsetDateTime().toString();

        assertEquals(Long.valueOf(3L), SiemensStatus.lockedDays(firstSeen, unlocked));
    }

    @Test
    public void 没有基准时算不出时长() {
        assertEquals(null, SiemensStatus.lockedDays("", ""));
        assertEquals(null, SiemensStatus.lockedDays("not-a-date", ""));
    }

    // ==================== 辅助 ====================

    /** 写一份锁定探测记录。 */
    private static void writeLock(Path dir, String body) throws Exception {
        Files.write(dir.resolve("siemens-lock-abc.json"),
                ("{" + body + "}").getBytes(StandardCharsets.UTF_8));
    }

    /** 写一份站点处罚记录；两个参数都是相对现在的秒数（负数表示过去）。 */
    private static void writeRestriction(Path dir, long sinceOffsetSeconds, long untilOffsetSeconds)
            throws Exception {
        java.time.Instant since = java.time.Instant.now().plusSeconds(sinceOffsetSeconds);
        java.time.Instant until = java.time.Instant.now().plusSeconds(untilOffsetSeconds);
        Files.write(dir.resolve("watcha-restriction.json"),
                ("{\"source\":\"site\",\"kind\":\"muted\",\"reason\":\"你已被监猹委封禁\","
                        + "\"since\":\"" + since + "\",\"until\":\"" + until + "\"}")
                        .getBytes(StandardCharsets.UTF_8));
    }

    /** 写一份站点警告记录；参数含义同 {@link #writeRestriction}。 */
    private static void writeWarning(Path dir, long sinceOffsetSeconds, long untilOffsetSeconds)
            throws Exception {
        java.time.Instant since = java.time.Instant.now().plusSeconds(sinceOffsetSeconds);
        java.time.Instant until = java.time.Instant.now().plusSeconds(untilOffsetSeconds);
        Files.write(dir.resolve("watcha-warning.json"),
                ("{\"source\":\"site\",\"kind\":\"warned\",\"notice_id\":\"8001\","
                        + "\"reason\":\"疑似 AI 生成，再次违规将封禁 7 天\","
                        + "\"since\":\"" + since + "\",\"until\":\"" + until + "\"}")
                        .getBytes(StandardCharsets.UTF_8));
    }

    /** 写一份会话文件：没有会话时页面会额外报一条「会话：无」，会干扰级别断言。 */
    private static void writeSession(Path dir) throws Exception {
        Files.write(dir.resolve("watcha-session.json"),
                "{\"access_token\":\"a\",\"refresh_token\":\"r\",\"saved_at\":1764892800000}"
                        .getBytes(StandardCharsets.UTF_8));
    }

    private static SiteStatus.Field fieldOf(SiteStatus status, String cardTitle, String label) {
        for (SiteStatus.Card card : status.cards()) {
            if (!cardTitle.equals(card.title())) {
                continue;
            }
            for (SiteStatus.Field field : card.fields()) {
                if (label.equals(field.label())) {
                    return field;
                }
            }
        }
        throw new AssertionError("找不到字段：" + cardTitle + "/" + label);
    }

    @Test
    public void noonProbeUpdatesOnlyLockStatus() throws Exception {
        Path dir = prepare();
        Path file = StatusWriter.file(dir, "siemens");
        Files.writeString(dir.resolve("siemens-signed-abc.txt"), StatusFiles.today());
        for (SiteResult result : new SiteResult[]{SiteResult.OK, SiteResult.FAILED}) {
            SiemensStatus.publish(dir, null, result);
            SiteStatus before = SiteStatus.parse(Files.readString(file)).status();
            writeLock(dir, "\"status\":\"locked\",\"checkedAt\":\"2026-11-28T12:00:00+08:00\"");
            SiemensStatus.refreshLock(dir);
            SiteStatus locked = SiteStatus.parse(Files.readString(file)).status();
            assertEquals(before.updatedAt(), locked.updatedAt());
            assertEquals(before.headline(), locked.headline());
            assertEquals(SiteStatus.Level.BAD, locked.level());
            assertTrue(locked.problems().contains("账号被站点锁定"));
            assertTrue(locked.toJson().toString().contains("被站点锁定"));
            writeLock(dir, "\"status\":\"unlocked\"");
            SiemensStatus.refreshLock(dir);
            SiteStatus after = SiteStatus.parse(Files.readString(file)).status();
            assertEquals(before.updatedAt(), after.updatedAt());
            assertEquals(before.problems(), after.problems());
            assertEquals(before.cards().size(), after.cards().size());
            assertEquals(result == SiteResult.OK ? SiteStatus.Level.OK : SiteStatus.Level.BAD, after.level());
        }
    }

    @Test
    public void invalidOrShortWarningCannotReleaseEarly() throws Exception {
        Path dir = prepare();
        writeWarning(dir, -3600, -60);
        assertEquals("停写中", fieldOf(WatchaStatus.build(dir, SiteResult.OK), "站点警告", "状态").value());
        Files.writeString(dir.resolve("watcha-warning.json"),
                "{\"since\":\"2025-01-01T00:00:00Z\",\"until\":\"invalid\"}");
        SiteStatus status = WatchaStatus.build(dir, SiteResult.OK);
        assertEquals(SiteStatus.Level.BAD, status.level());
        assertTrue(fieldOf(status, "站点警告", "状态").value().contains("读不出来"));
    }
}
