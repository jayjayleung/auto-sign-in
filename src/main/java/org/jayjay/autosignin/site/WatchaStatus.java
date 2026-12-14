package org.jayjay.autosignin.site;

import org.jayjay.autosignin.state.StateStore;
import org.jayjay.autosignin.task.WatchaState;
import org.jayjay.autosignin.task.WatchaRestriction;
import org.jayjay.autosignin.task.WatchaWarning;
import cn.hutool.core.codec.Base64;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.state.SiteStatus;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 观猹的健康状态快照。
 * <p>
 * 集中了原本在看板里的观猹知识：会话文件、猹评台账、strikes 阈值。
 * 台账读不出来时按「已停写」处理，与任务侧的 fail-closed 行为保持一致——
 * 台账坏了就该停手，不能在页面上显示成「无违规」让人以为可以继续跑。
 */
final class WatchaStatus {

    /** 与 WatchaReviewLedger.STRIKE_LIMIT 对应：strikes 达到 2 就自动停写猹评。 */
    static final int STRIKE_LIMIT = 2;
    /** 与 WatchaReviewLedger 的停写天数对应；期满后台账会自动清零恢复。 */
    static final int PAUSE_DAYS = 7;

    private static final String SESSION_FILE = "watcha-session.json";
    private static final String LEDGER_FILE = "watcha-review-ledger.json";
    /** 与 {@link org.jayjay.autosignin.task.WatchaRestriction#FILE_NAME} 对应。 */
    private static final String RESTRICTION_FILE = "watcha-restriction.json";
    /** 与 {@link org.jayjay.autosignin.task.WatchaWarning#FILE_NAME} 对应。 */
    private static final String WARNING_FILE = "watcha-warning.json";

    private WatchaStatus() {
    }

    /**
     * 停写是否仍然有效。
     * <p>
     * 以前只看 {@code strikes >= 2}，而 strikes 只增不减，页面上会永远显示「已停写」。
     * 现在与任务侧一致：有 {@code paused_since} 时从那天起算 7 天，期满就不算停写；
     * 老台账没有这个字段时按「今天刚开始停」处理，和 {@code WatchaReviewLedger.load} 的兜底一致。
     */
    static boolean pausedNow(int strikes, String pausedSince) {
        if (strikes < STRIKE_LIMIT) {
            return false;
        }
        if (StrUtil.isBlank(pausedSince)) {
            return true;
        }
        try {
            LocalDate since = LocalDate.parse(pausedSince.trim());
            return LocalDate.now(org.jayjay.autosignin.util.Clock.SHANGHAI).isBefore(since.plusDays(PAUSE_DAYS));
        } catch (java.time.format.DateTimeParseException e) {
            // 字段写坏了就按仍在停写处理，不因为解析失败而放开。
            return true;
        }
    }

