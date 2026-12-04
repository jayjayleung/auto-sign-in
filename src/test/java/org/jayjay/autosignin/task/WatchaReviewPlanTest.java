package org.jayjay.autosignin.task;

import org.junit.Test;

import java.time.LocalDate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 形状计划的抽样必须落回真实分布，否则「随机化」只是换了个模子。
 */
public class WatchaReviewPlanTest {

    @Test
    public void sameSeedGivesSamePlan() {
        WatchaReviewPlan first = WatchaReviewPlan.plan(WatchaReviewPlan.seed(LocalDate.of(2026, 11, 27), 42), 0.35, 25);
        WatchaReviewPlan second = WatchaReviewPlan.plan(WatchaReviewPlan.seed(LocalDate.of(2026, 11, 27), 42), 0.35, 25);
        assertEquals(first.toString(), second.toString());
        assertEquals(first.targetChars, second.targetChars);
        assertEquals(first.paragraphs, second.paragraphs);
        assertEquals(first.delayMinutes, second.delayMinutes);
    }

    @Test
    public void differentDaysGiveDifferentPlans() {
        WatchaReviewPlan monday = WatchaReviewPlan.plan(WatchaReviewPlan.seed(LocalDate.of(2026, 11, 23), 42), 0, 25);
        WatchaReviewPlan tuesday = WatchaReviewPlan.plan(WatchaReviewPlan.seed(LocalDate.of(2026, 11, 24), 42), 0, 25);
        assertFalse("相邻两天不该抽出完全一样的形状",
                monday.targetChars == tuesday.targetChars && monday.paragraphs == tuesday.paragraphs
                        && monday.delayMinutes == tuesday.delayMinutes);
    }

    @Test
    public void skipRateIsRespected() {
        assertTrue("skipRate=1 时一条都不发", WatchaReviewPlan.plan(1L, 1, 0).skip);
        assertFalse("skipRate=0 时一定发", WatchaReviewPlan.plan(1L, 0, 0).skip);
    }

    @Test
    public void samplesFollowMeasuredDistribution() {
        int total = 4000;
        int skipped = 0;
        int dislike = 0;
        int withImage = 0;
        int withHeading = 0;
        for (int seed = 0; seed < total; seed++) {
            WatchaReviewPlan plan = WatchaReviewPlan.plan(seed, 0.35, 25);
            if (plan.skip) {
                skipped++;
                continue;
            }
            if (plan.voteValue == 2) {
                dislike++;
            }
            if (plan.image) {
                withImage++;
            }
            if (plan.heading) {
                withHeading++;
            }
            assertTrue("字数越界：" + plan, plan.targetChars >= 16 && plan.targetChars <= 1400);
            assertTrue("段数越界：" + plan, plan.paragraphs >= 1 && plan.paragraphs <= 8);
            assertTrue(plan.minChars() < plan.maxChars());
            assertTrue("延迟越界：" + plan, plan.delayMinutes >= 0 && plan.delayMinutes <= 25);
        }
        int published = total - skipped;
        // 节奏从「每天掷硬币」改成了「按周聚类」，跳过率由静默周概率决定，实测 40%-50%
        assertTrue("跳过率应在合理区间，实际 " + skipped * 100.0 / total,
                skipped > total * 0.35 && skipped < total * 0.55);
        assertTrue("不推荐比例应接近 20%，实际 " + dislike * 100.0 / published,
                dislike > published * 0.15 && dislike < published * 0.25);
        assertTrue("中等人格配图率应接近 12%，实际 " + withImage * 100.0 / published,
                withImage > published * 0.07 && withImage < published * 0.18);
        assertTrue("小标题比例应接近 2%，实际 " + withHeading * 100.0 / published, withHeading < published * 0.05);
    }

    @Test
    public void singleParagraphReviewsStayUnadorned() {
        boolean sawShort = false;
        for (int seed = 0; seed < 6000; seed++) {
            WatchaReviewPlan plan = WatchaReviewPlan.plan(seed, 0, 0);
            if (plan.skip || plan.paragraphs != 1 || plan.targetChars > 120) {
                continue;
            }
            sawShort = true;
            assertFalse("短评不挂小标题", plan.heading);
            assertFalse("短评不加引用", plan.quote);
        }
        assertTrue("样本里应该出现短单段评", sawShort);
    }

