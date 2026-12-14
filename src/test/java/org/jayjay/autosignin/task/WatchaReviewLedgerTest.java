package org.jayjay.autosignin.task;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class WatchaReviewLedgerTest {

    /**
     * 生产代码一律用 {@link org.jayjay.autosignin.util.Clock#SHANGHAI} 判断「今天」，
     * 测试如果直接用 {@code LocalDate.now()} 就会跟容器/CI 的默认时区走。
     * 北京时间跨天而 UTC 还没跨的那几个小时里，两者差一天，断言会莫名其妙变红
     * （2026-12-06 00:11 实测：expected 2026-12-12 but was 2026-12-13）。
     */
    private static LocalDate today() {
        return LocalDate.now(org.jayjay.autosignin.util.Clock.SHANGHAI);
    }

    @Test
    public void countsLostReviewsAsStrikes() {
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        String recent = java.time.Instant.now().minusSeconds(3L * 86400).toString();
        ledger.record(1L, 100, recent);
        ledger.record(2L, 101, recent);
        Set<Long> alive = new HashSet<Long>();
        alive.add(1L);
        assertEquals("只少了一条就只记一次", 1, ledger.reconcile(alive));
        assertEquals(1, ledger.strikes());
    }

    @Test
    public void ignoresReviewsStillInsideGraceWindow() {
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        String now = java.time.Instant.now().toString();
        ledger.record(3L, 102, now);
        assertEquals("刚发的还在审核期，不算消失", 0, ledger.reconcile(new HashSet<Long>()));
        assertEquals(0, ledger.strikes());
    }

    @Test
    public void ignoresEntriesOlderThanTheLookupWindow() {
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        String old = java.time.Instant.now().minusSeconds(40L * 86400).toString();
        ledger.record(11L, 300, old);
        assertEquals("40 天前的猹评早就不在回查窗口里，不能算被删", 0, ledger.reconcile(new HashSet<Long>()));
        assertEquals(0, ledger.strikes());
    }

    @Test
    public void pausesAfterTwoStrikes() {
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        String recent = java.time.Instant.now().minusSeconds(3L * 86400).toString();
        // 留一条作锚：只要有一条命中就说明接口正常，其余查不到的是真没了。
        ledger.record(1L, 100, recent);
        ledger.record(2L, 101, recent);
        ledger.record(3L, 102, recent);
        Set<Long> alive = new HashSet<Long>();
        alive.add(3L);
        assertFalse(ledger.paused(today()));
        ledger.reconcile(alive);
        assertTrue("两条同时消失，累计两次违规应当停写", ledger.paused(today()));
    }

    @Test
    public void pauseEndsAfterSevenDaysInsteadOfForever() {
        // 线上语义：strikes 只增不减，老实现 paused() 忽略入参，一旦熔断就永久停写，
        // 推送里那句「停到 X 月 X 日」每天还跟着今天往后漂。
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        String recent = java.time.Instant.now().minusSeconds(3L * 86400).toString();
        ledger.record(1L, 100, recent);
        ledger.record(2L, 101, recent);
        ledger.record(3L, 102, recent);
        Set<Long> alive = new HashSet<Long>();
        alive.add(3L);
        ledger.reconcile(alive);
        assertTrue(ledger.paused(today()));

        LocalDate until = LocalDate.parse(ledger.pausedUntilText(today()));
        assertEquals("结束日期应当从第一次达到阈值那天起算 7 天", today().plusDays(7), until);
        assertTrue("前一天仍在停写", ledger.paused(until.minusDays(1)));
        assertFalse("满 7 天当天开始恢复", ledger.paused(until));
    }

    @Test
    public void pauseEndDateDoesNotDriftWithToday() {
        // 老实现的 pausedUntilText 永远返回 today+7，导致「停到哪天」每天都往后跳一天。
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        String recent = java.time.Instant.now().minusSeconds(3L * 86400).toString();
        ledger.record(1L, 100, recent);
        ledger.record(2L, 101, recent);
        ledger.record(3L, 102, recent);
        Set<Long> alive = new HashSet<Long>();
        alive.add(3L);
        ledger.reconcile(alive);

        String firstDay = ledger.pausedUntilText(today());
        String threeDaysLater = ledger.pausedUntilText(today().plusDays(3));
        assertEquals("结束日期必须以停写开始日为准，不能随查询日漂移", firstDay, threeDaysLater);
    }

    @Test
    public void expiryClearsStrikesSoNextStrikeStartsAFreshPause() {
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        String recent = java.time.Instant.now().minusSeconds(3L * 86400).toString();
        ledger.record(1L, 100, recent);
        ledger.record(2L, 101, recent);
        ledger.record(3L, 102, recent);
        Set<Long> alive = new HashSet<Long>();
        alive.add(3L);
        ledger.reconcile(alive);

        LocalDate until = LocalDate.parse(ledger.pausedUntilText(today())).plusDays(7);
        assertTrue("到期应当恢复", ledger.expireIfDue(until));
        assertEquals("恢复后 strikes 归零", 0, ledger.strikes());
        assertFalse(ledger.paused(until));
        assertNull("恢复后不再有结束日期", ledger.pausedUntilText(until));
        assertFalse("同一轮重复调用不应再次报告恢复", ledger.expireIfDue(until));
    }

    @Test
    public void oldLedgerWithoutPauseDateIsTreatedAsPausedToday() {
        // 升级兼容：老台账没有 paused_since，不能因为缺字段就把已有的熔断当成不存在。
        WatchaReviewLedger ledger = WatchaReviewLedger.load(writeTemp(
                "{\"strikes\":2,\"published\":[]}"));
        assertTrue("够阈值的老台账仍应停写", ledger.paused(today()));
        assertEquals(today().plusDays(7).toString(), ledger.pausedUntilText(today()));
    }

    @Test
    public void oldLedgerGetsPauseDateWrittenBackImmediately() {
        // 关键回归：published 为空时 reconcileLedger 会早 return，
        // 兜底值如果只留在内存里就永远写不进文件，看板每次读到缺字段又按「今天」重算，等于永久停写。
        File file = writeTemp("{\"strikes\":2,\"published\":[]}");
        WatchaReviewLedger ledger = WatchaReviewLedger.load(file);

        String onDisk;
        try {
            onDisk = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        assertTrue("载入时就该把停写开始日写回文件，实际：" + onDisk,
                onDisk.contains("\"paused_since\":\"" + today() + "\""));

        // 第二天重读必须还是同一天开始，不能变成「今天刚开始停」
        WatchaReviewLedger reloaded = WatchaReviewLedger.load(file);
        assertEquals("重读后结束日期不能漂", today().plusDays(7).toString(),
                reloaded.pausedUntilText(today()));
    }

    @Test
    public void pausedDateSurvivesRoundTripAndStillExpires() throws Exception {
        Path dir = Files.createTempDirectory("watcha-ledger-pause");
        File file = dir.resolve("watcha-review-ledger.json").toFile();
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        String recent = java.time.Instant.now().minusSeconds(3L * 86400).toString();
        ledger.record(1L, 100, recent);
        ledger.record(2L, 101, recent);
        ledger.record(3L, 102, recent);
        Set<Long> alive = new HashSet<Long>();
        alive.add(3L);
        ledger.reconcile(alive);
        ledger.save(file);

        WatchaReviewLedger reloaded = WatchaReviewLedger.load(file);
        assertEquals("paused_since 要能落盘重读", today().plusDays(7).toString(),
                reloaded.pausedUntilText(today()));
        assertTrue(reloaded.expireIfDue(today().plusDays(8)));
        reloaded.save(file);
        assertFalse("恢复状态也要落盘，重读后不该再是停写",
                WatchaReviewLedger.load(file).paused(today().plusDays(8)));
    }

    @Test
    public void survivesRoundTripThroughFile() throws Exception {
        File file = File.createTempFile("watcha-ledger", ".json");
        file.deleteOnExit();
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        String recent = java.time.Instant.now().minusSeconds(2L * 86400).toString();
        ledger.record(9L, 200, recent);
        ledger.record(10L, 201, recent);
        Set<Long> alive = new HashSet<Long>();
        alive.add(10L);
        ledger.reconcile(alive);
        ledger.save(file);

        WatchaReviewLedger reloaded = WatchaReviewLedger.load(file);
        assertEquals(1, reloaded.strikes());
        assertEquals(2, reloaded.publishedCount());
    }

    @Test
    public void emptyResponseDoesNotTripTheBreaker() {
        // 真实台账里有 2 条超过 24h 宽限期的猹评，一次空返回（接口改版 / 200 但无数据）
        // 就会让 strikes 直接到 2、误停 7 天，而且写进文件不会自愈。
        // 所有历史猹评同时消失是不可能的，这种情况判定为接口异常。
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        String recent = java.time.Instant.now().minusSeconds(3L * 86400).toString();
        ledger.record(1L, 100, recent);
        ledger.record(2L, 101, recent);

        assertEquals("空返回不该判为丢失", 0, ledger.reconcile(new HashSet<Long>()));
        assertEquals("strikes 必须还是 0", 0, ledger.strikes());
        assertFalse("不能因此停写", ledger.paused(today()));
        assertTrue("但要标记为存疑，让人知道对账没成功", ledger.suspect());
    }

    @Test
    public void partialMatchStillCountsAsGenuineLoss() {
        // 只要有一条命中，就说明接口本身是好的，其余查不到的就是真的没了。
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        String recent = java.time.Instant.now().minusSeconds(3L * 86400).toString();
        ledger.record(1L, 100, recent);
        ledger.record(2L, 101, recent);

        Set<Long> alive = new HashSet<Long>();
        alive.add(1L);
        assertEquals("只丢了一条就是真丢了", 1, ledger.reconcile(alive));
        assertEquals(1, ledger.strikes());
        assertFalse("部分命中不算存疑", ledger.suspect());
    }

    @Test
    public void suspectClearsOnceReconcileMatchesAgain() {
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        String recent = java.time.Instant.now().minusSeconds(3L * 86400).toString();
        ledger.record(1L, 100, recent);

        ledger.reconcile(new HashSet<Long>());
        assertTrue(ledger.suspect());

        Set<Long> alive = new HashSet<Long>();
        alive.add(1L);
        assertEquals("恢复后不该判丢失", 0, ledger.reconcile(alive));
        assertFalse("接口恢复正常后标记要清掉", ledger.suspect());
    }

    @Test
    public void stillInsideGraceWindowIsNotCountedAsSuspect() {
        // 刚发的还在审核期，本来就查不到，不能因此报存疑。
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        ledger.record(3L, 102, java.time.Instant.now().toString());

        assertEquals(0, ledger.reconcile(new HashSet<Long>()));
        assertFalse("宽限期内的条目不该触发存疑", ledger.suspect());
    }

    @Test
    public void missingFileLoadsEmpty() {
        WatchaReviewLedger ledger = WatchaReviewLedger.load(new File("/tmp/no-such-ledger-xyz.json"));
        assertEquals(0, ledger.publishedCount());
        assertEquals(0, ledger.strikes());
        assertFalse(ledger.unreadable());
        assertFalse(ledger.paused(today()));
        assertNull(ledger.pausedUntilText(today()));
    }

    /** 把一段 JSON 写进临时文件，供 load 使用。 */
    private static File writeTemp(String json) {
        try {
            File file = File.createTempFile("watcha-ledger", ".json");
            file.deleteOnExit();
            Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
            return file;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    public void saveReplacesFileWithoutLeavingTempFile() throws Exception {
        Path dir = Files.createTempDirectory("watcha-ledger");
        File file = dir.resolve("watcha-review-ledger.json").toFile();
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        ledger.record(1L, 100, java.time.Instant.now().toString());
        ledger.save(file);
        ledger.record(2L, 101, java.time.Instant.now().toString());
        ledger.save(file);

        assertEquals(2, WatchaReviewLedger.load(file).publishedCount());
        assertFalse("改名完成后不应残留临时文件", Files.exists(dir.resolve("watcha-review-ledger.json.tmp")));
    }

    @Test
    public void truncatedFileFailsClosed() throws Exception {
        File file = File.createTempFile("watcha-ledger", ".json");
        file.deleteOnExit();
        Files.write(file.toPath(), "{\"strikes\":0,\"published\":[{\"id\":".getBytes(StandardCharsets.UTF_8));

        WatchaReviewLedger ledger = WatchaReviewLedger.load(file);

        assertTrue(ledger.unreadable());
        assertTrue("读不出来的台账不能当成零违规继续发", ledger.paused(today()));
        assertNull("不可读时不给结束日期，免得让人以为会自动恢复", ledger.pausedUntilText(today()));
        assertFalse("不可读时不能靠到期自动恢复", ledger.expireIfDue(today().plusDays(30)));
    }

    @Test
    public void unreadableFileIsKeptForInspection() throws Exception {
        File file = File.createTempFile("watcha-ledger", ".json");
        file.deleteOnExit();
        byte[] broken = "not json".getBytes(StandardCharsets.UTF_8);
        Files.write(file.toPath(), broken);

        WatchaReviewLedger ledger = WatchaReviewLedger.load(file);
        ledger.record(5L, 105, java.time.Instant.now().toString());
        ledger.save(file);

        assertArrayEquals("不能用空台账覆盖掉坏文件，否则下次读到的就是正常的零违规", broken,
                Files.readAllBytes(file.toPath()));
    }

    @Test
    public void refusesNonFilesAndMalformedButParseableState() throws Exception {
        Path dir = Files.createTempDirectory("ledger-invalid");
        assertTrue(WatchaReviewLedger.load(dir.toFile()).unreadable());
        for (String text : new String[]{"{}", "{\"strikes\":\"bad\",\"published\":[]}",
                "{\"strikes\":0,\"published\":[{}]}", "{\"strikes\":1,\"published\":[],\"paused_since\":\"bad\"}"}) {
            File file = writeTemp(text);
            assertTrue(WatchaReviewLedger.load(file).unreadable());
            assertTrue(WatchaWarning.read(file).unreadable());
            assertTrue(WatchaRestriction.read(file).unreadable());
            assertEquals(text, Files.readString(file.toPath()));
        }
    }

    @Test
    public void failedJournalWriteBlocksSubmission() throws Exception {
        Path nonDirectory = Files.createTempFile("invalid-dir", ".txt");
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        org.junit.Assert.assertThrows(IllegalStateException.class,
                () -> ledger.beginSubmission(7, nonDirectory.resolve("ledger").toFile()));
        assertTrue(ledger.unreadable());
    }
}
