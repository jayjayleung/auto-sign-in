package org.jayjay.autosignin.task;

import org.jayjay.autosignin.util.Clock;
import org.jayjay.autosignin.config.Options;
import cn.hutool.core.util.StrUtil;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.jayjay.autosignin.entity.MessageBlock;
import org.jayjay.autosignin.entity.NotificationSection;
import org.jayjay.autosignin.state.StateStore;
import org.jayjay.autosignin.util.TextUtil;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * 观猹任务中心：签到、任务领奖、猹评、讨论帖。
 * <p>
 * 站点的写操作有多条独立链路，安全阀各不相同：
 * 猹评有台账与 strikes 计数、被折叠就自动停手；发帖要求正文过校验；回评按概率偶发。
 * 这些都留在本类，是因为它们共享同一套「今天做过什么」的判断。
 * <p>
 * 这个类有 80 多个方法，按职责分段（行号会漂移，用编辑器搜索分区标题）：
 * <pre>
 *   会话          建立会话：浏览器模式或纯 HTTP
 *   签到主流程    run / doRun：登录 → 签到 → 任务 → 上报
 *   签到与上报    performCheckIn / reportGuazi
 *   任务与领奖    拉取进度、逐个领取、瓜子统计
 *   猹评          挑产品 → 采集事实 → 成稿 → 配图 → 提交记账
 *   回评与帖子    偶发回评、讨论帖、去重
 *   节奏与配置    随机延后、开关解析、节奏模型
 *   台账核对      reconcileLedger：确认已发的猹评还在不在
 *   会话复用与刷新  复用旧 token、必要时刷新
 *   请求与鉴权    授权头、响应解析、统一关闭
 *   工具          类型容错、文本清洗
 * </pre>
 * 文档构造已外移到 {@link WatchaDocuments}，这里只留编排与状态。
 */
public class WatchaCheckInTask extends CheckInTask {

    private static final String DEFAULT_BASE_URL = "https://watcha.cn";
    private static final String USERNAME_KEY = "WATCHA_USERNAME";
    private static final String PASSWORD_KEY = "WATCHA_PASSWORD";
    /** 状态目录覆盖键。默认跟 StateStore 走，单元测试靠它指向临时目录。 */
    static final String STATE_DIR_KEY = "WATCHA_STATE_DIR";
    private static final String POST_KEY = "WATCHA_PUBLISH_POST";
    private static final String LEGACY_PUBLISH_KEY = "WATCHA_PUBLISH";
    /**
     * 猹评开关。打开后由程序自己挑推荐产品、采集一次官网页面、按分布抽出来的形状成稿并提交。
     * 注意站点规范禁止通篇 AI 生成，这里做的是「真打开一次 + 形状随机化」，风险自负。
     */
    private static final String PUBLISH_REVIEW_KEY = "WATCHA_PUBLISH_REVIEW";
    /** 整周几乎不写的概率（真人会空档，不是每天掷硬币）。旧键 WATCHA_REVIEW_SKIP_RATE 仍兼容。 */
    private static final String QUIET_WEEK_KEY = "WATCHA_REVIEW_QUIET_WEEK_RATE";
    private static final String REVIEW_SKIP_KEY = "WATCHA_REVIEW_SKIP_RATE";
    /** 提交前随机等待的最大分钟数，抹掉每天同一分钟发帖的痕迹。 */
    private static final String REVIEW_DELAY_KEY = "WATCHA_REVIEW_DELAY_MINUTES";
    /** 试运行：走完整个流程但不提交，只把成稿打进日志，方便先看两周文风对不对。 */
    private static final String REVIEW_DRY_RUN_KEY = "WATCHA_REVIEW_DRY_RUN";
    /** 偶发回评：给别人的猹评接一句话，默认跟着自动猹评一起开。 */
    private static final String REPLY_KEY = "WATCHA_REPLY_REVIEW";
    /** 当天回评的概率。 */
    private static final String REPLY_RATE_KEY = "WATCHA_REPLY_RATE";
    /** 任务开跑时的随机延迟上限（分钟），让每天的签到时间不再固定在同一分钟。 */
    private static final String JITTER_KEY = "WATCHA_JITTER_MINUTES";
    /** 用真浏览器登录并提交。TLS 指纹、会话 cookie、页面埋点三样只有浏览器能给。 */
    private static final String BROWSER_KEY = "WATCHA_BROWSER";
    /** 配图用试用截图，而不是产品封面。需要浏览器模式。 */
    private static final String SHOT_KEY = "WATCHA_REVIEW_SHOT";
    /** 临时图床地址，默认 tmpfiles.org。 */
    private static final String SHOT_HOST_KEY = "WATCHA_SHOT_HOST";
    /** 不写当日推荐产品、改从一个普通产品里挑的概率。 */
    private static final String OFF_QUEST_KEY = "WATCHA_REVIEW_OFF_QUEST_RATE";
    /** 账号人格：short / medium / long。真人风格差异极大，固定一种才像人。 */
    private static final String PERSONA_KEY = "WATCHA_REVIEW_PERSONA";
    /** 强制今天写一条，忽略节奏模型的判断。调试和集成测试用。 */
    private static final String FORCE_KEY = "WATCHA_REVIEW_FORCE";
    /** 回评前的随机等待上限（分钟）。 */
    private static final String REPLY_DELAY_KEY = "WATCHA_REPLY_DELAY_MINUTES";
    /**
     * 帖子「本周不写」的概率。周任务允许 3 篇，但真人是挑几天写、而不是周一开工就三天发满。
     * 静默周排 0-1 篇，活跃周排 2-3 篇，且摊在周内任意几天而不是总在最前面。
     */
    private static final String POST_QUIET_WEEK_KEY = "WATCHA_POST_QUIET_WEEK_RATE";
    /** 帖子复评冷却窗口：同一个产品这么多天内不再发第二篇。 */
    private static final String POST_REPEAT_DAYS_KEY = "WATCHA_POST_REPEAT_DAYS";
    /** 忽略帖子节奏强制写一篇，调试和集成测试用。 */
    private static final String POST_FORCE_KEY = "WATCHA_POST_FORCE";
    /** 猹评开关。站点规范禁止猹评通篇 AI 生成，所以这里只做「列推荐清单」的提醒，不自动提交。 */
    private static final String AUTO_REVIEW_KEY = "WATCHA_AUTO_REVIEW";
    /** 旧键，等价于 WATCHA_AUTO_REVIEW。 */
    private static final String LEGACY_REVIEW_KEY = "WATCHA_REVIEW_REMINDER";
    private static final String GUAZI_NAME = "瓜子";
    private static final String[] QUEST_CODES = {
            "daily.product_review", "weekly.review", "weekly.posting",
            "growth.newbie.v2",
            "milestone.review", "milestone.posting", "milestone.product_star",
            "milestone.user_subscribe", "milestone.like", "milestone.emoji_master"
    };
    /** 有子任务的进度，奖励按子任务单独领取。 */
    private static final String[] CLAIM_CODES = {
            "weekly.review", "weekly.posting",
            "growth.newbie.v2",
            "milestone.review", "milestone.posting", "milestone.product_star",
            "milestone.user_subscribe", "milestone.like", "milestone.emoji_master"
    };
    private static final int WEEKLY_TIERS = 3;
    private static final int REQUEST_TIMEOUT = 30000;

    private final Map<String, String> environment;
    private final WatchaPause pause;
    private final WatchaAiCopywriter copywriter;
    /** 浏览器模式下复用同一个页面，登录、浏览、提交都在里面完成。 */
    private WatchaBrowserTransport browserTransport;
    /** HTTP 登录拿到的 refresh_token。 */
    private String httpRefreshToken = "";
    /**
     * 本轮正在用的 access_token。
     * <p>
     * 站点给的 access_token 只有 15 分钟（实测 iat→exp 恰好 900 秒），而猹评/回评的随机延迟
     * 最长 25 分钟，签到→提交之间还夹着 AI 生成和页面采集。令牌到期后提交就是 401
     * 「用户未登录或令牌无效」——2026-12-12 就是这么失败的一条。
     * <p>
     * 所以请求发出前统一过一道 {@link #freshenIfNeeded}：快过期就用 refresh_token 换新的
     * （refresh_token 30 天、且换令牌不会轮换它），调用方不必知道这件事。
     */
    private String activeToken = "";
    /** 本轮可用的 refresh_token：先从会话文件读出来，HTTP 登录后再覆盖成最新的。 */
    private String cachedRefreshToken = "";
    /**
     * 提前多少秒就把 access_token 换掉。
     * <p>
     * 取 2 分钟：够覆盖一次请求的网络与重试耗时（单请求超时 30 秒），
     * 又不至于在令牌还很新的时候白白多换一次。
     */
    static final long TOKEN_REFRESH_MARGIN_SECONDS = 120L;
    /**
     * 两次换令牌的最小间隔（秒）。
     * <p>
     * 防的是「站点签发的令牌寿命比余量还短」这种极端情况：那时每个请求都满足「快过期」，
     * 不限流就会变成一个请求换一次令牌。真实令牌 15 分钟，正常永远碰不到这个限制。
     */
    static final long REFRESH_MIN_INTERVAL_SECONDS = 30L;
    /** 上次换令牌的时刻（秒）；0 表示本轮还没换过。 */
    private long lastRefreshAtSeconds = 0L;
    /** 所有落地状态都放在这个目录下，测试可以指到临时目录。 */
    private final File stateDir;
    private final File sessionFile;
    /** 猹评台账：发过什么、还在不在。用来在被折叠时自动停手。 */
    private final WatchaReviewLedger ledger;
    private static final String LEDGER_FILE = "watcha-review-ledger.json";
    /**
     * 站点处罚记录：监猹委给的限期禁言。
     * 与台账严格分开——那是我们自己的推断（可能误判），这是站点给的明确判定（带解封时间），
     * 恢复机制也相反（到期自动解除，不用清零）。
     */
    private final WatchaRestriction restriction;
    private final File restrictionFile;
    /**
     * 站点警告：审核判定「疑似 AI 生成」并折叠，再犯封 7 天。
     * 和处罚的区别是「还没封，只是给了整改窗口」；和台账的区别是「站点已经判了，不是我们推断」。
     */
    private final WatchaWarning warning;
    private final File warningFile;
    private final String baseUrl;
    private final String loginUrl;
    private final String userUrl;
    private final String todayUrl;
    private final String checkInUrl;
    private final String balancesUrl;
    private final String questsUrl;

    public WatchaCheckInTask() {
        this(Options.fromEnvironment().asMap(), DEFAULT_BASE_URL, WatchaPause.human());
    }

    WatchaCheckInTask(Map<String, String> environment, String baseUrl) {
        this(environment, baseUrl, WatchaPause.NONE);
    }

    WatchaCheckInTask(Map<String, String> environment, String baseUrl, WatchaPause pause) {
        this.environment = environment;
        this.pause = pause == null ? WatchaPause.NONE : pause;
        WatchaState state = new WatchaState(StateStore.defaults().root(), environment);
        this.stateDir = state.directory().toFile();
        this.sessionFile = new File(stateDir, "watcha-session.json");
        this.ledger = WatchaReviewLedger.load(state.safety(LEDGER_FILE).toFile(), new File(stateDir, LEDGER_FILE));
        this.restrictionFile = new File(stateDir, WatchaRestriction.FILE_NAME);
        this.restriction = WatchaRestriction.read(state.safety(WatchaRestriction.FILE_NAME).toFile());
        this.warningFile = new File(stateDir, WatchaWarning.FILE_NAME);
        this.warning = WatchaWarning.read(state.safety(WatchaWarning.FILE_NAME).toFile());
        this.copywriter = new WatchaAiCopywriter(environment);
        String normalizedBaseUrl = trimTrailingSlash(baseUrl);
        this.baseUrl = normalizedBaseUrl;
        this.loginUrl = normalizedBaseUrl + "/api/v2/auth/signin";
        this.userUrl = normalizedBaseUrl + "/api/v2/users/me";
        this.todayUrl = normalizedBaseUrl + "/api/v2/checkins/today";
        this.checkInUrl = normalizedBaseUrl + "/api/v2/checkins";
        this.balancesUrl = normalizedBaseUrl + "/api/v2/promotions/balances";
        this.questsUrl = normalizedBaseUrl + "/api/v2/quests/progresses/batch-by-codes";
    }

    @Override
    public NotificationSection buildNotificationSection() {
        return new NotificationSection("观猹签到", messageBlocks);
    }

    // ==================== 会话 ====================

