package org.jayjay.autosignin.task;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.junit.Test;

import java.time.LocalDate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 互评闭环的互斥与去重判定。
 * <p>
 * 这三个函数决定了「兄弟账号之间会不会重复操作同一件事」。
 * 判错的后果不只是多打几次请求——三个账号在同一个问答下反复出现，
 * 正是站点判「自问自答刷量」的证据，也是这批账号被锁的直接诱因之一。
 */
public class SiemensPipelineTest {

    private static final String TODAY = LocalDate.now(
            java.time.ZoneId.of("Asia/Shanghai")).toString();

    // ==================== 认领互斥 ====================

    @Test
    public void 今天被兄弟账号认领过就不该再抢() {
        JSONObject round = round("\"claimUid\":\"1820833\",\"claimAt\":\"" + TODAY + "\"");

        assertTrue(SiemensPipeline.claimedByOther(round, "1579302"));
    }

    @Test
    public void 自己认领的不算被别人占着() {
        JSONObject round = round("\"claimUid\":\"1820833\",\"claimAt\":\"" + TODAY + "\"");

        assertFalse(SiemensPipeline.claimedByOther(round, "1820833"));
    }

    @Test
    public void 昨天认领的今天可以重新抢() {
        JSONObject round = round("\"claimUid\":\"1820833\",\"claimAt\":\"2026-01-01\"");

        assertFalse("认领只在当天有效，过期的竞争锁不该一直挡着",
                SiemensPipeline.claimedByOther(round, "1579302"));
    }

    @Test
    public void 认领方失败后让给别人() {
        JSONObject round = round("\"claimUid\":\"1820833\",\"claimAt\":\"" + TODAY
                + "\",\"answerFailed\":true");

        assertFalse("对方明确失败过，今天该换人试",
                SiemensPipeline.claimedByOther(round, "1579302"));
    }

    @Test
    public void 没有认领记录时不算被占() {
        assertFalse(SiemensPipeline.claimedByOther(round(""), "1579302"));
        assertFalse(SiemensPipeline.claimedByOther(round("\"claimUid\":\"1820833\""), "1579302"));
        assertFalse(SiemensPipeline.claimedByOther(round("\"claimAt\":\"" + TODAY + "\""), "1579302"));
    }

    // ==================== 评论去重 ====================

    @Test
    public void 已经评论过的不再重复评论() {
        JSONObject round = round("\"commentedBy\":[\"1820833\",\"1579302\"]");

        assertTrue(SiemensPipeline.alreadyCommented(round, "1820833"));
        assertTrue(SiemensPipeline.alreadyCommented(round, "1579302"));
        assertFalse(SiemensPipeline.alreadyCommented(round, "1820814"));
    }

    @Test
    public void 没有评论记录时返回false() {
        assertFalse(SiemensPipeline.alreadyCommented(round(""), "1820833"));
        assertFalse(SiemensPipeline.alreadyCommented(round("\"commentedBy\":[]"), "1820833"));
    }

    // ==================== 过期问题 ====================

    @Test
    public void 超过作答窗口的问题算过期() {
        String old = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).minusDays(10).toString();

        assertTrue(SiemensPipeline.isStaleToAnswer(round("\"askedAt\":\"" + old + "\"")));
    }

    @Test
    public void 窗口内的问题还能答() {
        assertFalse(SiemensPipeline.isStaleToAnswer(round("\"askedAt\":\"" + TODAY + "\"")));
    }

    @Test
    public void 没有提问日期时按还能答处理() {
        // 老记录没写日期，多打一次请求的代价远小于漏答一条问题。
        assertFalse(SiemensPipeline.isStaleToAnswer(round("")));
        assertFalse(SiemensPipeline.isStaleToAnswer(null));
    }

    @Test
    public void 日期格式坏掉时不当成过期() {
        assertFalse(SiemensPipeline.isStaleToAnswer(round("\"askedAt\":\"not-a-date\"")));
    }

    // ==================== 轮次查找 ====================

    @Test
    public void 按问题ID找到对应轮次() {
        JSONObject first = round("\"qid\":\"q1\"");
        JSONObject second = round("\"qid\":\"q2\"");
        JSONArray rounds = new JSONArray().put(first).put(second);

        assertSame(second, SiemensPipeline.findRound(rounds, "q2"));
        assertSame(first, SiemensPipeline.findRound(rounds, "q1"));
    }

    @Test
    public void 找不到时返回null() {
        JSONArray rounds = new JSONArray().put(round("\"qid\":\"q1\""));

        assertNull(SiemensPipeline.findRound(rounds, "q9"));
        assertNull(SiemensPipeline.findRound(new JSONArray(), "q1"));
    }

    @Test
    public void 跳过数组里的空元素() {
        JSONArray rounds = new JSONArray();
        rounds.add(null);
        rounds.add(round("\"qid\":\"q1\""));

        assertEquals("q1", SiemensPipeline.findRound(rounds, "q1").getStr("qid"));
    }

    private static JSONObject round(String body) {
        String text = body.trim().isEmpty() ? "{}" : "{" + body + "}";
        return JSONUtil.parseObj(text);
    }
}
