package org.jayjay.autosignin.site;

import org.jayjay.autosignin.util.Clock;
import org.jayjay.autosignin.state.StateStore;
import org.jayjay.autosignin.state.StatusWriter;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.state.SiteStatus;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 西门子的健康状态快照。
 * <p>
 * 这里集中了原本散在看板里的全部西门子知识：标记文件名、故事连败阈值、
 * 内容库字段、锁定状态判定与时长计算。看板不再认识其中任何一项。
 * <p>
 * 阈值判断放在这里而不是页面里，是因为「连败 2 次该警告」属于业务规则，
 * 改规则时只该改一处、且不需要碰前端。
 */
public final class SiemensStatus {

    /** 故事连败到几次算需要人关注。与站点侧提醒文案的阈值不是同一个东西，这里只用来上色。 */
    private static final int STORY_STREAK_WARN = 2;

    private static final String SESSION_PREFIX = "siemens-session-";
    private static final String LOCK_PREFIX = "siemens-lock-";

    private SiemensStatus() {
    }

    private static final String LOCK_CARD = "站点锁定";
    private static final String LOCK_PROBLEM = "账号被站点锁定";

    static void publish(Path dir, Path shared, SiteResult result) {
        Path target = StatusWriter.file(dir, "siemens");
        StateStore.withFileLock(target, () -> {
            SiteStatus base = signStatus(dir, shared, result);
            writeSnapshot(dir, base, base.level());
            return null;
        });
    }

    /** 探测只更新锁定信息，保留签到时刻、上次失败状态和其余卡片。 */
    public static void refreshLock(Path dir) {
        Path target = StatusWriter.file(dir, "siemens");
        StateStore.withFileLock(target, () -> {
            if (!Files.isRegularFile(target)) {
                return null;
            }
            JSONObject raw = JSONUtil.parseObj(StateStore.readText(target));
            SiteStatus.Parsed parsed = SiteStatus.fromJson(raw);
            if (parsed.ok()) {
                SiteStatus base = parsed.status();
                // 旧版快照未拆分锁定等级，保留其原等级，等下次签到时更新。
                SiteStatus.Level level = SiteStatus.Level.parse(raw.getStr("signLevel", base.level().name()));
                writeSnapshot(dir, base, level);
            }
            return null;
        });
    }

    private static void writeSnapshot(Path dir, SiteStatus base, SiteStatus.Level signLevel) {
        JSONObject snapshot = withLock(dir, base, signLevel).toJson();
        snapshot.set("signLevel", signLevel.name());
        StateStore.of(dir).writeAtomic(StatusWriter.file(dir, "siemens"), snapshot.toString());
    }

    static SiteStatus build(Path stateDir, Path sharedDir, SiteResult result) {
        SiteStatus base = signStatus(stateDir, sharedDir, result);
        return withLock(stateDir, base, base.level());
    }

    private static SiteStatus withLock(Path dir, SiteStatus base, SiteStatus.Level signLevel) {
        SiteStatus.Builder builder = SiteStatus.builder("siemens").title(base.title())
                .updatedAt(base.updatedAt()).headline(base.headline()).applied(base.applied());
        base.cards().stream().filter(card -> !LOCK_CARD.equals(card.title())).forEach(builder::card);
        base.problems().stream().filter(problem -> !LOCK_PROBLEM.equals(problem)).forEach(builder::problem);
        builder.card(lockCard(dir));
        SiteStatus.Level lock = base.applied() ? lockLevel(dir) : SiteStatus.Level.MUTE;
        if (lock == SiteStatus.Level.BAD) {
            builder.problem(LOCK_PROBLEM);
            return builder.level(lock).build();
        }
        return builder.level(lock == SiteStatus.Level.WARN && signLevel == SiteStatus.Level.OK
                ? lock : signLevel).build();
    }