    /**
     * 建立会话。开了 WATCHA_BROWSER 就用真浏览器登录，后续写操作也在浏览器里发；
     * 否则还是走原来的纯 HTTP 通道。
     */
    private String openSession(String username, String password) throws Exception {
        boolean browser = optionEnabled(BROWSER_KEY, new MessageBlock());
        WatchaSession session = WatchaSession.load(sessionFile);
        rememberRefreshToken(session.refreshToken());
        String reused = reuseSession(session, browser);
        if (StrUtil.isNotBlank(reused)) {
            activeToken = reused;
            return reused;
        }
        if (!browser) {
            String token = login(username, password);
            activeToken = token;
            WatchaSession.of(token, httpRefreshToken).save(sessionFile);
            return token;
        }
        System.out.println("[观猹] 使用浏览器模式登录");
        try {
            browserTransport = WatchaBrowserTransport.open(baseUrl, browserProfile());
            String token = browserTransport.login(username, password);
            String refresh = browserTransport.refreshTokenFromLogin();
            rememberRefreshToken(refresh);
            WatchaSession.of(token, refresh).save(sessionFile);
            activeToken = token;
            // 自检：用同一个浏览器上下文读一次自己的资料。读不到就说明 cookie 或 TLS 这条路没通
            WatchaBrowserTransport.Result probe = browserTransport.get("/api/v2/users/me", token);
            if (!probe.ok()) {
                throw new IllegalStateException("自检失败 " + probe.describe());
            }
            System.out.println("[观猹] 浏览器通道自检：" + (probe.apiData() == null ? "通过"
                    : "通过（" + probe.apiData().getStr("nickname") + "）"));
            return token;
        } catch (Exception e) {
            // 浏览器起不来（没装依赖、下载失败、自检不过）不能把整个签到一起拖死，退回原来的 HTTP 通道
            System.out.println("[观猹] 浏览器通道不可用，回退 HTTP：" + safeMessage(e.getMessage()));
            if (browserTransport != null) {
                browserTransport.close();
                browserTransport = null;
            }
        }
        String token = login(username, password);
        adoptToken(token, httpRefreshToken);
        return token;
    }

    // ==================== 签到主流程 ====================

    @Override
    public CheckInTask run() {
        try {
            return doRun();
        } finally {
            if (browserTransport != null) {
                browserTransport.close();
                browserTransport = null;
            }
        }
    }

    private CheckInTask doRun() {
        String username = environment == null ? null : environment.get(USERNAME_KEY);
        String password = environment == null ? null : environment.get(PASSWORD_KEY);
        if (StrUtil.isBlank(username) && StrUtil.isBlank(password)) {
            System.out.println("[观猹] 账号未配置，跳过签到");
            enabled = false;
            markSkipped();
            return this;
        }
        if (StrUtil.isBlank(username) || StrUtil.isBlank(password)) {
            System.out.println("[观猹] 用户名或密码配置不完整，跳过签到");
            addMessage(new MessageBlock()
                    .addLine("签到结果：已跳过")
                    .addLine("原因：用户名或密码配置不完整"));
            markSkipped();
            return this;
        }

        System.out.println("[观猹] 签到任务开始");
        awaitStartJitter();
        String token;
        try {
            token = openSession(username, password);
        } catch (Exception e) {
            String error = safeMessage(e.getMessage());
            System.err.println("[观猹] 签到失败：" + error);
            addMessage(new MessageBlock()
                    .addLine("签到结果：签到失败")
                    .addLine("原因：", error));
            markFailed();
            System.out.println("[观猹] 签到任务结束");
            return this;
        }
        // 签到前的余额作为基准，任务全部结束后再读一次，差值就是本次签到和领奖的总收入
        Integer guaziBefore = loadGuazi(token);
        int checkInSlot = messageBlocks.size();
        CheckInReport checkIn = null;
        try {
            checkIn = performCheckIn(token, loadDisplayName(token));
        } catch (Exception e) {
            String error = safeMessage(e.getMessage());
            System.err.println("[观猹] 签到失败：" + error);
            addMessage(new MessageBlock()
                    .addLine("签到结果：签到失败")
                    .addLine("原因：", error));
            markFailed();
            // 无法确认签到或登录状态，避免接取任务和提交内容。
            return this;
        }
        completeQuests(token);
        reportGuazi(token, checkIn, checkInSlot, guaziBefore);
        System.out.println("[观猹] 签到任务结束");
        return this;
    }

    // ==================== 签到与上报 ====================

    private CheckInReport performCheckIn(String token, String displayName) {
        JSONObject today = requestData(authorized(HttpRequest.get(todayUrl), token).execute(), "查询今日签到");
        String signState = StrUtil.trimToEmpty(today.getStr("checked_in"));
        if (!"true".equalsIgnoreCase(signState) && !"false".equalsIgnoreCase(signState)
                && !"0".equals(signState) && !"1".equals(signState)) {
            throw new IllegalStateException("查询今日签到失败：缺少有效签到状态");
        }
        boolean checkedIn = "1".equals(signState) || Boolean.parseBoolean(signState);
        int streak = numberValue(today, "streak_days");
        if (checkedIn) {
            System.out.println("[观猹] 今日已签到");
            return new CheckInReport(displayName, streak, "今日已签到", null);
        }

        System.out.println("[观猹] 开始签到");
        JSONObject checkInData;
        try {
            checkInData = requestData(authorized(HttpRequest.post(checkInUrl), token)
                    .body("{}")
                    .execute(), "签到");
        } catch (IllegalStateException e) {
            if (safeMessage(e.getMessage()).contains("已签到")) {
                System.out.println("[观猹] 今日已签到");
                return new CheckInReport(displayName, streak, "今日已签到", null);
            }
            throw e;
        }
        if (checkInData.containsKey("streak_days")) {
            streak = numberValue(checkInData, "streak_days");
        }
        Integer reward = checkInData.containsKey("reward_count")
                ? numberValue(checkInData, "reward_count") : null;
        System.out.println("[观猹] 签到结果：签到成功");
        return new CheckInReport(displayName, streak, "签到成功", reward);
    }

    /**
     * 任务全部结束后读取瓜子余额：签到信息插回原来的位置，本次获得瓜子写在最后一行。
     */
    private void reportGuazi(String token, CheckInReport checkIn, int checkInSlot, Integer guaziBefore) {
        Integer guaziAfter = loadGuazi(token);
        if (checkIn != null) {
            MessageBlock message = new MessageBlock();
            if (StrUtil.isNotBlank(checkIn.displayName)) {
                message.addLine("用户名：", sanitize(checkIn.displayName));
            }
            if (guaziAfter != null) {
                message.addLine("瓜子：", String.valueOf(guaziAfter));
            } else if (guaziBefore != null) {
                message.addLine("瓜子：", String.valueOf(guaziBefore), "（签到前，任务后读取失败）");
            }
            message.addLine("连续签到：", String.valueOf(checkIn.streak), " 天");
            message.addLine("签到结果：", checkIn.result, rewardSuffix(checkIn.reward));
            messageBlocks.add(Math.min(checkInSlot, messageBlocks.size()), message);
        }
        int checkInReward = checkIn == null || checkIn.reward == null ? 0 : checkIn.reward;
        Integer total = guaziIncrease(guaziBefore, guaziAfter, checkInReward);
        if (total != null && !messageBlocks.isEmpty()) {
            System.out.println("[观猹] 本次获得瓜子：" + total);
            messageBlocks.get(messageBlocks.size() - 1).addLine("本次获得瓜子：", String.valueOf(total));
        }
    }

    /**
     * 本次获得的瓜子总数。只有签到奖励时签到结果里已经写了，不再重复显示，返回 null。
     */
    static Integer guaziIncrease(Integer before, Integer after, int checkInReward) {
        if (before == null || after == null) {
            return null;
        }
        int increase = after - before;
        return increase > 0 && increase != checkInReward ? increase : null;
    }

    static String rewardSuffix(Integer reward) {
        return reward != null && reward > 0 ? "，获得 " + reward + " 瓜子" : "";
    }

    /**
     * 任务中心：三个开关各自控制一条链路。
     * <p>
     * {@code WATCHA_AUTO_REVIEW} 只在通知里列出当日推荐产品和体验入口，由本人体验后手写猹评——
     * 站点规范禁止通篇 AI 生成，自动提交有折叠和封号风险，所以这条链路不自动发布。
     * {@code WATCHA_PUBLISH_POST} 控制讨论帖，{@code WATCHA_PUBLISH_REVIEW} 控制自动猹评（含偶发回评）。
     * <p>
     * <b>三个写操作共用同一套账号级封禁，不存在「关掉猹评只开帖子就安全」这种规避。</b>
     * 2026-12-05 实测：账号被监猹委限期禁言后，发猹评、回评、发帖三个接口在参数校验之前
     * 就一律返回「你已被监猹委封禁，解封时间 …」，逐字相同；而签到与领奖照常。
     * 所以封禁期必须三者一起停（见 {@code completeQuests} 的 {@code stopped}），
     * 单独关掉一个开关只是少踩一次门，不会让另一个变得可用。
     * <p>
     * 旧键 {@code WATCHA_PUBLISH} 作为讨论帖开关的后备值，{@code WATCHA_REVIEW_REMINDER} 作为猹评提醒的后备值。
     */
    // ==================== 任务与领奖 ====================

    private void completeQuests(String token) {
        QuestRun run = new QuestRun();
        boolean reconciled;
        try {
            reconciled = reconcileLedger(token, run);
        } catch (IllegalStateException e) {
            markPartial();
            addMessage(run.block.addLine("台账异常，暂停发布：", safeMessage(e.getMessage())));
            return;
        }
        String postKey = StrUtil.isBlank(environment.get(POST_KEY)) ? LEGACY_PUBLISH_KEY : POST_KEY;
        boolean publishPost = optionEnabled(postKey, run.block);
        boolean publishReview = optionEnabled(PUBLISH_REVIEW_KEY, run.block);
        if (ledger.unreadable() || ledger.pendingProduct() > 0) {
            markPartial();
            run.block.addLine(ledger.unreadable() ? "猹评台账读取失败，暂停发布" : "上次提交结果待核对，暂停发布");
            publishPost = false;
            publishReview = false;
        }
        // 提醒默认开启：只读任务进度、不调 AI、不产生站内内容，是本人手写猹评的唯一入口。
        // 旧键显式配置过就以旧键为准，否则看新键（未配置时取默认值 true）。自动发布打开后不再需要提醒。
        boolean remindReview = !publishReview && (legacyConfigured(LEGACY_REVIEW_KEY)
                ? optionEnabled(LEGACY_REVIEW_KEY, run.block)
                : optionEnabled(AUTO_REVIEW_KEY, run.block, true));
        if (publishPost && !copywriter.isReady()) {
            markPartial();
            String reason = copywriter.isPartial() ? "文案接口配置不完整" : "文案接口未配置";
            run.block.addLine("本周帖子：已跳过").addLine("原因：", reason);
            publishPost = false;
        }
        if (publishReview && !copywriter.isReady()) {
            markPartial();
            String reason = copywriter.isPartial() ? "文案接口配置不完整" : "文案接口未配置";
            run.block.addLine("今日猹评：已跳过").addLine("原因：", reason);
            publishReview = false;
        }
        if (!publishPost && !remindReview && !publishReview) {
            addMessage(run.block);
            return;
        }

        try {
            // 先读警告再拉任务：警告是站点提前给的，读到就不该再往下走任何写操作。
            // 排在 fetchQuests 之前，是为了让任务接口偶发失败时也能发现警告。
            boolean warningChecked = checkSiteWarning(token, run);
            JSONObject items = fetchQuests(token);
            // 判定顺序：站点处罚 → 站点警告 → 台账熔断 → 节奏模型。
            // 处罚和警告都是站点已经明确判了，只是前者已经封了、后者还在给整改窗口。
            // 站点处罚优先于一切写操作：禁言期内提交只会被拒，白花 AI 调用和随机延迟，
            // 反复撞门还可能被当成屡次违规加重处罚。签到与领奖不受影响，照常跑。
            boolean muted = restriction.active(Instant.now());
            boolean warned = !muted && warning.active(Instant.now());
            if (muted) {
                // 签到本身成功了，只是猹评被停：标成 RESTRICTED（看板黄色），不是失败。
                markRestricted();
                addMuteMessage(run.block);
            } else if (warned) {
                markRestricted();
                addWarningMessage(run.block);
            }
            boolean stopped = muted || warned;
            if (!stopped && publishReview && ledger.paused(LocalDate.now(Clock.SHANGHAI))) {
                reportLedgerPause(run);
                publishReview = false;
            }
            if (!stopped && (publishPost || publishReview) && (!warningChecked || !reconciled)) {
                markPartial();
                run.block.addLine("暂停发布：", !warningChecked ? "无法核实站内警告" : "未能核实已发猹评");
                publishPost = false;
                publishReview = false;
            } else if (!stopped && (publishPost || publishReview) && receiveIfNeeded(items, token)) {
                // 接任务必须排在任何「今天写不写」的判断之前：任务还没接取时站点不给 product_ids，
                // 拿空推荐位去判「评没评过」会把「今天还没发推荐」误判成「推荐产品都已评过」。
                items = fetchQuests(token);
            }

            if ((publishPost || publishReview) && !stopped && remainingMillis() < 120_000L) {
                run.block.addLine("剩余时间不足，跳过本轮可选发布");
                markPartial();
                publishPost = false;
                publishReview = false;
            }
            if (publishReview && !stopped) {
                publishReview(items, token, run);
            }
            if (publishReview && !stopped && remainingMillis() >= 120_000L && optionEnabled(REPLY_KEY, run.block, true)) {
                replyToOthers(token, run);
            }
            if (remindReview && !stopped) {
                // 停写期提醒「体验后去写猹评」没有意义，写了也提交不了。
                remindReview(items, token, run);
            }
            if (publishPost && !stopped && remainingMillis() >= 120_000L) {
                publishPosts(items, token, run);
            }
            // 猹评也会让每日任务变成可领取，所以只要今天写过东西就去收一次奖励，
            // 不再要求必须同时开了发帖（以前只开猹评时奖励会一直挂着没人领）
            if ((publishPost || publishReview) && !stopped) {
                claimWithRetry(token, run);
            } else if (stopped) {
                // 停写期没有新进度，但历史可领的奖励仍该收掉，不该因为停写而漏掉。
                claimQuietly(token, run);
            }
        } catch (Exception e) {
            String error = safeMessage(e.getMessage());
            if (WatchaRestriction.isMuteMessage(error)) {
                // 站点明确说停手：记进处罚记录（到期自然失效），不当成签到失败。
                try {
                    recordRestriction(error);
                } catch (IllegalStateException saveError) {
                    markPartial();
                    run.block.addLine("禁言记录保存失败，请先暂停自动发布并检查状态目录");
                    System.err.println("[观猹] 禁言记录保存失败");
                }
                markRestricted();
                addMuteMessage(run.block);
                System.err.println("[观猹] 站点禁言：" + error);
                claimQuietly(token, run);
            } else {
                // 以前这里只打一行日志、不改状态，于是推送写「未完成」、看板显示「正常」、
                // 异常数还是 0，三个地方各说各话。
                // 现在标 PARTIAL 而不是 FAILED：走到这里时签到已经成功了（签到失败会在上面
                // 先标 FAILED，这里不会降级），说「本次签到失败」是错的——2026-12-12 就是这样
                // 出现了「签到成功，获得 7 瓜子」和「本次签到失败」并存的矛盾快照。
                markPartial();
                System.err.println("[观猹] 任务失败：" + error);
                run.block.addLine("任务结果：未完成");
                run.block.addLine("原因：", error);
            }
        }
        addMessage(run.block);
    }