    @Test
    public void personasKeepTheirOwnStyle() {
        int shortWithImage = 0;
        int shortTotal = 0;
        int longWithImage = 0;
        int longTotal = 0;
        int shortOneParagraph = 0;
        for (int seed = 0; seed < 20000; seed++) {
            WatchaReviewPlan shortPlan = WatchaReviewPlan.plan(seed, 0, 0, WatchaReviewPlan.Persona.SHORT);
            if (!shortPlan.skip) {
                shortTotal++;
                if (shortPlan.image) {
                    shortWithImage++;
                }
                if (shortPlan.paragraphs == 1) {
                    shortOneParagraph++;
                }
                assertTrue("短评人格不该写出长文：" + shortPlan.targetChars, shortPlan.targetChars <= 120);
            }
            WatchaReviewPlan longPlan = WatchaReviewPlan.plan(seed, 0, 0, WatchaReviewPlan.Persona.LONG);
            if (!longPlan.skip) {
                longTotal++;
                if (longPlan.image) {
                    longWithImage++;
                }
                assertTrue("长评人格不该写出短评：" + longPlan.targetChars, longPlan.targetChars >= 350);
            }
        }
        double shortImageRate = shortWithImage * 1.0 / shortTotal;
        double longImageRate = longWithImage * 1.0 / longTotal;
        double shortSingleParagraph = shortOneParagraph * 1.0 / shortTotal;
        assertTrue("短评型几乎不配图，实际 " + shortImageRate, shortImageRate < 0.05);
        assertTrue("长评型经常配图，实际 " + longImageRate, longImageRate > 0.60);
        assertTrue("短评型以单段为主，实际 " + shortSingleParagraph, shortSingleParagraph > 0.85);
    }

    @Test
    public void mediumPersonaMatchesAccountHistory() {
        int total = 0;
        int oneParagraph = 0;
        int tooLong = 0;
        for (int seed = 0; seed < 20000; seed++) {
            WatchaReviewPlan plan = WatchaReviewPlan.plan(seed, 0, 0, WatchaReviewPlan.Persona.MEDIUM);
            if (plan.skip) {
                continue;
            }
            total++;
            if (plan.paragraphs == 1) {
                oneParagraph++;
            }
            if (plan.targetChars > 400) {
                tooLong++;
            }
        }
        double single = oneParagraph * 1.0 / total;
        // 超过 260 字会强制分段，所以单段占比落在 40% 上下，和站点实测的 42% 一致
        assertTrue("单段占比应接近实测的 42%，实际 " + single, single > 0.33 && single < 0.52);
        assertTrue("中等人格不该经常写超长文", tooLong * 1.0 / total < 0.05);
    }

    @Test
    public void rhythmProducesBurstsAndGaps() {
        int active = 0;
        int longestGap = 0;
        int longestRun = 0;
        int gap = 0;
        int run = 0;
        java.time.LocalDate start = java.time.LocalDate.of(2026, 1, 1);
        for (int index = 0; index < 730; index++) {
            boolean on = WatchaReviewPlan.activeOn(start.plusDays(index).toEpochDay(), 0.3);
            if (on) {
                active++;
                if (gap > longestGap) {
                    longestGap = gap;
                }
                gap = 0;
                run++;
                if (run > longestRun) {
                    longestRun = run;
                }
            } else {
                gap++;
                run = 0;
            }
        }
        double perWeek = active / (730 / 7.0);
        assertTrue("每周应在 3-5 条之间，实际 " + perWeek, perWeek > 3 && perWeek < 5);
        assertTrue("真人会有连续写的日子，实际最长 " + longestRun + " 天", longestRun >= 4);
        assertTrue("真人会有整段空档，实际最长 " + longestGap + " 天", longestGap >= 5);
    }

    @Test
    public void delayStaysZeroWhenDisabled() {
        for (int seed = 0; seed < 200; seed++) {
            assertEquals(0, WatchaReviewPlan.plan(seed, 0, 0).delayMinutes);
        }
    }

    // ==================== 发帖节奏 ====================