    private static SiteStatus signStatus(Path stateDir, Path sharedDir, SiteResult result) {
        SiteStatus.Builder builder = SiteStatus.builder("siemens")
                .title("西门子签到")
                .updatedAt(StatusFiles.now());

        // 按配置关闭时不该报「未执行」：那是用户主动关的，不是异常。
        boolean disabled = result == SiteResult.SKIPPED;

        List<SiteStatus.Card> cards = new ArrayList<SiteStatus.Card>();
        boolean warn = false;
        boolean bad = false;

        // ===== 签到与每日任务标记 =====
        // 两个标记语义不同，不能互相代替：
        //   siemens-signed-*  —— 今天签到过没有（看板头条看这个）
        //   siemens-ran-*     —— 今天的每日任务跑过没有（同时是防止重复发帖的去重闸门）
        // 以前只看 ran 标记，于是 SIEMENS_DAILY_TASKS=false 时「今日已执行」永远停在最后一次
        // 做任务那天，天天误报「今日未执行」，而实际上每天签到都成功了。
        String signedDate = StatusFiles.latestContent(stateDir, "siemens-signed-");
        boolean signedToday = StatusFiles.today().equals(signedDate);
        String challengeDate = StatusFiles.latestContent(stateDir, "siemens-challenge-");
        Integer storyStreak = StatusFiles.integer(
                StatusFiles.latestContent(stateDir, "siemens-story-streak-"));
        int notices = StatusFiles.countLines(StatusFiles.latest(stateDir, "siemens-coin-notices-"));
        Path session = StatusFiles.latest(stateDir, SESSION_PREFIX);

        List<SiteStatus.Field> signFields = new ArrayList<SiteStatus.Field>();
        if (disabled) {
            signFields.add(SiteStatus.Field.of("状态", "已按配置关闭", SiteStatus.Level.MUTE));
        } else {
            signFields.add(SiteStatus.Field.of("今日已签到", signedToday ? "是" : "否",
                    signedToday ? SiteStatus.Level.OK : SiteStatus.Level.WARN));
            if (!signedToday) {
                warn = true;
            }
        }
        signFields.add(SiteStatus.Field.of("最近签到", StrUtil.isBlank(signedDate) ? "—" : signedDate));
        signFields.add(SiteStatus.Field.of("挑战日期", StrUtil.isBlank(challengeDate) ? "—" : challengeDate));
        if (storyStreak == null) {
            signFields.add(SiteStatus.Field.of("故事连败", "—", SiteStatus.Level.MUTE));
        } else {
            SiteStatus.Level level = storyStreak >= STORY_STREAK_WARN ? SiteStatus.Level.BAD
                    : storyStreak > 0 ? SiteStatus.Level.WARN : SiteStatus.Level.OK;
            // 关闭期间不再投故事帖，连败不会继续增长，只是历史遗留，不该拉高级别。
            if (!disabled) {
                if (storyStreak >= STORY_STREAK_WARN) {
                    bad = true;
                } else if (storyStreak > 0) {
                    warn = true;
                }
            }
            signFields.add(SiteStatus.Field.of("故事连败", String.valueOf(storyStreak), level));
        }
        if (notices >= 0) {
            signFields.add(SiteStatus.Field.of("西币回执", notices + " 条（累计去重）"));
        }
        signFields.add(SiteStatus.Field.of("登录会话", session != null ? "已保存" : "无",
                session != null ? SiteStatus.Level.OK : SiteStatus.Level.WARN));
        cards.add(SiteStatus.Card.of("签到", signFields));

        // ===== 站点锁定 =====
        SiteStatus.Card bankCard = contentBankCard(stateDir);
        if (bankCard != null) {
            cards.add(bankCard);
        }

        // ===== 互评闭环 =====
        SiteStatus.Card pipelineCard = pipelineCard(sharedDir);
        if (pipelineCard != null) {
            cards.add(pipelineCard);
        }

        // ===== 总体判定 =====
        if (result == SiteResult.FAILED) {
            bad = true;
            builder.problem("本次签到失败");
        } else if (result == SiteResult.PARTIAL) {
            // 签到成了、但发帖/兑换某项真失败：标红，但别说成「签到失败」。
            bad = true;
            builder.problem("签到成功，但有一项没做完");
        }
        // 站点锁定时即便签到能过，提问/发帖/兑换也全被拦，是真正需要处理的问题。
        // 但按配置关闭时锁定不影响任何事，只作提示，不进问题列表。
        if (storyStreak != null && storyStreak >= STORY_STREAK_WARN && !disabled) {
            builder.problem("故事帖连败 " + storyStreak);
        }
        for (SiteStatus.Card card : cards) {
            builder.card(card);
        }
        SiteStatus.Level overall = bad ? SiteStatus.Level.BAD : warn ? SiteStatus.Level.WARN
                : disabled ? SiteStatus.Level.MUTE : SiteStatus.Level.OK;
        String headline = disabled ? "已按配置关闭"
                : result == SiteResult.FAILED ? "本次签到失败"
                : signedToday ? "今日已签到" : "今日未签到";
        // 关闭是主动选择：级别仍是 MUTE（不算异常），但 applied=false 让它不参与实例级健康度。
        return builder.level(overall).applied(!disabled).headline(headline).build();
    }