    /**
     * 把「已被监猹委禁言」写进通知。
     * <p>
     * 和台账熔断（「已自动停写」）分开说：那条是我们自己的推断，这条是站点给的处罚，
     * 有明确解封时间、到期自己失效，不需要人工处理。
     * <p>
     * 首日说全（原因、解封时间、停写范围），之后每天只留一行带倒计时：
     * 解封时间是固定的，第二天起再把同样三行贴一遍只是噪音，而连续几天收到
     * 一模一样的推送反而会让人略过真正变化的部分。
     */
    private void addMuteMessage(MessageBlock block) {
        Instant now = Instant.now();
        String until = restriction.untilText();
        if (restriction.unreadable()) {
            block.addLine("今日猹评：已停写（解封时间未知）");
            block.addLine("原因：", "站点处罚记录读取失败，按仍在禁言处理");
            block.addLine("建议：", "核实该账号的禁言状态，恢复对应的 watcha-restriction.json");
            addStopScope(block);
            return;
        }
        if (StrUtil.isBlank(until)) {
            // 站点没给期限时只能按兜底窗口重试，原文是唯一线索。
            block.addLine("今日猹评：已被监猹委禁言（站点处罚，非故障）");
            block.addLine("停写至：", "24 小时后重试（站点未给解封时间）");
            if (StrUtil.isNotBlank(restriction.reason())) {
                block.addLine("站点原文：", restriction.reason());
            }
            addStopScope(block);
            return;
        }
        if (restriction.recordedToday(now)) {
            block.addLine("今日猹评：已被监猹委禁言（站点处罚，非故障）");
            block.addLine("停写至：", until, "（站点给的解封时间，到期自动恢复）");
            addStopScope(block);
            return;
        }
        // 后续每天一行，带倒计时，能一眼看出是在等解封而不是又出了新问题。
        int days = restriction.remainingDays(now);
        String countdown = days <= 1 ? "不到 1 天" : days + " 天";
        block.addLine("今日猹评：禁言中（还剩" + countdown + "，" + until + " 解封）");
    }

    /**
     * 停写期的范围说明。
     * <p>
     * 不写「签到与领奖照常」——那读起来像一句保证，领奖真的失败时就和后面如实上报的
     * 「领取奖励：未完成」自相矛盾。这里只陈述范围，「不受影响」是说不受这笔处罚限制，
     * 结果由 {@link #claimQuietly} 单独报。
     */
    private void addStopScope(MessageBlock block) {
        block.addLine("范围：", "猹评、回评、帖子；签到与领奖不受影响");
    }

    /** 记录站点处罚并落盘；同一段文案不会重复记。 */
    private void recordRestriction(String message) {
        if (restriction.record(message, Instant.now())) {
            restriction.save(restrictionFile);
            System.out.println("[观猹] 已记录站点禁言，解封时间："
                    + StrUtil.blankToDefault(restriction.untilText(), "未给出"));
        }
    }

    /**
     * 读一次站内通知，把「疑似 AI 生成、已被折叠、再犯封 7 天」记进警告记录。
     * <p>
     * 无法核实警告时保留签到结果，暂停本轮自动发布。
     * <p>
     * 站点在通知里提前给过警告（2026-12-03 21:13），而程序此前从不读通知，
     * 第二天照常提交、第三天被禁言。读一次的成本是一个 GET。
     */
    private boolean checkSiteWarning(String token, QuestRun run) {
        JSONArray items;
        try {
            JSONObject data = requestData(authorized(HttpRequest.get(
                    baseUrl + "/api/v2/notifications?limit=50"), token, "/notifications")
                    .execute(), "读取站内通知");
            if (!(data.get("items") instanceof JSONArray notifications)) {
                return false;
            }
            items = notifications;
        } catch (Exception e) {
            System.out.println("[观猹] 读取站内通知失败（不影响签到）：" + safeMessage(e.getMessage()));
            return false;
        }
        JSONObject latest = WatchaWarning.latestWarning(items);
        if (latest == null) {
            return true;
        }
        JSONObject data = latest.getJSONObject("data");
        String content = data == null ? "" : StrUtil.nullToEmpty(data.getStr("content"));
        String noticeId = String.valueOf(latest.get("id"));
        if (!warning.record(noticeId, latest.getStr("create_at"), content)) {
            return true;
        }
        warning.save(warningFile);
        System.out.println("[观猹] 收到站内警告，停写至 " + warning.untilText() + "："
                + StrUtil.maxLength(content, 80));
        run.block.addLine("站点警告：", "内容被判疑似 AI 生成并折叠，停写至 " + warning.untilText());
        return true;
    }

    /**
     * 把「被站点警告、正在停写」写进通知。
     * <p>
     * 与禁言、台账熔断分开说：这是「还没封，但站点已经判了」，
     * 站点原文里就写着再犯的后果，照抄给用户看比我们转述更准确。
     */
    private void addWarningMessage(MessageBlock block) {
        if (warning.unreadable()) {
            block.addLine("今日猹评：已停写（停写截止时间未知）");
            block.addLine("原因：", "站点警告记录读取失败，按仍在整改期处理");
            block.addLine("建议：", "核实该账号的警告状态，恢复对应的 watcha-warning.json");
            addStopScope(block);
            return;
        }
        block.addLine("今日猹评：已停写（站点警告，非故障）");
        block.addLine("停写至：", warning.untilText(), "（站点给的 7 天整改窗口，到期自动恢复）");
        block.addLine("原因：", "内容被判疑似 AI 生成并折叠");
        if (StrUtil.isNotBlank(warning.reason())) {
            block.addLine("站点原文：", warning.reason());
        }
        addStopScope(block);
    }

    /**
     * 领奖失败不能反过来把签到判成失败，也不能盖掉禁言提示，所以单独吞掉异常。
     * <p>
     * 但「吞掉」不等于「不说」：以前只打一行控制台日志，推送里仍写着「签到与领奖照常」，
     * 领奖真失败时用户看不到。现在如实写进通知，让人知道今天这笔奖励没到手。
     */
    private void claimQuietly(String token, QuestRun run) {
        try {
            claimWithRetry(token, run);
        } catch (Exception e) {
            String error = safeMessage(e.getMessage());
            System.out.println("[观猹] 领取奖励失败（不影响签到）：" + error);
            run.block.addLine("领取奖励：未完成");
            run.block.addLine("原因：", error);
        }
    }

    private boolean optionEnabled(String key, MessageBlock block) {
        return optionEnabled(key, block, false);
    }

    /** 未配置时取 defaultValue；非法值在通知里提示并回落到 defaultValue。 */
    private boolean optionEnabled(String key, MessageBlock block, boolean defaultValue) {
        String value = StrUtil.trimToEmpty(environment.get(key));
        if (value.isEmpty()) {
            return defaultValue;
        }
        if ("true".equalsIgnoreCase(value) || "1".equals(value)) {
            return true;
        }
        if (!"false".equalsIgnoreCase(value) && !"0".equals(value)) {
            block.addLine("配置有误：", key, " 仅支持 true、false、1 或 0");
        }
        return false;
    }

    /** 这个键是否被用户显式配置过（空白不算）。 */
    private boolean legacyConfigured(String key) {
        return !StrUtil.trimToEmpty(environment.get(key)).isEmpty();
    }

    private JSONObject fetchQuests(String token) {
        JSONArray codes = new JSONArray();
        for (String code : QUEST_CODES) {
            codes.add(code);
        }
        JSONObject data = requestData(authorized(HttpRequest.post(questsUrl), token)
                .body(JSONUtil.createObj().set("codes", codes).toString())
                .execute(), "读取任务进度");
        JSONObject items = data.getJSONObject("items");
        if (items == null) {
            throw new IllegalStateException("读取任务进度失败：没有任务数据");
        }
        return items;
    }

    private boolean receiveIfNeeded(JSONObject items, String token) {
        boolean received = false;
        for (String code : QUEST_CODES) {
            JSONObject quest = items.getJSONObject(code);
            if (quest == null || !"receivable".equals(quest.getStr("status"))) {
                continue;
            }
            long questId = longValue(quest, "quest_id");
            if (questId <= 0) {
                continue;
            }
            pause.quick();
            requestData(authorized(HttpRequest.post(questUrl(questId, "/receive")), token)
                    .body("{}")
                    .execute(), "接取任务");
            received = true;
        }
        return received;
    }

    private void claimAll(JSONObject items, String token, QuestRun run) {
        if (items == null) {
            return;
        }
        claimQuest(items.getJSONObject("daily.product_review"), token, run);
        for (String code : CLAIM_CODES) {
            claimItems(code, items.getJSONObject(code), token, run);
        }
    }

    /**
     * 取一次进度并领取。发布过的账号再多取一次，服务端进度刷新有延迟；
     * 首轮领到别的奖励不代表刚发布的进度已刷新，所以不能据此跳过补领。
     */
    private void claimWithRetry(String token, QuestRun run) {
        JSONObject items = fetchQuests(token);
        claimAll(items, token, run);
        if (!run.published) {
            return;
        }
        try {
            pause.betweenActions();
            items = fetchQuests(token);
        } catch (RuntimeException e) {
            if (isCaptcha(e)) {
                throw e;
            }
            run.block.addLine("补领奖励：未完成");
            run.block.addLine("原因：", safeMessage(e.getMessage()));
            return;
        }
        claimAll(items, token, run);
    }

    private void claimQuest(JSONObject quest, String token, QuestRun run) {
        if (quest == null || !"claimable".equals(quest.getStr("status"))) {
            return;
        }
        long questId = longValue(quest, "quest_id");
        if (questId <= 0) {
            return;
        }
        String name = StrUtil.blankToDefault(quest.getStr("name"), "任务奖励");
        pause.quick();
        try {
            requestData(authorized(HttpRequest.post(questUrl(questId, "/claim-reward")), token)
                    .body(claimBody(quest).toString())
                    .execute(), "领取奖励");
            run.block.addLine("领取奖励：", sanitize(name), rewardSuffix(guaziReward(quest.get("reward"))));
        } catch (RuntimeException e) {
            if (isCaptcha(e)) {
                throw e;
            }
            run.block.addLine("领取奖励失败：", sanitize(name));
            run.block.addLine("原因：", safeMessage(e.getMessage()));
        }
    }

