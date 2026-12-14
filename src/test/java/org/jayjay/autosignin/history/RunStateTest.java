package org.jayjay.autosignin.history;

import cn.hutool.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 运行态判定：只看运行记录区分不出「还没到点」「正在跑」「真漏了」，
 * 这里用显式时间把三种情况的边界钉死，不依赖当前时刻。
 */
public class RunStateTest {

    private static final java.time.ZoneId SHANGHAI = org.jayjay.autosignin.util.Clock.SHANGHAI;

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    /** 固定的一天，所有断言都以它为基准，不会随运行日期漂移。 */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 5);

    private static Instant at(int hour, int minute) {
        return ZonedDateTime.of(DAY, LocalTime.of(hour, minute), SHANGHAI).toInstant();
    }

    private JSONObject state(boolean running, Instant startedAt, String schedule) {
        JSONObject json = new JSONObject().set("running", running);
        if (startedAt != null) {
            json.set("startedAt", RunState.iso(startedAt));
        }
        if (schedule != null) {
            json.set("schedule", schedule);
        }
        return json;
    }

    @Test
    public void 标着在跑且未超时就是运行中() {
        String result = RunState.classify(
                state(true, at(9, 11), "11 9 * * *"), false, at(9, 20), 26, null);

        assertEquals("running", result);
    }

    @Test
    public void 标着在跑但超过上限按未正常结束处理() {
        // 一轮实测二十多分钟，留到三小时；超过还标着 running 说明进程被杀了。
        Instant started = at(9, 11);
        Instant now = started.plus(RunState.RUNNING_LIMIT).plusSeconds(1);

        String result = RunState.classify(state(true, started, "11 9 * * *"), false, now, 26, null);

        assertEquals("interrupted", result);
    }

    @Test
    public void 今天有完成记录优先算已完成() {
        String result = RunState.classify(
                state(false, null, "11 9 * * *"), true, at(23, 0), 26, at(9, 40));

        assertEquals("done", result);
    }

    @Test
    public void 计划时间未到且无记录算等待() {
        String result = RunState.classify(
                state(false, null, "11 9 * * *"), false, at(6, 0), 26, at(9, 40).minus(Duration.ofDays(1)));

        assertEquals("notDue", result);
    }

    @Test
    public void 计划时间已过宽限仍无记录才算漏跑() {
        // 9:11 计划，10:11 是宽限末尾；10:12 才该说漏了。
        Instant last = at(9, 40).minus(Duration.ofDays(1));
        assertEquals("notDue", RunState.classify(
                state(false, null, "11 9 * * *"), false, at(10, 11), 26, last));
        assertEquals("missed", RunState.classify(
                state(false, null, "11 9 * * *"), false, at(10, 12), 26, last));
    }

    @Test
    public void 没有计划时间时按距上次完成时长兜底() {
        Instant last = at(9, 40).minus(Duration.ofDays(1));

        // 距上次完成 26 小时，阈值 27 小时：还没到该提醒的程度。
        assertEquals("notDue", RunState.classify(new JSONObject(), false, at(12, 0), 27, last));
        assertEquals("missed", RunState.classify(new JSONObject(), false, at(12, 0), 26, last));
    }

    @Test
    public void 没有计划时间也没有历史记录时不判定遗漏() {
        assertEquals("新部署不该立刻标红", "unknown",
                RunState.classify(new JSONObject(), false, at(12, 0), 26, null));
    }

    @Test
    public void 只认标准五段式里的固定时分() {
        assertEquals(LocalTime.of(9, 11), RunState.plannedToday("11 9 * * *"));
        assertEquals(LocalTime.of(0, 30), RunState.plannedToday("30 0 * * 1-5"));
        // 星号与步长在签到场景没意义，宁可退回兜底也不要猜一个时间。
        assertNull(RunState.plannedToday("*/10 * * * *"));
        assertNull(RunState.plannedToday("11 * * * *"));
        assertNull(RunState.plannedToday("11 9"));
        assertNull(RunState.plannedToday("99 9 * * *"));
        assertNull(RunState.plannedToday(null));
    }

    // ==================== 落盘 ====================

    @Test
    public void 标记与清除都落在状态目录下() throws Exception {
        Path stateDir = folder.newFolder("state").toPath();

        RunState.markRunning(stateDir, at(9, 11));
        JSONObject running = RunState.read(stateDir);
        assertTrue(running.getBool("running", false));
        assertEquals("2026-12-05T09:11+08:00", running.getStr("startedAt"));

        RunState.markFinished(stateDir, at(9, 40));
        assertFalse(RunState.read(stateDir).getBool("running", true));
    }

    @Test
    public void 状态文件坏掉时按没有信息处理() throws Exception {
        Path stateDir = folder.newFolder("state").toPath();
        Files.write(RunState.file(stateDir), "{broken".getBytes(StandardCharsets.UTF_8));

        assertTrue("不能抛异常，也不能当正在跑", RunState.read(stateDir).isEmpty());
    }

    @Test
    public void 没有状态文件时返回空对象() throws Exception {
        Path stateDir = folder.newFolder("state").toPath();

        assertTrue(RunState.read(stateDir).isEmpty());
        assertNull(RunState.file(null));
    }

    @Test
    public void completedRunKeepsNextDaySchedule() throws Exception {
        Path dir = folder.newFolder("scheduled").toPath();
        Files.writeString(RunState.file(dir), state(true, at(9, 11), "11 9 * * *").toString());
        RunState.markFinished(dir, at(9, 35));
        assertEquals("missed", RunState.classify(RunState.read(dir), false, at(10, 30).plusSeconds(86400),
                26, at(9, 35)));
    }
}