    /** 锁定状态，供总体判定与问题列表复用。 */
    private static SiteStatus.Level lockLevel(Path stateDir) {
        Path file = StatusFiles.latest(stateDir, LOCK_PREFIX);
        if (file == null) {
            return SiteStatus.Level.MUTE;
        }
        Map<String, Object> data = StatusFiles.jsonObject(file);
        String status = StrUtil.nullToEmpty((String) data.get("status"));
        if ("locked".equals(status)) {
            return SiteStatus.Level.BAD;
        }
        if ("unlocked".equals(status)) {
            return SiteStatus.Level.OK;
        }
        return SiteStatus.Level.WARN;
    }


    /**
     * 锁定卡片。
     * <p>
     * 站点不写处置期限，只能用「第一次看到锁定」到今天或解锁日的间隔推算，
     * 所以两个时间点都要原样给出，页面不做二次计算。
     */
    private static SiteStatus.Card lockCard(Path stateDir) {
        Path file = StatusFiles.latest(stateDir, LOCK_PREFIX);
        if (file == null) {
            return SiteStatus.Card.of(LOCK_CARD, Collections.singletonList(
                    SiteStatus.Field.of("当前状态", "还没有探测记录", SiteStatus.Level.MUTE)));
        }
        Map<String, Object> data = StatusFiles.jsonObject(file);
        String status = StrUtil.nullToEmpty((String) data.get("status"));
        String firstSeen = StrUtil.nullToEmpty((String) data.get("firstSeenLocked"));
        String unlockedAt = StrUtil.nullToEmpty((String) data.get("unlockedAt"));
        String checkedAt = StrUtil.nullToEmpty((String) data.get("checkedAt"));
        Long days = lockedDays(firstSeen, unlockedAt);

        List<SiteStatus.Field> fields = new ArrayList<SiteStatus.Field>();
        fields.add(SiteStatus.Field.of("当前状态", lockText(status), lockLevelOf(status)));
        fields.add(SiteStatus.Field.of("最近探测", display(checkedAt)));
        fields.add(SiteStatus.Field.of("首次发现锁定", display(firstSeen)));
        fields.add(SiteStatus.Field.of("恢复时间", display(unlockedAt)));
        if (days != null) {
            String text = "unlocked".equals(status) ? "共 " + days + " 天" : "已 " + days + " 天";
            fields.add(SiteStatus.Field.of("持续时间", text,
                    "unlocked".equals(status) ? SiteStatus.Level.OK : SiteStatus.Level.WARN));
        }

        SiteStatus.Table table = lockHistory(data);
        return SiteStatus.Card.of(LOCK_CARD, fields, table);
    }