    private void claimItems(String code, JSONObject quest, String token, QuestRun run) {
        if (quest == null) {
            return;
        }
        JSONArray items = quest.getJSONArray("completion_items");
        if (items == null) {
            return;
        }
        long questId = longValue(quest, "quest_id");
        String questName = quest.getStr("name");
        for (int index = 0; index < items.size(); index++) {
            JSONObject item = items.getJSONObject(index);
            if (item == null || !"claimable".equals(item.getStr("status"))) {
                continue;
            }
            String itemId = item.getStr("item_id");
            if (questId <= 0 || StrUtil.isBlank(itemId)) {
                continue;
            }
            String title = StrUtil.blankToDefault(item.getStr("title"), itemId);
            pause.quick();
            try {
                String path = "/completion-items/" + encode(itemId) + "/claim-reward";
                requestData(authorized(HttpRequest.post(questUrl(questId, path)), token)
                        .body(claimBody(quest).toString())
                        .execute(), "领取奖励");
                run.block.addLine("领取奖励：", sanitize(claimLabel(code, questName, item, items.size())),
                        rewardSuffix(guaziReward(item.get("reward"))));
            } catch (RuntimeException e) {
                if (isCaptcha(e)) {
                    throw e;
                }
                run.block.addLine("领取奖励失败：", sanitize(title));
                run.block.addLine("原因：", safeMessage(e.getMessage()));
            }
        }
    }

    /**
     * 子任务的展示名。每周任务的标题是「发布 N 篇猹评」，读起来像动作，改成「每周猹评 N/3 篇」；
     * 里程碑附上描述说明累计篇数；其他子任务前面带上任务名。
     */
    static String claimLabel(String code, String questName, JSONObject item, int tierCount) {
        String title = StrUtil.blankToDefault(item.getStr("title"), StrUtil.nullToEmpty(item.getStr("item_id"))).trim();
        String name = StrUtil.trimToEmpty(questName);
        String quest = StrUtil.nullToEmpty(code);
        int target = numberValue(item.getJSONObject("progress"), "target");
        if (quest.startsWith("weekly.") && !name.isEmpty() && target > 0 && tierCount > 0) {
            return name + " " + target + "/" + tierCount + " 篇";
        }
        if (quest.startsWith("milestone.")) {
            Object description = item.get("description");
            String text = description instanceof CharSequence ? description.toString().trim() : "";
            return text.isEmpty() ? title : title + "（" + text + "）";
        }
        if (name.isEmpty() || title.startsWith(name)) {
            return title;
        }
        return name + " · " + title;
    }

    /**
     * 奖励里的瓜子数量，结构为 {"items":[{"promotion_name":"瓜子","count":30}]}，和网页的计算方式一致。
     */
    static int guaziReward(Object reward) {
        if (!(reward instanceof JSONObject)) {
            return 0;
        }
        JSONArray items = ((JSONObject) reward).getJSONArray("items");
        if (items == null) {
            return 0;
        }
        int total = 0;
        for (int index = 0; index < items.size(); index++) {
            JSONObject item = items.getJSONObject(index);
            if (item != null && GUAZI_NAME.equals(item.getStr("promotion_name"))) {
                total += Math.max(0, numberValue(item, "count"));
            }
        }
        return total;
    }

    // ==================== 猹评 ====================

    private void remindReview(JSONObject items, String token, QuestRun run) {
        JSONObject daily = items.getJSONObject("daily.product_review");
        if (daily == null || isClosed(daily.getStr("status"))) {
            run.block.addLine("今日猹评：任务暂不可用（非故障）");
            return;
        }
        if (reviewFinished(daily) || ledger.publishedOn(LocalDate.now(Clock.SHANGHAI))) {
            run.block.addLine("今日猹评：今日已完成");
            JSONObject weekly = items.getJSONObject("weekly.review");
            if (weekly != null) {
                int weeklyCount = numberValue(weekly.getJSONObject("state"), "count");
                run.block.addLine("本周进度：", weeklyCount + "/" + WEEKLY_TIERS,
                        weeklyCount >= WEEKLY_TIERS ? "（已完成）" : "（周任务还差 "
                                + (WEEKLY_TIERS - weeklyCount) + " 条）");
            }
            return;
        }
        Set<Integer> ids = recommendedIds(daily);
        if (ids.isEmpty()) {
            run.block.addLine("今日猹评：到任务中心查看推荐");
            run.block.addLine("入口：", baseUrl, "/quest");
            return;
        }
        run.block.addLine("今日猹评：体验后可在产品页填写");
        for (int id : ids) {
            String name = "推荐产品 #" + id;
            try {
                name = loadProduct(token, id, run).name;
            } catch (RuntimeException e) {
                if (isCaptcha(e)) {
                    throw e;
                }
                System.err.println("[观猹] 无法读取推荐产品 #" + id + " 的名称：" + safeMessage(e.getMessage()));
            }
            run.block.addLine(sanitize(name), " ", baseUrl, "/products/", String.valueOf(id));
        }
    }

    private void reportLedgerPause(QuestRun run) {
        String until = ledger.pausedUntilText(LocalDate.now(Clock.SHANGHAI));
        run.block.addLine("今日猹评：已自动停写（台账安全阀，非故障）");
        run.block.addLine("原因：", "回查发现 " + ledger.strikes() + " 条已发猹评消失或被折叠");
        if (until != null) {
            run.block.addLine("停写至：", until, "（从第一次达到阈值起算满 7 天，到期自动恢复）");
        }
        run.block.addLine("建议：", "请核实该账号的发布记录，停写期满后自动恢复");
    }

    /**
     * 自动猹评。三步：挑一个还没评过的推荐产品 → 真打开一次官网留下事实 → 按当天抽到的形状成稿并提交。
     * 形状（几段、多长、要不要小标题和引用、配不配图、投什么态度、延迟几分钟）来自 {@link WatchaReviewPlan}，
     * 参数按站点真实猹评的分布抽样，目的是别让每条都长成同一个模子。
     */
    private void publishReview(JSONObject items, String token, QuestRun run) {
        JSONObject daily = items.getJSONObject("daily.product_review");
        if (daily == null || isClosed(daily.getStr("status"))) {
            run.block.addLine("今日猹评：任务暂不可用（非故障）");
            return;
        }
        if (reviewFinished(daily) || ledger.publishedOn(LocalDate.now(Clock.SHANGHAI))) {
            run.block.addLine("今日猹评：今日已完成");
            return;
        }
        Set<Integer> recommended = recommendedIds(daily);
        // 节奏判定必须排在挑产品之前：休息日根本不建 plan，以前那句「今天不写」永远打印不出来，
        // 推送最后落到「推荐产品都已评过」，把设计好的空档说成了故障。
        LocalDate today = LocalDate.now(Clock.SHANGHAI);
        boolean forced = optionEnabled(FORCE_KEY, new MessageBlock());
        if (!forced && !WatchaReviewPlan.activeOn(today.toEpochDay(), quietWeekRate(), accountWeekSeed())) {
            WatchaReviewPlan.Rhythm rhythm = WatchaReviewPlan.rhythmOn(today.toEpochDay(),
                    quietWeekRate(), accountWeekSeed());
            run.block.addLine("今日猹评：今天不写（非故障）");
            run.block.addLine("原因：", "节奏模型排的空档，" + rhythm.describe());
            LocalDate next = WatchaReviewPlan.nextActiveDay(today, quietWeekRate(), accountWeekSeed());
            if (next != null) {
                run.block.addLine("下次猹评：", next.toString());
            }
            System.out.println("[观猹] 今日猹评跳过（节奏模型休息日：" + rhythm.describe() + "）");
            return;
        }
        ReviewTarget picked = pickReviewTarget(token, recommended, run);
        if (picked == null) {
            // 「没有推荐位」和「推荐位都评过」是两回事，分开说，否则永远看不出到底是哪种情况。
            if (recommended.isEmpty()) {
                run.block.addLine("今日猹评：今天没有推荐产品");
                run.block.addLine("原因：", "任务中心未给出推荐位（不是已经评过）");
            } else {
                run.block.addLine("今日猹评：推荐产品都已评过");
            }
            return;
        }
        LoadedProduct target = picked.product;
        WatchaReviewPlan.Persona persona = WatchaReviewPlan.Persona.of(environment.get(PERSONA_KEY));
        WatchaReviewPlan plan = forced
                ? WatchaReviewPlan.planForced(today, target.id,
                        cappedDelay(intOption(REVIEW_DELAY_KEY, 25), 2), persona)
                : WatchaReviewPlan.plan(today, target.id, quietWeekRate(),
                        cappedDelay(intOption(REVIEW_DELAY_KEY, 25), 2), persona, accountWeekSeed());
        if (plan.skip) {
            // 走到这里说明强制开关和节奏判定有分歧，兜住而不是静默发出去。
            run.block.addLine("今日猹评：今天不写（非故障）");
            run.block.addLine("原因：", "按节奏模型跳过，强制开关与节奏判定不一致");
            System.out.println("[观猹] 今日猹评跳过");
            return;
        }
        if (!picked.fromQuest) {
            run.block.addLine("说明：", "目标不是当日推荐位产品，今天的任务奖励不领");
        }
        System.out.println("[观猹] 猹评计划：" + plan + "，产品 " + sanitize(target.name));
        boolean dryRun = optionEnabled(REVIEW_DRY_RUN_KEY, run.block);
        TrialCapture trial = captureTrial(target, plan.image && !dryRun);
        File shot = trial.screenshot;
        try {
            if (!trial.record.ok) {
                System.out.println("[观猹] 官网页面没取到：" + trial.record.failure);
            }
            pause.betweenActions();
            WatchaAiCopywriter.DraftResult draft = copywriter.writeReview(
                    target.name, target.slogan, target.categories, target.description, trial.record.promptText(), plan);
            if (!draft.ok()) {
                markPartial();
                run.block.addLine("今日猹评：已跳过");
                run.block.addLine("原因：", safeMessage(draft.failure));
                return;
            }
            String images = plan.image && !dryRun ? resolveImages(token, target, shot, trial) : "";
            JSONObject body = JSONUtil.createObj()
                    .set("content", WatchaDocuments.review(draft.title, draft.paragraphs, plan, target.name))
                    .set("vote_value", draft.voteValue)
                    .set("images", images)
                    .set("append", false);
            if (dryRun) {
                System.out.println("[观猹] 试运行，不提交：" + body);
                run.block.addLine("今日猹评：试运行，未提交");
                run.block.addLine("目标：", sanitize(target.name));
                run.block.addLine("形状：", plan.toString());
                return;
            }
            submitReview(token, target, body, plan, run);
            run.trialSummary = trial.record.ok ? trial.record.summary : "";
            run.block.addLine("今日猹评：已发布");
            run.block.addLine("目标：", sanitize(target.name));
            run.block.addLine("形状：", plan.toString());
            System.out.println("[观猹] 已发布猹评：" + sanitize(target.name) + "（" + plan + "）");
        } finally {
            if (shot != null && shot.exists() && !shot.delete()) {
                System.out.println("[观猹] 临时截图清理失败");
            }
        }
    }

    /** 提交前先记待核对项。中断、网络超时或未取得 ID 时，下一轮必须先核对。 */
    private void submitReview(String token, LoadedProduct target, JSONObject body,
                              WatchaReviewPlan plan, QuestRun run) {
        awaitReviewDelay(plan.delayMinutes);
        File file = new File(stateDir, LEDGER_FILE);
        if (remainingMillis() < 60_000L) {
            throw new IllegalStateException("剩余时间不足，未提交猹评");
        }
        ledger.beginSubmission(target.id, file);
        JSONObject data;
        try {
            data = postData("/api/v2/products/" + target.id + "/reviews", body, token,
                    "/products/" + target.id, "发布猹评");
        } catch (IllegalStateException e) {
            // 确定未被接受才可取消待核对项，网络错误不代表服务端没写入。
            if (WatchaRestriction.isMuteMessage(e.getMessage()) || isTokenInvalid(e.getMessage()) || isCaptcha(e)) {
                ledger.clearPending(file);
            }
            throw e;
        }
        run.published = true;
        run.reviewedProductId = target.id;
        long createdId = data == null ? 0 : longValue(data, "id");
        if (createdId <= 0) {
            createdId = myReviewId(token, target.id);
        }
        if (createdId > 0) {
            ledger.finishSubmission(createdId, file);
        } else {
            throw new IllegalStateException("猹评已提交，等待下次核对 ID");
        }
    }

    /**
     * 按优先级取配图：本次试用截图 → 产品官网首图 → 平台封面。
     * <p>
     * 三级回退是有意的：试用截图最能证明「真的用过」，拿不到才退回官网图；
     * 再拿不到才用平台封面。任何一级都要先镜像成站内图再提交，
     * 否则观猹会因为外链图片拿不到而拒收。
     *
     * @return 逗号分隔的站内图地址；全都没有时返回空串
     */
    private String resolveImages(String token, LoadedProduct target, File shot, TrialCapture trial) {
        String images = uploadScreenshot(shot, token, target);
        if (images.isEmpty() && trial.record.ok && StrUtil.isNotBlank(trial.record.imageUrl)) {
            images = mirrorImage(token, trial.record.imageUrl, target.id);
        }
        if (images.isEmpty() && StrUtil.isNotBlank(target.imageUrl)) {
            images = mirrorImage(token, target.imageUrl, target.id);
        }
        return images;
    }