    @Test
    public void postRhythmNeverExceedsTheWeeklyQuota() {
        // 站点周任务允许 3 篇，节奏模型只能在 0-3 之间排，不能排出第 4 篇。
        java.time.LocalDate start = java.time.LocalDate.of(2026, 1, 5);
        for (int seed = 0; seed < 40; seed++) {
            for (int week = 0; week < 30; week++) {
                java.time.LocalDate monday = start.plusDays(week * 7L);
                int quota = WatchaReviewPlan.postRhythmOn(monday, 0.4, seed).quota;
                int picked = 0;
                for (int day = 0; day < 7; day++) {
                    if (WatchaReviewPlan.postRhythmOn(monday.plusDays(day), 0.4, seed).today) {
                        picked++;
                    }
                }
                assertTrue("配额应在 0-3 之间，实际 " + quota, quota >= 0 && quota <= 3);
                assertEquals("一周内被选中的天数必须等于配额（seed " + seed + " 第 " + week + " 周）",
                        quota, picked);
            }
        }
    }

    @Test
    public void postRhythmSpreadsAcrossTheWeekInsteadOfFrontLoading() {
        // 老逻辑「配额没满就每天发」的结果是周一到周三各一篇、后四天没有，
        // 线上实测 11-17(二) 11-18(三) 11-23(一) 11-24(二) 11-25(三) 11-30(一) 12-01(二) 12-02(三) 就是这个形状。
        int[] byWeekday = new int[8];
        int total = 0;
        java.time.LocalDate start = java.time.LocalDate.of(2026, 1, 5);
        for (int week = 0; week < 260; week++) {
            for (int day = 0; day < 7; day++) {
                java.time.LocalDate date = start.plusDays(week * 7L + day);
                if (WatchaReviewPlan.postRhythmOn(date, 0.4, 6879).today) {
                    byWeekday[date.getDayOfWeek().getValue()]++;
                    total++;
                }
            }
        }
        assertTrue("样本太少，检查不到分布", total > 200);
        for (int weekday = 1; weekday <= 7; weekday++) {
            double share = byWeekday[weekday] / (double) total;
            assertTrue("星期 " + weekday + " 只占 " + String.format("%.1f%%", share * 100)
                            + "，说明帖子仍挤在每周前几天",
                    share > 0.08 && share < 0.23);
        }
    }

    @Test
    public void postRhythmIncludesQuietWeeks() {
        // 真人不会每周稳定三篇：要允许整周不写。
        int emptyWeeks = 0;
        int fullWeeks = 0;
        int weeks = 0;
        java.time.LocalDate start = java.time.LocalDate.of(2026, 1, 5);
        for (int week = 0; week < 200; week++) {
            int quota = WatchaReviewPlan.postRhythmOn(start.plusDays(week * 7L), 0.4, 6879).quota;
            if (quota == 0) {
                emptyWeeks++;
            }
            if (quota == 3) {
                fullWeeks++;
            }
            weeks++;
        }
        assertTrue("应当有整周不写的情况，实际 " + emptyWeeks + "/" + weeks, emptyWeeks > weeks / 20);
        assertTrue("也要有写满 3 篇的周，实际 " + fullWeeks + "/" + weeks, fullWeeks > weeks / 10);
    }

    @Test
    public void postRhythmIsStableForTheSameWeek() {
        // 同一周内每天都问一次，必须得到同一个配额，否则重跑会一会儿发一会儿不发。
        java.time.LocalDate monday = java.time.LocalDate.of(2026, 12, 7);
        int quota = WatchaReviewPlan.postRhythmOn(monday, 0.4, 6879).quota;
        for (int day = 0; day < 7; day++) {
            assertEquals("同周配额必须稳定", quota,
                    WatchaReviewPlan.postRhythmOn(monday.plusDays(day), 0.4, 6879).quota);
        }
    }

    @Test
    public void postRhythmUsesNaturalWeekNotEpochBlocks() {
        // rhythmOn 按 epochDay/7 切块（1970-01-01 是周四，块边界是周四到周三），
        // 帖子的配额按自然周（周一到周日）算，跨周日不能换配额。
        java.time.LocalDate sunday = java.time.LocalDate.of(2026, 12, 13);
        assertEquals("周日属于本周，配额应与周一一致",
                WatchaReviewPlan.postRhythmOn(sunday.minusDays(6), 0.4, 6879).quota,
                WatchaReviewPlan.postRhythmOn(sunday, 0.4, 6879).quota);
        assertFalse("下周一必须重新抽（配额或选中日不同即视为新一周）",
                WatchaReviewPlan.postRhythmOn(sunday, 0.4, 6879).quota
                        == WatchaReviewPlan.postRhythmOn(sunday.plusDays(1), 0.4, 6879).quota
                        && WatchaReviewPlan.postRhythmOn(sunday, 0.4, 6879).today
                        == WatchaReviewPlan.postRhythmOn(sunday.plusDays(1), 0.4, 6879).today);
    }