    /**
     * 探测记录里的时间统一转成可读文本。
     * <p>
     * 原始格式是 ISO 偏移量（2026-11-28T12:00:01+08:00），直接显示在页面上太长，
     * 也会让「最近探测」和别处的时间格式不一致。
     */
    private static String display(String isoTimestamp) {
        if (StrUtil.isBlank(isoTimestamp)) {
            return "—";
        }
        try {
            return java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                    .format(java.time.OffsetDateTime.parse(isoTimestamp.trim())
                            .atZoneSameInstant(Clock.SHANGHAI));
        } catch (Exception e) {
            return isoTimestamp;
        }
    }

    private static SiteStatus.Level lockLevelOf(String status) {
        if ("locked".equals(status)) {
            return SiteStatus.Level.BAD;
        }
        if ("unlocked".equals(status)) {
            return SiteStatus.Level.OK;
        }
        return SiteStatus.Level.WARN;
    }

    private static String lockText(String status) {
        if ("locked".equals(status)) {
            return "被站点锁定";
        }
        if ("unlocked".equals(status)) {
            return "正常";
        }
        if ("session_expired".equals(status)) {
            return "会话过期，无法判断";
        }
        if ("no_session".equals(status)) {
            return "无会话，无法判断";
        }
        return "结果不确定";
    }

    /** 探测历史，最近 14 条，一天一条够看两周。 */    private static SiteStatus.Table lockHistory(Map<String, Object> data) {
        Object raw = data.get("history");
        if (!(raw instanceof JSONArray)) {
            return null;
        }
        JSONArray history = (JSONArray) raw;
        int from = Math.max(0, history.size() - 14);
        List<List<String>> rows = new ArrayList<List<String>>();
        for (int index = from; index < history.size(); index++) {
            JSONObject item = history.getJSONObject(index);
            if (item == null) {
                continue;
            }
            rows.add(Arrays.asList(
                    display(item.getStr("at")),
                    lockText(StrUtil.blankToDefault(item.getStr("status"), "unknown"))));
        }
        if (rows.isEmpty()) {
            return null;
        }
        return new SiteStatus.Table(Arrays.asList("探测时间", "结果"), rows);
    }

    /**
     * 首次锁定到解锁（未解锁时算到今天）的天数；没有基准时返回 null。
     * <p>
     * 这段计算原本在锁探测类里、被看板直接调用；现在收在站点侧，
     * 页面只显示算好的文案。
     */
    static Long lockedDays(String firstSeenLocked, String unlockedAt) {
        if (StrUtil.isBlank(firstSeenLocked)) {
            return null;
        }
        try {
            LocalDate start = java.time.OffsetDateTime.parse(firstSeenLocked.trim()).toLocalDate();
            LocalDate end = StrUtil.isBlank(unlockedAt)
                    ? LocalDate.now(Clock.SHANGHAI)
                    : java.time.OffsetDateTime.parse(unlockedAt.trim()).toLocalDate();
            long days = ChronoUnit.DAYS.between(start, end);
            return days < 0 ? null : days;
        } catch (Exception e) {
            return null;
        }
    }