    /**
     * 采集官网事实与试用截图。
     * <p>
     * 浏览器模式下一次访问就够：页面事实和截图一起拿；纯 HTTP 模式只能单抓页面，
     * 截图留空。浏览器采集失败时自动退回 HTTP 抓取——宁可没有截图，
     * 也不能因为采集出问题就整天不写。
     */
    private TrialCapture captureTrial(LoadedProduct target, boolean needImage) {
        if (browserTransport == null) {
            return new TrialCapture(WatchaTrialProbe.probe(target.websiteUrl), null);
        }
        File shot = needImage && optionEnabled(SHOT_KEY, new MessageBlock())
                ? new File(trialDir(), "shot-" + target.id + "-" + System.currentTimeMillis() + ".png") : null;
        WatchaBrowserTransport.TrialCapture capture = browserTransport.captureTrial(target.websiteUrl, shot);
        if (capture == null) {
            System.out.println("[观猹] 浏览器采集失败，退回 HTTP 抓取");
            return new TrialCapture(WatchaTrialProbe.probe(target.websiteUrl), null);
        }
        return new TrialCapture(capture.record, capture.screenshot);
    }

    /** 采集结果：页面事实 + 可能有的截图。 */
    private static final class TrialCapture {
        private final WatchaTrialProbe.Record record;
        private final File screenshot;

        private TrialCapture(WatchaTrialProbe.Record record, File screenshot) {
            this.record = record;
            this.screenshot = screenshot;
        }
    }

    /**
     * 挑今天要写猹评的产品。
     * <p>
     * 优先级：先按概率挑一个「自己顺手用过的」（真人不是每天刚好写推荐位那个产品），
     * 再退回到今日推荐列表里第一个还没评过的。
     * <p>
     * 返回 null 表示没有可写的目标：推荐位为空（任务没接取或当天没给推荐）或全都评过了，
     * 调用方据此收尾并区分这两种情况。
     */
    private ReviewTarget pickReviewTarget(String token, Set<Integer> recommended, QuestRun run) {
        Random pick = new Random(WatchaReviewPlan.mix(WatchaReviewPlan.seed(LocalDate.now(Clock.SHANGHAI), 733)));
        if (pick.nextDouble() < doubleOption(OFF_QUEST_KEY, 0.15)) {
            LoadedProduct product = randomReviewedProduct(token, run);
            if (product != null) {
                // 普通产品不占今日推荐位，走这条路径就拿不到今日奖励，通知里要说清楚。
                return new ReviewTarget(product, false);
            }
        }
        for (int id : recommended) {
            LoadedProduct product = loadProduct(token, id, run);
            pause.quick();
            if (!reviewedByMe(token, id)) {
                return new ReviewTarget(product, true);
            }
        }
        return null;
    }

    /** 选中的产品，以及它是否来自今日推荐位（false 表示走「顺手用过的」那条路径，今日奖励领不到）。 */
    private static final class ReviewTarget {
        private final LoadedProduct product;
        private final boolean fromQuest;

        private ReviewTarget(LoadedProduct product, boolean fromQuest) {
            this.product = product;
            this.fromQuest = fromQuest;
        }
    }

    /**
     * 偶发回评。只在今天评过的产品下面找目标，理由和猹评一样：刚用过的人才可能顺手接一句。
     * 目标条件收紧到「近 10 天、有实质内容、我没回过」，避免回评本身变成可复用的模板。
     */
    // ==================== 回评与帖子 ====================

    private void replyToOthers(String token, QuestRun run) {
        double rate = doubleOption(REPLY_RATE_KEY, 0.3);
        Random random = new Random(WatchaReviewPlan.mix(WatchaReviewPlan.seed(LocalDate.now(Clock.SHANGHAI), 991)));
        if (random.nextDouble() > rate) {
            return;
        }
        int productId = run.reviewedProductId;
        if (productId <= 0) {
            return;
        }
        String myId = loadUserId(token);
        if (StrUtil.isBlank(myId)) {
            return;
        }
        LoadedProduct product = run.products.get(productId);
        ReplyTarget target = pickReplyTarget(token, productId, myId, product == null ? "这款产品" : product.name);
        if (target == null) {
            run.block.addLine("回评：今天没找到合适的目标");
            return;
        }
        pause.betweenActions();
        WatchaAiCopywriter.DraftResult draft = copywriter.writeReply(
                target.text, target.productName, run.trialSummary);
        if (!draft.ok()) {
            markPartial();
            run.block.addLine("回评：已跳过");
            run.block.addLine("原因：", safeMessage(draft.failure));
            return;
        }
        awaitReviewDelay(intOption(REPLY_DELAY_KEY, 8));
        if (optionEnabled(REVIEW_DRY_RUN_KEY, run.block)) {
            System.out.println("[观猹] 回评试运行，不提交：" + draft.paragraphs.get(0));
            run.block.addLine("回评：试运行，未提交");
            run.block.addLine("目标：", sanitize(target.author), " 的猹评");
            return;
        }
        // 服务端存的回复正文是 doc 的 JSON 字符串，和猹评接口收对象不同
        String content = WatchaDocuments.reply(draft.paragraphs.get(0)).toString();
        JSONObject body = JSONUtil.createObj().set("content", content).set("images", "");
        postData("/api/v2/reviews/" + target.id + "/replies", body, token,
                "/products/" + productId, "回复猹评");
        run.block.addLine("回评：已回复");
        run.block.addLine("目标：", sanitize(target.author), " 的猹评");
        System.out.println("[观猹] 已回评：" + sanitize(target.author) + " - " + draft.paragraphs.get(0));
    }

    /**
     * 提交类请求：浏览器模式先在对应页面停一下再在页面里发，页面浏览、cookie、TLS 一起解决；
     * 否则还是原来的纯 HTTP 通道。
     * <p>
     * 两条通道都要先过 {@link #freshenIfNeeded}：调用方传进来的 token 可能是二十多分钟前
     * （签到前）拿到的，等完随机延迟再提交就已经过期了。
     */
    private JSONObject postData(String path, JSONObject body, String token, String refererPath, String action) {
        String effective = freshenIfNeeded(token);
        try {
            return postOnce(path, body, effective, refererPath, action);
        } catch (IllegalStateException e) {
            // 兜底：时钟偏差或请求恰好卡在过期那一刻时，本地判断会放过去，服务端仍会 401。
            // 这时强制换一次令牌再重试一次——写操作有幂等风险，所以只在明确是「令牌无效」时重试。
            if (!isTokenInvalid(e.getMessage())) {
                throw e;
            }
            String refreshed = forceRefresh();
            if (StrUtil.isBlank(refreshed) || refreshed.equals(effective)) {
                throw e;
            }
            System.out.println("[观猹] " + action + "被拒为令牌无效，换新令牌后重试一次");
            return postOnce(path, body, refreshed, refererPath, action);
        }
    }

    private JSONObject postOnce(String path, JSONObject body, String token, String refererPath, String action) {
        requireRunning();
        if (browserTransport != null) {
            try {
                browserTransport.visit(refererPath);
                requireRunning();
                WatchaBrowserTransport.Result result = browserTransport.post(path, body, token);
                if (!result.ok()) {
                    throw new IllegalStateException(action + "失败：" + result.describe());
                }
                return result.apiData();
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(action + "失败：" + safeMessage(e.getMessage()));
            }
        }
        return requestData(authorized(HttpRequest.post(baseUrl + path), token, refererPath)
                .body(body.toString())
                .execute(), action);
    }

    /** 服务端认定令牌无效时的报错文案（实测为 401「用户未登录或令牌无效」）。 */
    static boolean isTokenInvalid(String message) {
        String text = StrUtil.nullToEmpty(message);
        return text.contains("未登录") || text.contains("令牌无效") || text.contains("UNAUTHORIZED");
    }

    /** 无条件用 refresh_token 换一次令牌；换不到返回空串。 */
    private String forceRefresh() {
        String refresh = currentRefreshToken();
        if (StrUtil.isBlank(refresh)) {
            return "";
        }
        String fresh = refreshAccessToken(refresh);
        if (StrUtil.isBlank(fresh)) {
            return "";
        }
        adoptToken(fresh, refresh);
        return fresh;
    }


    private ReplyTarget pickReplyTarget(String token, int productId, String myId, String productName) {
        JSONObject data;
        try {
            data = requestData(authorized(HttpRequest.get(
                    baseUrl + "/api/v2/products/" + productId + "/reviews?limit=20"), token,
                    "/products/" + productId).execute(), "读取产品猹评");
        } catch (RuntimeException e) {
            if (isCaptcha(e)) {
                throw e;
            }
            System.out.println("[观猹] 读取猹评失败：" + safeMessage(e.getMessage()));
            return null;
        }
        JSONArray items = data.getJSONArray("items");
        if (items == null) {
            return null;
        }
        List<ReplyTarget> candidates = new ArrayList<ReplyTarget>();
        LocalDate limit = LocalDate.now(Clock.SHANGHAI).minusDays(10);
        for (int index = 0; index < items.size(); index++) {
            JSONObject item = items.getJSONObject(index);
            if (item == null || boolValue(item, "is_deleted")) {
                continue;
            }
            String authorId = String.valueOf(item.get("user_id"));
            if (myId.equals(authorId) || numberValue(item, "reply_count") > 20) {
                continue;
            }
            String text = WatchaAiCopywriter.plainText(item.get("content"));
            String cleaned = StrUtil.trimToEmpty(text);
            if (cleaned.length() < 40 || cleaned.length() > 800 || !containsChinese(cleaned)) {
                continue;
            }
            if (!after(item.getStr("create_at"), limit)) {
                continue;
            }
            JSONObject user = item.getJSONObject("user");
            String author = user == null ? "有人" : StrUtil.blankToDefault(user.getStr("nickname"), "有人");
            candidates.add(new ReplyTarget(longValue(item, "id"), cleaned, author,
                    StrUtil.blankToDefault(productName, "这款产品")));
        }
        if (candidates.isEmpty()) {
            return null;
        }
        long seed = WatchaReviewPlan.mix(productId * 31L + LocalDate.now(Clock.SHANGHAI).toEpochDay());
        Collections.shuffle(candidates, new Random(seed));
        for (ReplyTarget candidate : candidates) {
            if (!alreadyReplied(token, candidate.id, myId)) {
                return candidate;
            }
        }
        return null;
    }

    private boolean alreadyReplied(String token, long reviewId, String myId) {
        try {
            JSONObject data = requestData(authorized(HttpRequest.get(
                    baseUrl + "/api/v2/reviews/" + reviewId + "/replies?limit=50"), token)
                    .execute(), "读取猹评回复");
            JSONArray items = data.getJSONArray("items");
            if (items == null) {
                return false;
            }
            for (int index = 0; index < items.size(); index++) {
                JSONObject item = items.getJSONObject(index);
                if (item != null && myId.equals(String.valueOf(item.get("user_id")))) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException e) {
            if (isCaptcha(e)) {
                throw e;
            }
            return true;
        }
    }

    static boolean containsChinese(String text) {
        for (int index = 0; index < text.length(); index++) {
            if (Character.UnicodeScript.of(text.charAt(index)) == Character.UnicodeScript.HAN) {
                return true;
            }
        }
        return false;
    }

    private static boolean after(String createdAt, LocalDate limit) {
        if (StrUtil.isBlank(createdAt)) {
            return false;
        }
        try {
            return !Instant.parse(createdAt.trim()).atZone(Clock.SHANGHAI).toLocalDate().isBefore(limit);
        } catch (DateTimeParseException e) {
            return true;
        }
    }

    /** 开跑时间也抖动一下。固定在同一个分钟开始，是比文案更容易被抓的规律。 */
    // ==================== 节奏与配置 ====================

    private void awaitStartJitter() {
        int fallback = publishesSomething() ? 20 : 0;
        // 开始前最多使用剩余时间的四分之一，给签到和后续操作留时间。
        pause.startJitter(cappedDelay(intOption(JITTER_KEY, fallback), 4));
    }

    private boolean publishesSomething() {
        return optionEnabled(PUBLISH_REVIEW_KEY, new MessageBlock()) || optionEnabled(POST_KEY, new MessageBlock());
    }

    /** 试用截图的落地目录，顺手建好。 */
    private File trialDir() {
        File dir = new File(stateDir, "trials");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            System.out.println("[观猹] 截图目录建不出来：" + dir.getAbsolutePath());
        }
        return dir;
    }

    /**
     * 把这次采集到的截图直接传进观猹自己的对象存储（不需要任何外部图床）。
     * 失败返回空，外层退回官网首图或产品封面。
     */
    private String uploadScreenshot(File captured, String token, LoadedProduct product) {
        if (captured == null || !optionEnabled(SHOT_KEY, new MessageBlock())) {
            return "";
        }
        // 优先直传站内存储；配了外部图床且直传失败时才走图床 + 镜像那条老路
        requireRunning();
        String hosted = WatchaImageUploader.upload(captured, baseUrl, token);
        if (StrUtil.isNotBlank(hosted)) {
            System.out.println("[观猹] 试用截图已上传到站内：" + hosted);
            return hosted;
        }
        requireRunning();
        String publicUrl = WatchaImageHost.upload(captured, environment.get(SHOT_HOST_KEY));
        if (StrUtil.isBlank(publicUrl)) {
            return "";
        }
        System.out.println("[观猹] 试用截图已上传到外部图床：" + publicUrl);
        return mirrorImage(token, publicUrl, product.id);
    }