    @Test
    public void restDayExplainsWhyAndNamesTheNextActiveDay() {
        // 线上实况（2026-11-30，账号 15913213996）：本周是静默周，只排了 1 个活跃日。
        // 推送以前只说「推荐产品都已评过」，把设计好的空档说成了故障。
        int weekSeed = Math.abs("15913213996".hashCode()) % 997;
        LocalDate today = LocalDate.of(2026, 11, 30);
        assertFalse("这天按节奏模型就该休息",
                WatchaReviewPlan.activeOn(today.toEpochDay(), 0.3, weekSeed));

        WatchaReviewPlan.Rhythm rhythm = WatchaReviewPlan.rhythmOn(today.toEpochDay(), 0.3, weekSeed);
        assertTrue("要说明是静默周：" + rhythm.describe(), rhythm.describe().contains("静默周"));
        assertFalse(rhythm.today);

        LocalDate next = WatchaReviewPlan.nextActiveDay(today, 0.3, weekSeed);
        assertEquals(LocalDate.of(2026, 12, 2), next);
        assertTrue("给出的那天必须真能发", WatchaReviewPlan.activeOn(next.toEpochDay(), 0.3, weekSeed));
        for (LocalDate day = today.plusDays(1); day.isBefore(next); day = day.plusDays(1)) {
            assertFalse("中间不能漏掉活跃日 " + day,
                    WatchaReviewPlan.activeOn(day.toEpochDay(), 0.3, weekSeed));
        }
    }

    @Test
    public void rhythmDescriptionDiffersForActiveWeek() {
        // 活跃周里的休息日不能报成「静默周」，否则读起来像是这周都不用写。
        boolean seenActiveWeekRest = false;
        for (int offset = 0; offset < 400; offset++) {
            LocalDate day = LocalDate.of(2026, 1, 1).plusDays(offset);
            WatchaReviewPlan.Rhythm rhythm = WatchaReviewPlan.rhythmOn(day.toEpochDay(), 0.3, 7);
            if (!rhythm.quietWeek && !rhythm.today) {
                seenActiveWeekRest = true;
                assertTrue("活跃周的休息日要说清是这周排期里没有今天：" + rhythm.describe(),
                        rhythm.describe().contains("活跃周") && rhythm.describe().contains("今天不在其中"));
            }
        }
        assertTrue("样本里应当出现过活跃周的休息日", seenActiveWeekRest);
    }

    @Test
    public void nextActiveDayIsNullWhenNothingWithinTwoWeeks() {
        // 概率为 0 时每周都排满，任意一天都是活跃日，所以从休息日出发必然能找到下一个。
        // 反过来概率为 1 时可能整周都不排，找不到就返回 null，让推送只说「今天不写」。
        boolean sawNull = false;
        for (int offset = 0; offset < 60; offset++) {
            LocalDate day = LocalDate.of(2026, 1, 1).plusDays(offset);
            if (WatchaReviewPlan.nextActiveDay(day, 1.0, 0) == null) {
                sawNull = true;
            }
        }
        assertTrue("概率拉满时应当出现「两周内都没有活跃日」的情况", sawNull);
    }

    @Test
    public void activeDayDescriptionNeverSaysTodayIsNotIncluded() {
        // 活跃日说「今天不在其中」是自相矛盾：这句话只在休息日成立。
        boolean seenActiveDay = false;
        for (int offset = 0; offset < 400; offset++) {
            LocalDate day = LocalDate.of(2026, 1, 1).plusDays(offset);
            WatchaReviewPlan.Rhythm rhythm = WatchaReviewPlan.rhythmOn(day.toEpochDay(), 0.3, 7);
            if (rhythm.today) {
                seenActiveDay = true;
                assertFalse("活跃日不能说「今天不在其中」：" + day + " → " + rhythm.describe(),
                        rhythm.describe().contains("今天不在其中"));
            } else {
                assertTrue("休息日要说明今天没排上：" + day + " → " + rhythm.describe(),
                        rhythm.describe().contains("今天不在其中"));
            }
        }
        assertTrue("样本里应当出现过活跃日", seenActiveDay);
    }
}
