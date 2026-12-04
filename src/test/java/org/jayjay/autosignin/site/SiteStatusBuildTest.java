package org.jayjay.autosignin.site;

import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.state.SiteStatus;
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
}