    /** 内容库：按类型统计 ready/used/rejected。 */
    private static SiteStatus.Card contentBankCard(Path stateDir) {
        if (stateDir == null) {
            return null;
        }
        Path file = stateDir.resolve("siemens-content-bank.json");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        Map<String, int[]> byKind = new LinkedHashMap<String, int[]>();
        try {
            JSONArray items = JSONUtil.parseArray(
                    StateStore.readText(file));
            for (int index = 0; index < items.size(); index++) {
                JSONObject item = items.getJSONObject(index);
                if (item == null) {
                    continue;
                }
                String kind = StrUtil.blankToDefault(item.getStr("kind"), "unknown");
                String status = StrUtil.blankToDefault(item.getStr("status"), "unknown");
                int[] counts = byKind.get(kind);
                if (counts == null) {
                    counts = new int[3];
                    byKind.put(kind, counts);
                }
                counts[statusIndex(status)]++;
            }
        } catch (Exception e) {
            return SiteStatus.Card.of("内容库", Collections.singletonList(
                    SiteStatus.Field.of("状态", "文件解析失败", SiteStatus.Level.WARN)));
        }
        int[] total = new int[3];
        List<List<String>> rows = new ArrayList<List<String>>();
        for (Map.Entry<String, int[]> entry : byKind.entrySet()) {
            int[] counts = entry.getValue();
            for (int index = 0; index < total.length; index++) {
                total[index] += counts[index];
            }
            rows.add(Arrays.asList(entry.getKey(), String.valueOf(counts[0]),
                    String.valueOf(counts[1]), String.valueOf(counts[2])));
        }
        List<SiteStatus.Field> fields = Arrays.asList(
                SiteStatus.Field.of("可用", String.valueOf(total[0]),
                        total[0] > 0 ? SiteStatus.Level.OK : SiteStatus.Level.WARN),
                SiteStatus.Field.of("已用", String.valueOf(total[1])),
                SiteStatus.Field.of("作废", String.valueOf(total[2]),
                        total[2] > 0 ? SiteStatus.Level.WARN : SiteStatus.Level.MUTE));
        SiteStatus.Table table = rows.isEmpty() ? null
                : new SiteStatus.Table(Arrays.asList("内容类型", "可用", "已用", "作废"), rows);
        return SiteStatus.Card.of("内容库", fields, table);
    }

    private static int statusIndex(String status) {
        if ("ready".equals(status)) {
            return 0;
        }
        return "used".equals(status) ? 1 : 2;
    }

    /** 互评闭环：共享目录里三账号共用的轮次文件。 */
    private static SiteStatus.Card pipelineCard(Path sharedDir) {
        if (sharedDir == null) {
            return null;
        }
        Path file = sharedDir.resolve("siemens-pipeline.json");
        if (!Files.isRegularFile(file)) {
            return SiteStatus.Card.of("互评闭环", Collections.singletonList(
                    SiteStatus.Field.of("状态", "共享轮次文件不可读（本地运行属正常）",
                            SiteStatus.Level.MUTE)));
        }
        try {
            JSONObject data = JSONUtil.parseObj(
                    StateStore.readText(file));
            JSONArray accounts = data.getJSONArray("accounts");
            JSONArray rounds = data.getJSONArray("rounds");
            int adopted = 0;
            int commented = 0;
            if (rounds != null) {
                for (int index = 0; index < rounds.size(); index++) {
                    JSONObject round = rounds.getJSONObject(index);
                    if (round == null) {
                        continue;
                    }
                    if (round.getBool("adopted", false)) {
                        adopted++;
                    }
                    JSONArray commenters = round.getJSONArray("commentedBy");
                    if (commenters != null && !commenters.isEmpty()) {
                        commented++;
                    }
                }
            }
            List<SiteStatus.Field> fields = Arrays.asList(
                    SiteStatus.Field.of("账号数", String.valueOf(accounts == null ? 0 : accounts.size())),
                    SiteStatus.Field.of("轮次", String.valueOf(rounds == null ? 0 : rounds.size())),
                    SiteStatus.Field.of("已采纳", String.valueOf(adopted),
                            adopted > 0 ? SiteStatus.Level.OK : SiteStatus.Level.MUTE),
                    SiteStatus.Field.of("已互评", String.valueOf(commented),
                            commented > 0 ? SiteStatus.Level.OK : SiteStatus.Level.MUTE));
            return SiteStatus.Card.of("互评闭环", fields);
        } catch (Exception e) {
            return SiteStatus.Card.of("互评闭环", Collections.singletonList(
                    SiteStatus.Field.of("状态", "轮次文件解析失败", SiteStatus.Level.WARN)));
        }
    }
}