    /**
     * 把外链图镜像成站内图。前端贴图走的就是这个接口（GET + url 查询参数），
     * 拿回来的地址在 tos.watcha.cn 上，和真实用户上传的图同源。失败就不配图。
     */
    private String mirrorImage(String token, String imageUrl, int productId) {
        requireRunning();
        try {
            JSONObject data = requestData(authorized(HttpRequest.get(baseUrl + "/api/v2/infra/external-resources/image")
                    .form("url", imageUrl), token, "/products/" + productId)
                    .execute(), "镜像配图");
            String url = data.getStr("url");
            return StrUtil.isBlank(url) ? "" : url;
        } catch (Exception e) {
            System.out.println("[观猹] 配图镜像失败，这条不配图：" + safeMessage(e.getMessage()));
            return "";
        }
    }

    /** 提交前随机等一会儿，抹掉「每天同一分钟发帖」这条最显眼的机器痕迹。 */
    private void awaitReviewDelay(int minutes) {
        int delay = cappedDelay(minutes, 2);
        if (delay > 0) {
            System.out.println("[观猹] 提交前等待 " + delay + " 分钟");
            CheckInTask.sleep(delay * 60_000L);
        }
        requireRunning();
    }

    int cappedDelay(int requestedMinutes, int divisor) {
        long left = remainingMillis();
        // 除了按比例限制可选等待，另为写请求和结果核对保留两分钟。
        long available = Math.min(left / divisor, Math.max(0, left - 120_000L));
        return (int) Math.max(0, Math.min(requestedMinutes, available / 60_000L));
    }

    /**
     * 回查台账里记过的猹评还在不在。少一条就记一次违规，够两次就自动停写。
     * 只读，不改站内任何东西。
     */
    // ==================== 台账核对 ====================

    private boolean reconcileLedger(String token, QuestRun run) {
        // 到期恢复必须排在所有 return 之前：没有台账条目、对账接口失败时也要能解除停写，
        // 否则「停写 7 天」会变成「等下一次对账成功」，和永久停写没区别。
        boolean resumed = ledger.expireIfDue(LocalDate.now(Clock.SHANGHAI));
        if (resumed) {
            ledger.save(new File(stateDir, LEDGER_FILE));
            run.block.addLine("猹评台账：", "停写已满 7 天，从今天起恢复发布");
        }
        if (ledger.pendingProduct() > 0 && !ledger.unreadable()) {
            long id = myReviewId(token, ledger.pendingProduct());
            if (id > 0) {
                ledger.finishSubmission(id, new File(stateDir, LEDGER_FILE));
                run.block.addLine("猹评台账：已补录上次提交");
            }
        }
        if (ledger.publishedCount() == 0) {
            return true;
        }
        Set<Long> alive = new HashSet<Long>();
        Set<Long> folded = new HashSet<Long>();
        try {
            String userId = loadUserId(token);
            if (StrUtil.isBlank(userId)) {
                return false;
            }
            JSONObject data = requestData(authorized(HttpRequest.get(
                    baseUrl + "/api/v2/users/" + encode(userId) + "/reviews?limit=50"), token)
                    .execute(), "读取我的猹评");
            if (!(data.get("items") instanceof JSONArray items)) {
                return false;
            }
            for (Object entry : items) {
                if (!(entry instanceof JSONObject item) || longValue(item, "id") <= 0) {
                    return false;
                }
                long id = longValue(item, "id");
                if (visibleReview(item)) {
                    alive.add(id);
                } else if (isFoldedReview(item)) {
                    folded.add(id);
                }
            }
        } catch (Exception e) {
            System.out.println("[观猹] 猹评对账失败，跳过：" + safeMessage(e.getMessage()));
            return false;
        }
        int lost = ledger.reconcile(alive, folded);
        ledger.save(new File(stateDir, LEDGER_FILE));
        if (ledger.lastFolded() > 0) {
            // 折叠是站点已经判了，不是我们的推断，必须单独说，否则用户会以为是接口抽风。
            // 只报本次新增的条数：接口里那些早被记成 gone 的历史折叠不该每天再报一遍。
            run.block.addLine("猹评台账：", "本次新增 " + ledger.lastFolded()
                    + " 条被站点折叠（累计 " + ledger.strikes() + " 次）");
        }
        if (ledger.suspect()) {
            // 不计违规，但要让人知道对账没成功——否则安全阀静默失效，看不出异常。
            run.block.addLine("猹评台账：可疑（一条都没查到，更可能是接口异常，本次不计违规）");
            run.block.addLine("建议：", "确认站点上猹评是否还在；连续出现可先关掉 WATCHA_PUBLISH_REVIEW");
        }
        int vanished = lost - ledger.lastFolded();
        if (vanished > 0) {
            // 除折叠之外真查不到的，单独说一句，避免和折叠混成一个数。
            run.block.addLine("猹评台账：另有 " + vanished
                    + " 条查不到（累计 " + ledger.strikes() + " 次）");
        }
        if (ledger.paused(LocalDate.now(Clock.SHANGHAI))) {
            String until = ledger.pausedUntilText(LocalDate.now(Clock.SHANGHAI));
            run.block.addLine("猹评台账：已达停写阈值"
                    + (until == null ? "" : "，预计 " + until + " 恢复"));
        }
        return !ledger.suspect();
    }

    /**
     * 从站点产品列表里随机挑一个我还没评过、且有官网的。
     * 目的是别让「每天都写当天推荐位那个产品」成为规律。
     */
    private LoadedProduct randomReviewedProduct(String token, QuestRun run) {
        try {
            JSONObject data = requestData(authorized(HttpRequest.get(baseUrl + "/api/v2/products?limit=20"), token)
                    .execute(), "读取产品列表");
            JSONArray items = data.getJSONArray("items");
            if (items == null || items.isEmpty()) {
                return null;
            }
            List<Integer> ids = new ArrayList<Integer>();
            for (int index = 0; index < items.size(); index++) {
                JSONObject item = items.getJSONObject(index);
                if (item != null && longValue(item, "id") > 0 && StrUtil.isNotBlank(item.getStr("website_url"))) {
                    ids.add(numberValue(item, "id"));
                }
            }
            if (ids.isEmpty()) {
                return null;
            }
            Random random = new Random(WatchaReviewPlan.mix(WatchaReviewPlan.seed(LocalDate.now(Clock.SHANGHAI), 997)));
            Collections.shuffle(ids, random);
            for (int id : ids.subList(0, Math.min(5, ids.size()))) {
                pause.quick();
                if (!reviewedByMe(token, id)) {
                    return loadProduct(token, id, run);
                }
            }
            return null;
        } catch (Exception e) {
            System.out.println("[观猹] 挑普通产品失败：" + safeMessage(e.getMessage()));
            return null;
        }
    }

    /** 我在这个产品下的猹评 id；没有或读不到返回 0。 */
    private long myReviewId(String token, int productId) {
        try {
            JSONObject data = requestData(authorized(HttpRequest.get(
                    baseUrl + "/api/v2/products/" + productId + "/reviews/user"), token,
                    "/products/" + productId).execute(), "读取我的猹评");
            JSONArray reviews = data.getJSONArray("reviews");
            return reviews == null || reviews.isEmpty() ? 0 : longValue(reviews.getJSONObject(0), "id");
        } catch (Exception e) {
            return 0;
        }
    }

    /** 无法核实是否已评时保守跳过，避免重复提交。 */
    private boolean reviewedByMe(String token, int productId) {
        try {
            JSONObject data = requestData(authorized(HttpRequest.get(
                    baseUrl + "/api/v2/products/" + productId + "/reviews/user"), token)
                    .execute(), "读取我的猹评");
            JSONArray reviews = data.getJSONArray("reviews");
            if (reviews == null) {
                throw new IllegalStateException("猹评列表缺失");
            }
            return !reviews.isEmpty();
        } catch (RuntimeException e) {
            if (isCaptcha(e)) {
                throw e;
            }
            throw new IllegalStateException("无法确认是否已评，跳过提交", e);
        }
    }





    /**
     * 先复用会话，能不登录就不登录。
     * 顺序：现成的 access_token 还能用 → 用 refresh_token 换一个 → 都不行返回空，交给调用方登录。
     */
    // ==================== 会话复用与刷新 ====================

    private String reuseSession(WatchaSession session, boolean browser) {
        if (!session.hasAccess() && !session.hasRefresh()) {
            return "";
        }
        String age = session.ageHours() >= 0 ? session.ageHours() + " 小时前" : "未知时间";
        if (session.hasAccess()) {
            // 会话文件里的令牌是上一次运行签发的，正常已经过期（15 分钟寿命）。
            // 先过 freshenIfNeeded 换一个再探活：直接用旧令牌探测必然 401，
            // 而且换到的令牌必须接着用——早期写法在这里返回的是 session.accessToken()，
            // 换令牌等于白换，2026-12-13 那轮签到失败就是这么来的（浏览器自检 401 → 全天 401）。
            String token = freshenIfNeeded(session.accessToken());
            if (StrUtil.isNotBlank(token) && tokenAlive(token)) {
                System.out.println("[观猹] 复用会话（" + age + "保存），不重新登录");
                return attachBrowser(browser, token, session.refreshToken());
            }
        }
        if (session.hasRefresh()) {
            String fresh = refreshAccessToken(session.refreshToken());
            if (StrUtil.isNotBlank(fresh)) {
                adoptToken(fresh, session.refreshToken());
                System.out.println("[观猹] 用 refresh_token 换了新令牌，不重新登录");
                return attachBrowser(browser, fresh, session.refreshToken());
            }
        }
        System.out.println("[观猹] 会话已失效，需要重新登录");
        return "";
    }

    /** 浏览器模式下把缓存令牌灌进 localStorage，页面就是已登录状态。 */
    private String attachBrowser(boolean browser, String accessToken, String refreshToken) {
        if (!browser) {
            return accessToken;
        }
        try {
            browserTransport = WatchaBrowserTransport.open(baseUrl, browserProfile());
            browserTransport.injectTokens(accessToken, refreshToken);
            // 复用会话时也要自检一次：注入成功不代表浏览器里真的能读到数据
            WatchaBrowserTransport.Result probe = browserTransport.get("/api/v2/users/me", accessToken);
            System.out.println("[观猹] 浏览器通道自检：" + (probe.ok() ? "通过" : "失败 " + probe.describe()));
            if (!probe.ok()) {
                browserTransport.close();
                browserTransport = null;
            }
            return accessToken;
        } catch (Exception e) {
            System.out.println("[观猹] 浏览器启动失败，回退 HTTP：" + safeMessage(e.getMessage()));
            browserTransport = null;
            return accessToken;
        }
    }

    /** 令牌还有效吗：能读到自己资料就算有效。 */
    private boolean tokenAlive(String token) {
        try {
            requestData(authorized(HttpRequest.get(userUrl), token).execute(), "校验令牌");
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 用 refresh_token 换新令牌。 */
    private String refreshAccessToken(String refreshToken) {
        try {
            JSONObject data = requestData(HttpRequest.post(baseUrl + "/api/v2/auth/access-token")
                    .headerMap(headers(), true)
                    .disableCookie()
                    .body(JSONUtil.createObj().set("refresh_token", refreshToken).toString())
                    .timeout(REQUEST_TIMEOUT)
                    .execute(), "刷新令牌");
            return StrUtil.blankToDefault(data.getStr("access_token"), "");
        } catch (Exception e) {
            System.out.println("[观猹] 刷新令牌失败：" + safeMessage(e.getMessage()));
            return "";
        }
    }

    /** 浏览器资料目录放在 state 下，容器重建也保留。 */
    private String browserProfile() {
        return new File(stateDir, "watcha-browser").getPath();
    }

    /** 账号自己的节奏偏移，避免多个账号同一天发同一天歇。 */
    private int accountWeekSeed() {
        String account = environment == null ? "" : StrUtil.nullToEmpty(environment.get(USERNAME_KEY));
        return Math.abs(account.hashCode()) % 997;
    }

    /** 静默周概率：先看新键，再兼容旧的 SKIP_RATE。 */
    private double quietWeekRate() {
        if (StrUtil.isNotBlank(environment.get(QUIET_WEEK_KEY))) {
            return doubleOption(QUIET_WEEK_KEY, 0.3);
        }
        return doubleOption(REVIEW_SKIP_KEY, 0.3);
    }

    private double doubleOption(String key, double fallback) {
        String value = StrUtil.trimToEmpty(environment.get(key));
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            double parsed = Double.parseDouble(value);
            return parsed < 0 ? 0 : (parsed > 1 ? 1 : parsed);
        } catch (NumberFormatException e) {
            System.out.println("[观猹] " + key + " 不是数字，按默认值 " + fallback + " 处理");
            return fallback;
        }
    }

    private int intOption(String key, int fallback) {
        String value = StrUtil.trimToEmpty(environment.get(key));
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            return Math.max(0, Integer.parseInt(value));
        } catch (NumberFormatException e) {
            System.out.println("[观猹] " + key + " 不是数字，按默认值 " + fallback + " 处理");
            return fallback;
        }
    }