    /**
     * 停写预计结束日期（那天开始恢复）。没有 paused_since 的旧台账返回 null：
     * 无法知道停写从哪天开始，就不该编一个日期——用「今天 + 7」会每天往后漂，
     * 页面上看起来永远还有一周才恢复。任务侧会把兜底值落盘，正常跑过一次后就有真实日期了。
     */
    static String pausedUntil(int strikes, String pausedSince) {
        if (strikes < STRIKE_LIMIT || StrUtil.isBlank(pausedSince)) {
            return null;
        }
        try {
            return LocalDate.parse(pausedSince.trim()).plusDays(PAUSE_DAYS).toString();
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    static SiteStatus build(Path stateDir, SiteResult result) {
        return build(new WatchaState(stateDir, null), result);
    }

    static SiteStatus build(WatchaState state, SiteResult result) {
        Path stateDir = state.directory();
        SiteStatus.Builder builder = SiteStatus.builder("watcha")
                .title("观猹签到")
                .updatedAt(StatusFiles.now());

        // 按配置关闭时不把「无会话」「无台账」算成提示：那些是没跑过的正常结果。
        boolean disabled = result == SiteResult.SKIPPED;
        boolean warn = false;
        boolean muted = false;
        boolean warned = false;
        boolean bad = false;
        List<SiteStatus.Card> cards = new ArrayList<SiteStatus.Card>();

        // ===== 会话 =====
        Path session = stateDir == null ? null : stateDir.resolve(SESSION_FILE);
        List<SiteStatus.Field> sessionFields = new ArrayList<SiteStatus.Field>();
        if (session != null && Files.isRegularFile(session)) {
            sessionFields.add(SiteStatus.Field.of("会话", "已保存", SiteStatus.Level.OK));
            try {
                JSONObject saved = JSONUtil.parseObj(
                        StateStore.readText(session));
                Long savedAt = saved.getLong("saved_at");
                if (savedAt != null) {
                    sessionFields.add(SiteStatus.Field.of("保存于",
                            StatusFiles.time(savedAt)));
                }
                sessionFields.add(SiteStatus.Field.of("refresh 过期",
                        jwtExpiry(saved.getStr("refresh_token"))));
                sessionFields.add(SiteStatus.Field.of("access 过期",
                        jwtExpiry(saved.getStr("access_token"))));
            } catch (Exception e) {
                sessionFields.add(SiteStatus.Field.of("状态", "会话文件解析失败", SiteStatus.Level.WARN));
                warn = warn || !disabled;
            }
        } else {
            sessionFields.add(SiteStatus.Field.of("会话", "无", SiteStatus.Level.WARN));
            warn = warn || !disabled;
        }
        cards.add(SiteStatus.Card.of("会话", sessionFields));

        // ===== 猹评台账 =====
        Path ledger = state.safety(LEDGER_FILE);
        List<SiteStatus.Field> ledgerFields = new ArrayList<SiteStatus.Field>();
        if (!WatchaState.missing(ledger)) {
            try {
                JSONObject data = WatchaState.ledgerData(ledger);
                boolean pending = data.containsKey("pending");
                if (pending) {
                    bad = true;
                    builder.problem("上次猹评提交待核对，已暂停发布");
                }
                int strikes = data.getInt("strikes", 0);
                String pausedSince = data.getStr("paused_since");
                JSONArray published = data.getJSONArray("published");
                int count = published == null ? 0 : published.size();
                boolean paused = pausedNow(strikes, pausedSince);
                ledgerFields.add(SiteStatus.Field.of("已发猹评", count + " 条"));
                ledgerFields.add(SiteStatus.Field.of("strikes", String.valueOf(strikes),
                        strikes > 0 ? (paused ? SiteStatus.Level.BAD : SiteStatus.Level.WARN)
                                : SiteStatus.Level.OK));
                ledgerFields.add(SiteStatus.Field.of("状态", pending ? "待核对" : paused ? "已停写" : "正常",
                        pending || paused ? SiteStatus.Level.BAD : SiteStatus.Level.OK));
                if (paused) {
                    bad = true;
                    String until = pausedUntil(strikes, pausedSince);
                    builder.problem("猹评已停写（strikes " + strikes + "）" + (until == null
                            ? "，跑过一次签到后会算出恢复日期" : "，预计 " + until + " 恢复"));
                } else if (strikes > 0) {
                    warn = true;
                }
            } catch (Exception e) {
                // 与任务侧一致：台账坏了按停写处理，不能显示成「无违规」。
                ledgerFields.add(SiteStatus.Field.of("状态", "台账读不出来，已按停写处理",
                        SiteStatus.Level.BAD));
                bad = true;
                builder.problem("猹评台账读不出来");
            }
        } else {
            ledgerFields.add(SiteStatus.Field.of("已发猹评", "0 条"));
            ledgerFields.add(SiteStatus.Field.of("strikes", "0", SiteStatus.Level.OK));
            ledgerFields.add(SiteStatus.Field.of("状态", "正常（还没有台账）", SiteStatus.Level.OK));
        }
        cards.add(SiteStatus.Card.of("猹评台账", ledgerFields));

        // ===== 站点处罚 =====
        // 与台账分开显示：台账是我们自己的推断（可能误判），这里是站点的明确判定（带解封时间）。
        // 两者同时存在时页面上要能分清「谁在停手」，否则会以为站点已经放行而实际还在禁言中。
        Path restriction = state.safety(RESTRICTION_FILE);
        if (!WatchaState.missing(restriction)) {
            List<SiteStatus.Field> muteFields = new ArrayList<SiteStatus.Field>();
            try {
                WatchaRestriction record = WatchaRestriction.read(restriction.toFile());
                if (record.unreadable()) {
                    throw new IllegalArgumentException("停写记录不可读");
                }
                String reason = record.reason();
                String untilText = record.until() == null ? "" : StatusFiles.time(record.until().toEpochMilli());
                boolean active = record.active(Instant.now());
                muted = active;
                muteFields.add(SiteStatus.Field.of("状态", active ? "禁言中" : "已结束",
                        active ? SiteStatus.Level.WARN : SiteStatus.Level.OK));
                muteFields.add(SiteStatus.Field.of("种类", "限期禁言"));
                muteFields.add(SiteStatus.Field.of("记录于", StatusFiles.time(record.since().toEpochMilli())));
                muteFields.add(SiteStatus.Field.of("解封时间",
                        StrUtil.isBlank(untilText) ? "站点未给出（24 小时后重试）" : untilText));
                if (StrUtil.isNotBlank(reason)) {
                    muteFields.add(SiteStatus.Field.of("站点原文", reason));
                }
                if (active) {
                    // 签到还能过，只是猹评被停，是「提示」不是「故障」：页面上不该红成一片。
                    warn = true;
                    builder.problem("猹评被站点禁言" + (StrUtil.isBlank(untilText)
                            ? "" : "至 " + untilText));
                }
            } catch (Exception e) {
                // 读不出来按仍在禁言处理，与任务侧的 fail-closed 一致。
                muteFields.add(SiteStatus.Field.of("状态", "处罚记录读不出来，已按禁言处理",
                        SiteStatus.Level.BAD));
                bad = true;
                builder.problem("处罚记录读不出来");
            }
            cards.add(SiteStatus.Card.of("站点处罚", muteFields));
        }

        // ===== 站点警告 =====
        // 既不是「已封禁」也不是「我们的推断」：站点已判定内容违规并折叠，给了一个整改窗口。
        // 期间写操作全停，所以必须在页面上和「正常」区分开，否则看到正常就会以为可以继续发。
        Path warning = state.safety(WARNING_FILE);
        if (!WatchaState.missing(warning)) {
            List<SiteStatus.Field> warnFields = new ArrayList<SiteStatus.Field>();
            try {
                WatchaWarning record = WatchaWarning.read(warning.toFile());
                if (record.unreadable()) {
                    throw new IllegalArgumentException("停写记录不可读");
                }
                String reason = record.reason();
                String untilText = record.until() == null ? "" : StatusFiles.time(record.until().toEpochMilli());
                boolean active = record.active(Instant.now());
                warned = active;
                warnFields.add(SiteStatus.Field.of("状态", active ? "停写中" : "已结束",
                        active ? SiteStatus.Level.WARN : SiteStatus.Level.OK));
                warnFields.add(SiteStatus.Field.of("种类", "内容被判 AI 生成"));
                warnFields.add(SiteStatus.Field.of("警告时间", StatusFiles.time(record.since().toEpochMilli())));
                warnFields.add(SiteStatus.Field.of("停写至", StrUtil.isBlank(untilText) ? "—" : untilText));
                if (StrUtil.isNotBlank(reason)) {
                    warnFields.add(SiteStatus.Field.of("站点原文", reason));
                }
                if (active) {
                    warn = true;
                    builder.problem("猹评因站点警告停写"
                            + (StrUtil.isBlank(untilText) ? "" : "至 " + untilText)
                            + "（再犯将封 7 天）");
                }
            } catch (Exception e) {
                // 读不出来按仍在停写处理，与任务侧一致。
                warnFields.add(SiteStatus.Field.of("状态", "警告记录读不出来，已按停写处理",
                        SiteStatus.Level.BAD));
                bad = true;
                builder.problem("警告记录读不出来");
            }
            cards.add(SiteStatus.Card.of("站点警告", warnFields));
        }

        // ===== 总体判定 =====
        // 三种「有事」要分开说，否则看板会自相矛盾：
        //   FAILED   —— 签到本身没成，说「本次签到失败」；
        //   PARTIAL  —— 签到成了、后续动作真失败，说「签到成功，但某项没做完」；
        //   RESTRICTED —— 站点明确挡住（禁言/警告），卡片里已有具体描述。
        if (result == SiteResult.FAILED) {
            bad = true;
            builder.problem("本次签到失败");
        } else if (result == SiteResult.PARTIAL) {
            bad = true;
            builder.problem("签到成功，但有一项没做完");
        }
        if (result == SiteResult.RESTRICTED && !warn && !bad) {
            // 站点处罚卡已经给了更具体的问题描述时不再重复；否则至少标成有提示。
            builder.problem("本次有一项动作被站点限制");
            warn = true;
        }
        for (SiteStatus.Card card : cards) {
            builder.card(card);
        }
        // 按配置关闭是主动选择，显示为「未知」级提示，不算问题也不算正常。
        SiteStatus.Level overall = bad ? SiteStatus.Level.BAD : warn ? SiteStatus.Level.WARN
                : disabled ? SiteStatus.Level.MUTE : SiteStatus.Level.OK;
        return builder.level(overall)
                .applied(!disabled)
                .headline(disabled ? "已按配置关闭"
                        : result == SiteResult.PARTIAL ? "部分未完成"
                        : bad ? "需要处理"
                        : muted ? "站点禁言中"
                        : warned ? "站点警告停写中"
                        : warn ? "有提示" : "正常")
                .build();
    }

    /**
     * 只读 JWT 的 exp 声明，用来算会话还能用多久。本地解码，不发请求也不校验签名。
     * 解析失败返回「—」，不返回空串以免页面上出现空白单元格。
     */
    static String jwtExpiry(String token) {
        if (StrUtil.isBlank(token)) {
            return "—";
        }
        String[] segments = token.trim().split("\\.");
        if (segments.length < 2) {
            return "—";
        }
        try {
            JSONObject json = JSONUtil.parseObj(Base64.decodeStr(segments[1], StandardCharsets.UTF_8));
            Long exp = json.getLong("exp");
            return exp == null ? "—" : StatusFiles.time(exp * 1000L);
        } catch (Exception e) {
            return "—";
        }
    }
}