    private void publishPosts(JSONObject items, String token, QuestRun run) {
        JSONObject quest = items.getJSONObject("weekly.posting");
        if (quest == null) {
            run.block.addLine("本周帖子：已跳过");
            run.block.addLine("原因：任务进度里没有每周发帖");
            return;
        }
        if (isClosed(quest.getStr("status"))) {
            run.block.addLine("本周帖子：已跳过");
            run.block.addLine("原因：本周发帖暂不可用");
            return;
        }
        int count = numberValue(quest.getJSONObject("state"), "count");
        if (count >= WEEKLY_TIERS) {
            // 「3/3」看不出好坏，直接说完成。
            run.block.addLine("本周帖子：已完成 " + WEEKLY_TIERS + "/" + WEEKLY_TIERS);
            return;
        }
        LocalDate today = LocalDate.now(Clock.SHANGHAI);
        // 节奏必须排在挑产品之前：以前「没到 3/3 就每天发一篇」，每周前三天就把配额打满，
        // 周一到周三各一篇、后四天没有，比任何文案特征都更像脚本。
        boolean forced = optionEnabled(POST_FORCE_KEY, run.block);
        WatchaReviewPlan.PostRhythm rhythm = WatchaReviewPlan.postRhythmOn(today,
                postQuietWeekRate(), postWeekSeed());
        // 节奏抽到的配额是本机认为「这周该发几篇」。站点 count 有审核延迟，
        // 只看 count < 3 会让配额 2 的周也发到 3 篇，所以两个上限取小。
        int budget = forced ? WEEKLY_TIERS : Math.min(WEEKLY_TIERS, rhythm.quota);
        if (!forced && count >= budget) {
            run.block.addLine("本周帖子：本周已写满（非故障）");
            run.block.addLine("原因：", "已完成 " + count + "/" + WEEKLY_TIERS
                    + "，本周节奏只排了 " + rhythm.quota + " 篇");
            return;
        }
        if (!forced && !rhythm.today) {
            run.block.addLine("本周帖子：今天不写（非故障）");
            run.block.addLine("原因：", "节奏模型排的空档，" + rhythm.describe()
                    + "，本周已完成 " + count + "/" + WEEKLY_TIERS);
            System.out.println("[观猹] 今日发帖跳过（节奏模型：" + rhythm.describe() + "）");
            return;
        }
        List<JSONObject> posts;
        try {
            posts = loadRecentPosts(token);
        } catch (RuntimeException e) {
            // 读不到自己的帖子就没法判断今天发没发过、发到过哪个产品；宁可少发也不重复。
            // 但不能说成「今日已发过」——那是没发生过的事，会把排查方向带偏。
            System.out.println("[观猹] 无法确认今日是否已发帖：" + safeMessage(e.getMessage()));
            posts = null;
        }
        if (posts == null) {
            markPartial();
            run.block.addLine("本周帖子：已跳过");
            run.block.addLine("原因：", "读不到自己的帖子列表，无法确认今天是否已发过");
            return;
        }
        for (JSONObject post : posts) {
            String createdAt = post == null ? null : post.getStr("create_at");
            if (createdAt != null && sameDayShanghai(createdAt, today)) {
                System.out.println("[观猹] 今日已发过帖子：" + sanitize(StrUtil.nullToEmpty(post.getStr("title"))));
                run.block.addLine("本周帖子：今日已发过（非故障）");
                run.block.addLine("本周进度：", count + "/" + WEEKLY_TIERS);
                return;
            }
        }
        // 同一产品短期内不重复发帖：11-30 Pavo、12-01 妙呀、12-02 妙呀 那次就是推荐位没变、
        // 每次都挑中列表里第一个，连着两天在同一个产品下发帖。
        Set<Integer> recent = recentlyPostedProductIds(posts, today, postRepeatDays());
        if (run.reviewedProductId > 0) {
            // 今天刚在这个产品下写过猹评，再发一篇帖就是同一产品一天两次。
            recent.add(run.reviewedProductId);
        }
        Set<Integer> ids = recommendedIds(items.getJSONObject("daily.product_review"));
        LoadedProduct target = null;
        boolean skippedForRepeat = false;
        for (int id : ids) {
            // 先在本地判重再发请求：刚发过的产品没必要为它多打一次接口。
            if (recent.contains(id)) {
                skippedForRepeat = true;
                continue;
            }
            LoadedProduct product = loadProduct(token, id, run);
            if (WatchaAiCopywriter.findAnchors(product.description).size() >= 2) {
                target = product;
                break;
            }
        }
        if (target == null) {
            run.block.addLine("本周帖子：已跳过");
            run.block.addLine("原因：", ids.isEmpty() ? "没有今日推荐"
                    : skippedForRepeat ? "今日推荐产品最近已经发过帖" : "推荐产品介绍太短，写不出有依据的内容");
            return;
        }
        pause.betweenActions();
        WatchaAiCopywriter.DraftResult draft = copywriter.writePost(
                target.name, target.slogan, target.categories, target.description, count);
        if (!draft.ok()) {
            markPartial();
            run.block.addLine("本周帖子：已跳过");
            run.block.addLine("原因：", safeMessage(draft.failure));
            return;
        }
        JSONObject body = JSONUtil.createObj()
                .set("product_id", target.id)
                .set("topic_ids", new JSONArray())
                .set("title", draft.title)
                .set("content", WatchaDocuments.document(draft.paragraphs))
                .set("images", "");
        requestData(authorized(HttpRequest.post(baseUrl + "/api/v2/discuss/posts"), token)
                .body(body.toString())
                .execute(), "发布帖子");
        run.published = true;
        run.block.addLine("本周帖子：已发布（" + (count + 1) + "/" + WEEKLY_TIERS + "）");
        run.block.addLine("标题：", sanitize(draft.title));
        System.out.println("[观猹] 已发布帖子：" + sanitize(draft.title));
    }

    /**
     * 读取本人已发布的帖子列表。读不到时抛异常，由调用方决定是否保守放弃，
     * 不在这里返回 true/false 猜——「读不到」和「今天没发过」是两件事。
     */
    private List<JSONObject> loadRecentPosts(String token) {
        String userId = loadUserId(token);
        if (StrUtil.isBlank(userId)) {
            return null;
        }
        JSONObject data = requestData(authorized(HttpRequest.get(
                baseUrl + "/api/v2/users/" + encode(userId) + "/posts?limit=20"), token)
                .execute(), "读取我的帖子");
        JSONArray posts = data.getJSONArray("items");
        if (posts == null || (posts.isEmpty() && data.getInt("count", 0) > 0)) {
            return null;
        }
        List<JSONObject> items = new ArrayList<JSONObject>();
        for (int index = 0; index < posts.size(); index++) {
            JSONObject post = posts.getJSONObject(index);
            if (post == null || postDay(post.getStr("create_at")) == null) {
                return null;
            }
            items.add(post);
        }
        return items;
    }

    /**
     * 最近 {@code days} 天内已经发过帖的产品 id。
     * <p>
     * 站点的帖子列表带 {@code product_id}，据此排除掉刚写过的产品。
     * 时间读不出来时按「刚发过」处理：宁可少发一篇，也不要在同一个产品下连发两条。
     */
    static Set<Integer> recentlyPostedProductIds(List<JSONObject> posts, LocalDate today, int days) {
        Set<Integer> ids = new HashSet<Integer>();
        if (posts == null || today == null || days <= 0) {
            return ids;
        }
        LocalDate limit = today.minusDays(days);
        for (JSONObject post : posts) {
            if (post == null) {
                continue;
            }
            int productId = numberValue(post, "product_id");
            if (productId <= 0) {
                continue;
            }
            String createdAt = post.getStr("create_at");
            if (StrUtil.isBlank(createdAt)) {
                ids.add(productId);
                continue;
            }
            try {
                LocalDate posted = Instant.parse(createdAt.trim()).atZone(Clock.SHANGHAI).toLocalDate();
                if (!posted.isBefore(limit)) {
                    ids.add(productId);
                }
            } catch (DateTimeParseException e) {
                ids.add(productId);
            }
        }
        return ids;
    }

    /** 帖子「本周不写」的概率。 */
    private double postQuietWeekRate() {
        return doubleOption(POST_QUIET_WEEK_KEY, 0.4);
    }

    /** 帖子重复冷却天数。 */
    private int postRepeatDays() {
        return Math.max(0, intOption(POST_REPEAT_DAYS_KEY, 7));
    }

    /**
     * 帖子有自己的节奏种子：和猹评共用同一个偏移会让「写帖子的那周刚好也是写猹评的那周」，
     * 两个动作叠在一起反而更规律。
     */
    private int postWeekSeed() {
        return accountWeekSeed() * 7 + 131;
    }

    private String loadUserId(String token) {
        JSONObject me = requestData(authorized(HttpRequest.get(baseUrl + "/api/v2/users/me"), token)
                .execute(), "读取用户信息");
        long id = longValue(me, "id");
        return id > 0 ? String.valueOf(id) : null;
    }

    static boolean sameDayShanghai(String createdAt, LocalDate day) {
        return day != null && day.equals(postDay(createdAt));
    }

    private static LocalDate postDay(String createdAt) {
        if (StrUtil.isBlank(createdAt)) {
            return null;
        }
        String text = createdAt.trim().replace(' ', 'T');
        try {
            return Instant.parse(text).atZone(Clock.SHANGHAI).toLocalDate();
        } catch (DateTimeParseException e) {
            // 历史帖子有不带时区的北京时间。
            try {
                return java.time.LocalDateTime.parse(text).toLocalDate();
            } catch (DateTimeParseException ignored) {
                return null;
            }
        }
    }

    static Set<Integer> recommendedIds(JSONObject daily) {
        Set<Integer> ids = new LinkedHashSet<>();
        JSONObject state = daily == null ? null : daily.getJSONObject("state");
        JSONArray products = state == null ? null : state.getJSONArray("product_ids");
        if (products != null) {
            for (Object value : products) {
                int id = intValue(value);
                if (id > 0) {
                    ids.add(id);
                }
            }
        }
        return ids;
    }

    private LoadedProduct loadProduct(String token, int id, QuestRun run) {
        LoadedProduct cached = run.products.get(id);
        if (cached != null) {
            return cached;
        }
        JSONObject product = requestData(authorized(HttpRequest.get(baseUrl + "/api/v2/products/" + id), token)
                .execute(), "读取推荐产品");
        LoadedProduct loaded = new LoadedProduct(id,
                StrUtil.blankToDefault(product.getStr("name"), "推荐产品 #" + id),
                StrUtil.nullToEmpty(product.getStr("slogan")), categoryText(product),
                WatchaAiCopywriter.limit(WatchaAiCopywriter.plainText(product.get("description"))),
                StrUtil.nullToEmpty(product.getStr("website_url")),
                StrUtil.nullToEmpty(product.getStr("image_url")));
        run.products.put(id, loaded);
        return loaded;
    }

    static boolean reviewFinished(JSONObject quest) {
        String status = quest.getStr("status");
        return boolValue(quest.getJSONObject("state"), "reviewed")
                || "completed".equals(status)
                || "claimable".equals(status);
    }

    /** 站内正常显示的猹评。折叠后站点把它改成 2，公开列表里就查不到了。 */
    static final int REVIEW_STATUS_NORMAL = 1;
    /** 审核后被折叠的猹评。{@code is_deleted} 仍然是 false，只有这个字段会变。 */
    static final int REVIEW_STATUS_FOLDED = 2;

    /**
     * 这条猹评在站内还看得见吗。
     * <p>
     * 不能只看 {@code is_deleted}：被折叠的猹评这个字段仍是 false，只有 {@code status}
     * 从 1 变成 2，产品页的公开列表里也查不到。2026-12-05 实测：五条 status=2 的历史猹评
     * 全部在公开列表消失，而本地台账一条都没判出来，strikes 从上线起一直是 0——
     * 安全阀接错了字段，等于没有。
     * <p>
     * 字段缺失时按「还在」处理：老版本响应没有这个字段，缺字段就判消失会把历史条目
     * 一次性全算成违规，直接熔断 7 天。
     */
    static boolean visibleReview(JSONObject item) {
        if (item == null) {
            return false;
        }
        if (boolValue(item, "is_deleted")) {
            return false;
        }
        if (item.get("status") == null) {
            return true;
        }
        return numberValue(item, "status") != REVIEW_STATUS_FOLDED;
    }

    /** 这条猹评是否被站点明确折叠（{@code status} 变成 2，但记录还在接口里）。 */
    static boolean isFoldedReview(JSONObject item) {
        if (item == null || boolValue(item, "is_deleted") || item.get("status") == null) {
            return false;
        }
        return numberValue(item, "status") == REVIEW_STATUS_FOLDED;
    }

    static boolean isClosed(String status) {
        return "paused".equals(status) || "expired".equals(status) || "locked".equals(status);
    }

    private static boolean isCaptcha(RuntimeException exception) {
        return safeMessage(exception.getMessage()).contains("验证码");
    }

    private String questUrl(long questId, String suffix) {
        return baseUrl + "/api/v2/quests/" + questId + suffix;
    }

    static JSONObject claimBody(JSONObject quest) {
        JSONObject body = JSONUtil.createObj();
        long instanceId = longValue(quest, "quest_instance_id");
        if (instanceId > 0) {
            body.set("instance_id", instanceId);
        }
        return body;
    }


    static String categoryText(JSONObject product) {
        JSONArray categories = product.getJSONArray("categories");
        if (categories == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < categories.size(); index++) {
            JSONObject category = categories.getJSONObject(index);
            if (category == null || StrUtil.isBlank(category.getStr("name"))) {
                continue;
            }
            if (text.length() > 0) {
                text.append('、');
            }
            text.append(category.getStr("name").trim());
        }
        return text.toString();
    }

    private static String encode(String value) {
        return TextUtil.encode(value);
    }

    private String login(String username, String password) {
        JSONObject body = JSONUtil.createObj()
                .set("account", username)
                .set("password", password);
        JSONObject data = requestData(HttpRequest.post(loginUrl)
                .headerMap(headers(), true)
                .disableCookie()
                .body(body.toString())
                .timeout(REQUEST_TIMEOUT)
                .execute(), "登录");
        String token = data.getStr("access_token");
        if (StrUtil.isBlank(token)) {
            throw new IllegalStateException("登录响应缺少访问令牌");
        }
        // 登录响应里同时给 refresh_token（30 天），存下来以后就不用每天送密码了
        httpRefreshToken = StrUtil.blankToDefault(data.getStr("refresh_token"), "");
        return token;
    }

    private String loadDisplayName(String token) {
        try {
            JSONObject user = requestData(authorized(HttpRequest.get(userUrl), token).execute(), "获取用户信息");
            String nickname = user.getStr("nickname");
            if (StrUtil.isNotBlank(nickname)) {
                return nickname;
            }
            String username = user.getStr("username");
            return StrUtil.isBlank(username) ? null : username;
        } catch (Exception e) {
            System.err.println("[观猹] 获取用户信息失败：" + safeMessage(e.getMessage()));
            return null;
        }
    }

    private Integer loadGuazi(String token) {
        try {
            JSONObject data = requestData(authorized(HttpRequest.get(balancesUrl), token).execute(), "获取瓜子");
            JSONArray balances = data.getJSONArray("balances");
            if (balances == null) {
                return null;
            }
            for (int index = 0; index < balances.size(); index++) {
                JSONObject balance = balances.getJSONObject(index);
                if (balance != null && GUAZI_NAME.equals(balance.getStr("promotion_name"))) {
                    return numberValue(balance, "amount");
                }
            }
            return null;
        } catch (Exception e) {
            System.err.println("[观猹] 获取瓜子失败：" + safeMessage(e.getMessage()));
            return null;
        }
    }

    // ==================== 请求与鉴权 ====================

    private HttpRequest authorized(HttpRequest request, String token) {
        return authorized(request, token, "/quest");
    }

    private HttpRequest authorized(HttpRequest request, String token, String referer) {
        // 所有鉴权请求都从这里过：令牌快过期就先换新的，调用方拿的是旧值也不影响。
        String effective = freshenIfNeeded(token);
        Map<String, String> headers = headers(referer);
        headers.put("Authorization", "Bearer " + effective);
        // 浏览器发 GET 时不带 Content-Type，也不带 Origin，跟着一起去掉，别让请求头像被拼出来的
        if (!sendsBody(request)) {
            headers.remove("Content-Type");
            headers.remove("Origin");
        }
        requireRunning();
        return request.headerMap(headers, true).disableCookie().timeout((int) Math.min(REQUEST_TIMEOUT, Math.max(1, remainingMillis())));
    }

    /**
     * 令牌快过期就用 refresh_token 换一个，返回可用的令牌。
     * <p>
     * 站点给的 access_token 只有 15 分钟。原来的写法是「签到前拿一次令牌，之后一路用到底」，
     * 而猹评要等 0~25 分钟随机延迟、回评再等 0~8 分钟，签到与提交之间还夹着 AI 生成和页面采集：
     * 延迟一旦超过 15 分钟，提交必然是 401「用户未登录或令牌无效」，签到成功也白搭。
     * 2026-12-12 那条失败就是这么来的（令牌 09:12:18 签发、09:27:18 过期，实际提交在 09:36）。
     * <p>
     * 换令牌不会轮换 refresh_token（实测响应里的值与原值相同），所以可以反复换，
     * 也不会因为「换过一次」让本地缓存的 refresh_token 失效。
     *
     * @return 可用的令牌；换不到时原样返回，交给服务端裁定
     */
    private String freshenIfNeeded(String token) {
        // 经鉴权接口明确拒绝并换新后，后续调用仍可能传入原始令牌。
        if (StrUtil.isNotBlank(activeToken)) {
            token = activeToken;
        }
        long expiresAt = WatchaSession.expiresAt(token);
        if (expiresAt <= 0) {
            // 解不出 exp（不是三段式 JWT）：不擅自换令牌，免得把正常令牌换坏。
            return token;
        }
        long nowSeconds = System.currentTimeMillis() / 1000L;
        if (expiresAt - TOKEN_REFRESH_MARGIN_SECONDS > nowSeconds) {
            return token;
        }
        // 短效令牌可能本身就没有 120 秒有效期，避免每个请求都重复刷新。
        if (nowSeconds - lastRefreshAtSeconds < REFRESH_MIN_INTERVAL_SECONDS) {
            return token;
        }
        String refresh = currentRefreshToken();
        if (StrUtil.isBlank(refresh)) {
            return token;
        }
        String fresh = refreshAccessToken(refresh);
        if (StrUtil.isBlank(fresh)) {
            return token;
        }
        lastRefreshAtSeconds = nowSeconds;
        adoptToken(fresh, refresh);
        return fresh;
    }

    /** 记住新令牌：内存、会话文件、浏览器 localStorage 三处一起更新。 */
    private void adoptToken(String accessToken, String refreshToken) {
        activeToken = accessToken;
        WatchaSession.of(accessToken, refreshToken).save(sessionFile);
        if (browserTransport != null) {
            // 浏览器通道把令牌放在 localStorage 里，换了必须同步进去，否则页面里还是旧令牌。
            browserTransport.injectTokens(accessToken, refreshToken);
        }
    }

    /**
     * 本轮可用的 refresh_token：登录拿到的优先，其次用会话文件里的。
     */
    private String currentRefreshToken() {
        if (StrUtil.isNotBlank(httpRefreshToken)) {
            return httpRefreshToken;
        }
        return StrUtil.nullToEmpty(cachedRefreshToken);
    }

    private void rememberRefreshToken(String refreshToken) {
        if (StrUtil.isNotBlank(refreshToken)) {
            cachedRefreshToken = refreshToken.trim();
        }
    }

    static boolean sendsBody(HttpRequest request) {
        if (request == null || request.getMethod() == null) {
            return false;
        }
        String method = request.getMethod().name();
        return "POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method);
    }

    /**
     * 解析响应里的 data 字段，并在读完之后关闭响应。
     * <p>
     * {@code HttpResponse} 持有底层连接，不关会让连接池慢慢耗尽——长时间运行的容器里
     * 表现为「跑到一半突然所有请求都超时」，而且看不出和哪次请求有关。
     * 这里统一在 finally 关掉，调用方不必每处都写 try-with-resources。
     */
    private JSONObject requestData(HttpResponse response, String action) {
        try {
            JSONObject payload = toJSON(response.body());
            if (payload == null) {
                throw new IllegalStateException(action + "失败：服务返回了无效数据");
            }
            int httpStatus = response.getStatus();
            Integer statusCode = payload.getInt("statusCode");
            if (httpStatus == 449 || (statusCode != null && statusCode == 449)) {
                throw new IllegalStateException(action + "失败：需要完成验证码");
            }
            if (httpStatus < 200 || httpStatus >= 300 || (statusCode != null && statusCode != 200)) {
                throw new IllegalStateException(action + "失败：" + safeMessage(payload.getStr("message")));
            }
            JSONObject data = payload.getJSONObject("data");
            return data == null ? JSONUtil.createObj() : data;
        } finally {
            closeQuietly(response);
        }
    }

    /** 关掉响应；关闭本身失败不该盖住业务异常。 */
    private static void closeQuietly(HttpResponse response) {
        if (response == null) {
            return;
        }
        try {
            response.close();
        } catch (Exception e) {
            System.out.println("[观猹] 关闭响应失败：" + safeMessage(e.getMessage()));
        }
    }

    private Map<String, String> headers() {
        return headers("/quest");
    }

    /**
     * 按动作给 Referer。真实浏览器是在哪个页面点的按钮就从哪个页面带 Referer，
     * 全部写成 /quest 反而是个破绽：猹评是在产品页提交的。
     */
    private Map<String, String> headers(String path) {
        Map<String, String> headers = commonHeaders();
        String referer = StrUtil.isBlank(path) ? "/quest" : path;
        headers.put("Origin", DEFAULT_BASE_URL);
        headers.put("Referer", DEFAULT_BASE_URL + referer);
        if (browserTransport != null) {
            // 浏览器模式下，剩下的 HTTP 请求也要和浏览器同一套 UA，否则同一个账号两个指纹打架
            headers.put("User-Agent", browserTransport.userAgent());
            headers.put("sec-ch-ua", browserTransport.brandsHeader());
            headers.put("sec-ch-ua-mobile", "?0");
            headers.put("sec-ch-ua-platform", "\"Linux\"");
        }
        return headers;
    }

    // ==================== 工具 ====================

    static boolean boolValue(JSONObject object, String key) {
        if (object == null) {
            return false;
        }
        Object value = object.get(key);
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue() != 0;
        }
        if (value == null) {
            return false;
        }
        String text = String.valueOf(value);
        return "true".equalsIgnoreCase(text) || "1".equals(text);
    }

    static int numberValue(JSONObject object, String key) {
        return intValue(object == null ? null : object.get(key));
    }

    static int intValue(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value == null) {
            return 0;
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static long longValue(JSONObject object, String key) {
        if (object == null || object.get(key) == null) {
            return 0L;
        }
        Object value = object.get(key);
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    static String sanitize(String value) {
        String text = value.replaceAll("[\\r\\n<>]+", " ").trim();
        return text.length() > 100 ? text.substring(0, 100) + "..." : text;
    }

    private static String safeMessage(String message) {
        String value = StrUtil.blankToDefault(message, "未知错误").replaceAll("[\\r\\n]+", " ");
        return value.length() > 160 ? value.substring(0, 160) + "..." : value;
    }

    private static String trimTrailingSlash(String value) {
        // 空值回落默认站点是这个站点特有的语义，工具类不做这种猜测。
        return StrUtil.isBlank(value) ? DEFAULT_BASE_URL : TextUtil.trimTrailingSlash(value);
    }

    private static final class QuestRun {
        private final MessageBlock block = new MessageBlock();
        private final Map<Integer, LoadedProduct> products = new HashMap<>();
        private boolean published;
        /** 今天评过的产品，回评优先落在同一个产品下面，才像同一个人刚用过。 */
        private int reviewedProductId;
        /** 今天试用的记录，回评时能带上自己那次的具体情况。 */
        private String trialSummary = "";
    }

    private static final class ReplyTarget {
        private final long id;
        private final String text;
        private final String author;
        private final String productName;

        private ReplyTarget(long id, String text, String author, String productName) {
            this.id = id;
            this.text = text;
            this.author = author;
            this.productName = productName;
        }
    }

    private static final class CheckInReport {
        private final String displayName;
        private final int streak;
        private final String result;
        private final Integer reward;

        private CheckInReport(String displayName, int streak, String result, Integer reward) {
            this.displayName = displayName;
            this.streak = streak;
            this.result = result;
            this.reward = reward;
        }
    }

    private static final class LoadedProduct {
        private final int id;
        private final String name;
        private final String slogan;
        private final String categories;
        private final String description;
        /** 官网地址，用来真打开一次采集试用事实。 */
        private final String websiteUrl;
        /** 产品封面，猹评按计划配图时直接用站点自己的图，不额外上传。 */
        private final String imageUrl;

        private LoadedProduct(int id, String name, String slogan, String categories, String description,
                              String websiteUrl, String imageUrl) {
            this.id = id;
            this.name = name;
            this.slogan = slogan;
            this.categories = categories;
            this.description = description;
            this.websiteUrl = websiteUrl;
            this.imageUrl = imageUrl;
        }
    }
}
