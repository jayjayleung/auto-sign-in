package org.jayjay.autosignin.task;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.util.MessageRenderer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class WatchaCheckInTaskTest {

    private HttpServer server;
    private java.io.File stateDir;
    private String baseUrl;
    private final AtomicInteger checkInRequests = new AtomicInteger();
    private final AtomicInteger balanceRequests = new AtomicInteger();
    private final AtomicReference<String> balanceAuth = new AtomicReference<>();
    private final AtomicInteger claimedGuazi = new AtomicInteger();
    private volatile boolean balanceFailsAfterFirst;
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<String> loginBody = new AtomicReference<>();
    private volatile boolean checkedIn;
    private volatile int loginStatus = 200;
    private volatile String loginMessage = "";
    private volatile boolean questServerEnabled;
    private volatile boolean product7Reviewed;
    private volatile boolean creditPublishedReview;
    private volatile boolean dailyClaimed;
    private volatile boolean dailyReceivable;
    private volatile boolean dailyReceived;
    /** 和线上一致：任务没接取前站点不给 product_ids，接取后才有。 */
    private volatile boolean productIdsOnlyAfterReceive;
    private volatile boolean reviewItemClaimed;
    private volatile boolean postingClaimed;
    private volatile boolean thinProducts;
    private volatile boolean myReviewExists;
    private volatile boolean delayReviewVisibility;
    private volatile boolean omitReviewId;
    private volatile int weeklyPostCount;
    private volatile boolean postProgressLags;
    private volatile int pendingPosts;
    /** 非空时，发布猹评的接口返回这条 message 和对应状态码，模拟站点处罚。 */
    private volatile String reviewRejectMessage = "";
    /** 领奖接口是否一律返 500，用来验证「领奖失败要如实写进通知」。 */
    private volatile boolean claimFails;
    /** 第几次之后的任务进度读取开始失败（0 表示不失败）。 */
    private volatile int questFetchFailAfter;
    /** 产品页是否有别人写的猹评，用来走通「偶发回评」。 */
    private volatile boolean replyTargetExists;
    private final AtomicInteger replyPosts = new AtomicInteger();
    private final AtomicReference<String> replyBody = new AtomicReference<>();
    /** 非空时，站内通知接口返回一条正文与它相同的警告推送。 */
    private volatile String warningNotice = "";
    /** 警告推送的时间。默认取「一小时前」，不能用固定日期：停写期只有 7 天，写死的日期过几天就失效。 */
    private volatile String warningCreatedAt = defaultWarningCreatedAt();

    /**
     * 默认的警告时间：真实时刻减一小时。
     * <p>
     * 以前写死 {@code 2026-12-03}（线上那条的真实时刻），但停写期是从警告时间起算 7 天，
     * 到了 12-10 之后这条「警告期内」的用例就自己变成了「警告已过期」，断言全线变红。
     * 教训与 {@code RunHistory.record()} 那批测试相同：经过真实时钟的断言必须用相对日期。
     */
    private static String defaultWarningCreatedAt() {
        return java.time.Instant.now().minusSeconds(3600).toString();
    }

    /**
     * 一个「属于今天（上海时区）」的过去时刻，用于构造站点处罚/警告的 since。
     * <p>
     * 不能直接写 {@code now - 1 小时}：凌晨 0 点刚过时它会落到昨天，
     * 而 {@code WatchaRestriction.recordedToday()} 按日期比较，于是「禁言首日」的用例
     * 走了「后续日子只给一行倒计时」的分支，断言 {@code 已被监猹委禁言} 就找不到。
     * 这类失败只在零点后一小时内复现，很难复现也很难查。
     *
     * @return 今天 00:00 与「一小时前」中较晚的那个，保证落在今天以内
     */
    private static String sinceEarlierToday() {
        java.time.Instant anHourAgo = java.time.Instant.now().minusSeconds(3600);
        java.time.Instant startOfToday = java.time.LocalDate.now(org.jayjay.autosignin.util.Clock.SHANGHAI)
                .atStartOfDay(org.jayjay.autosignin.util.Clock.SHANGHAI).toInstant();
        return (anHourAgo.isAfter(startOfToday) ? anHourAgo : startOfToday).toString();
    }
    private volatile int notificationStatus = 200;
    private final AtomicInteger notificationRequests = new AtomicInteger();
    private volatile String aiMode = "ok";
    private volatile boolean postedToday;
    private volatile boolean postedYesterday;
    private volatile boolean userPostsFail;
    /** 历史帖子挂的产品 id，用来验证「同一产品短期内不重复发帖」。 */
    private volatile int postedProductId;
    private int[] productIds = new int[]{7, 8};
    private final AtomicInteger pauses = new AtomicInteger();
    private final AtomicInteger aiRequests = new AtomicInteger();
    private final AtomicInteger searchRequests = new AtomicInteger();
    private final AtomicInteger nativeSearchRequests = new AtomicInteger();
    private final List<String> searchQueries = Collections.synchronizedList(new ArrayList<String>());
    private volatile boolean searchFails;
    private final AtomicInteger questFetches = new AtomicInteger();
    private final AtomicInteger reviewRequests = new AtomicInteger();
    private final AtomicInteger reviewPosts = new AtomicInteger();
    /** refresh_token 换令牌被调用了几次。 */
    private final AtomicInteger refreshRequests = new AtomicInteger();
    /** 每次换令牌的请求体，用来核对带的是不是 refresh_token。 */
    private final List<String> refreshBodies = Collections.synchronizedList(new ArrayList<String>());
    /** 为真时换令牌接口返回 401，模拟 refresh_token 也失效。 */
    private volatile boolean refreshFail;
    /** 已经签发过几个 access_token，用来确认「换过」而不是「一直用同一个」。 */
    private final AtomicInteger tokenIssued = new AtomicInteger();
    /** 提交猹评时实际带的 Authorization，用来核对换令牌后用的确实是新值。 */
    private final AtomicReference<String> reviewAuth = new AtomicReference<>();
    /** 为真时，带已过期 JWT 的提交返回 401「用户未登录或令牌无效」，与线上语义一致。 */
    private volatile boolean rejectExpiredJwt;
    /**
     * 登录/换令牌时签发的 access_token 寿命（秒）。
     * <p>
     * 小于等于 0 时沿用原来的非 JWT 字面量 token（既有用例都靠它，行为不变）；
     * 给正数就签发一个真的 JWT，用来验证「令牌快过期时提交前会自动换新的」。
     */
    private volatile int accessTokenTtlSeconds = 0;
    /** 换令牌接口签发的新令牌寿命（秒）；默认两小时，足够跑完一轮。 */
    private volatile int refreshedTokenTtlSeconds = 7200;
    /** 还要拒收几次猹评提交（无条件 401），用来验证「401 后换令牌重试一次」。 */
    private final AtomicInteger rejectReviewPosts = new AtomicInteger();
    private final AtomicInteger mirrorCalls = new AtomicInteger();
    private final AtomicReference<String> reviewBody = new AtomicReference<>();
    private final AtomicInteger discussRequests = new AtomicInteger();
    private final AtomicInteger receiveRequests = new AtomicInteger();
    private final AtomicReference<String> aiAuthorization = new AtomicReference<>();
    private final AtomicReference<String> discussBody = new AtomicReference<>();
    private final List<String> aiBodies = Collections.synchronizedList(new ArrayList<String>());
    private final List<String> claimBodies = Collections.synchronizedList(new ArrayList<String>());
    private final List<String> claimPaths = Collections.synchronizedList(new ArrayList<String>());

    @Before
    public void setUp() throws IOException {
        stateDir = java.nio.file.Files.createTempDirectory("watcha-test-state").toFile();
        stateDir.deleteOnExit();
        stateDir = java.nio.file.Files.createDirectories(new WatchaState(stateDir.toPath(),
                java.util.Map.of("WATCHA_USERNAME", "user@example.com")).directory()).toFile();
        checkInRequests.set(0);
        balanceRequests.set(0);
        claimedGuazi.set(0);
        balanceFailsAfterFirst = false;
        authorization.set(null);
        loginBody.set(null);
        checkedIn = false;
        loginStatus = 200;
        loginMessage = "";
        questServerEnabled = false;
        product7Reviewed = false;
        dailyClaimed = false;
        dailyReceivable = false;
        dailyReceived = false;
        productIdsOnlyAfterReceive = false;
        reviewItemClaimed = false;
        postingClaimed = false;
        thinProducts = false;
        weeklyPostCount = 0;
        postProgressLags = false;
        pendingPosts = 0;
        reviewRejectMessage = "";
        claimFails = false;
        questFetchFailAfter = 0;
        replyTargetExists = false;
        replyPosts.set(0);
        replyBody.set(null);
        warningNotice = "";
        warningCreatedAt = defaultWarningCreatedAt();
        notificationStatus = 200;
        notificationRequests.set(0);
        aiMode = "ok";
        reviewPosts.set(0);
        reviewRequests.set(0);
        refreshRequests.set(0);
        refreshBodies.clear();
        refreshFail = false;
        tokenIssued.set(0);
        reviewAuth.set(null);
        rejectExpiredJwt = false;
        accessTokenTtlSeconds = 0;
        refreshedTokenTtlSeconds = 7200;
        rejectReviewPosts.set(0);
        mirrorCalls.set(0);
        reviewBody.set(null);
        myReviewExists = false;
        postedToday = false;
        postedYesterday = false;
        userPostsFail = false;
        postedProductId = 0;
        productIds = new int[]{7, 8};
        pauses.set(0);
        aiRequests.set(0);
        searchRequests.set(0);
        nativeSearchRequests.set(0);
        searchQueries.clear();
        searchFails = false;
        questFetches.set(0);
        reviewRequests.set(0);
        discussRequests.set(0);
        receiveRequests.set(0);
        aiAuthorization.set(null);
        discussBody.set(null);
        aiBodies.clear();
        claimBodies.clear();
        claimPaths.clear();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v2/auth/signin", this::handleLogin);
        server.createContext("/api/v2/auth/access-token", this::handleRefreshToken);
        server.createContext("/api/v2/users/me", this::handleUser);
        server.createContext("/api/v2/checkins/today", this::handleToday);
        server.createContext("/api/v2/checkins", this::handleCheckIn);
        server.createContext("/api/v2/promotions/balances", this::handleBalances);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    public void publishesReviewThatMatchesThePlan() throws Exception {
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        environment.put("WATCHA_REPLY_RATE", "0");
        environment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");

        questTask(environment).run();

        assertEquals("应当只发一条猹评", 1, reviewPosts.get());
        JSONObject body = JSONUtil.parseObj(reviewBody.get());
        JSONArray blocks = body.getJSONObject("content").getJSONArray("content");
        assertTrue("正文至少一段", blocks.size() >= 1);
        for (int index = 0; index < blocks.size(); index++) {
            JSONObject block = blocks.getJSONObject(index);
            assertTrue("只允许 paragraph/heading/blockquote 三种块",
                    Arrays.asList("paragraph", "heading", "blockquote").contains(block.getStr("type")));
        }
        int vote = body.getInt("vote_value", 0);
        assertTrue("投票只能是 1 或 2", vote == 1 || vote == 2);
        String images = body.getStr("images", "");
        assertTrue("图片要么为空，要么是镜像后的站内图：" + images,
                images.isEmpty() || images.startsWith("https://tos.watcha.cn/external-images/"));
        assertTrue("台账要记下这条", new String(java.nio.file.Files.readAllBytes(
                new java.io.File(stateDir, "watcha-review-ledger.json").toPath()), java.nio.charset.StandardCharsets.UTF_8)
                .contains("\"id\":9001"));
    }

    @Test
    public void restDayMessageExplainsRhythmInsteadOfClaimingAllReviewed() {
        // 线上实况：2026-11-30 推送写「推荐产品都已评过」，实际是静默周的休息日。
        // 这里要验的是「休息日说清原因」，但静默周不是「整周不动」而是「只排 0-1 个活跃日」，
        // 所以今天是不是休息日取决于随机抽签——不能假设 QUIET_WEEK_RATE=1 就一定休息
        // （2026-12-06 实测：静默周抽中了那唯一一天，测试因此随机变红）。
        // 先找一个真正的休息日；今天是活跃日时只校验模型，休息日才跑任务验证文案。
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_QUIET_WEEK_RATE", "1");
        environment.put("WATCHA_REVIEW_FORCE", "false");

        int seed = Math.abs(environment.get("WATCHA_USERNAME").hashCode()) % 997;
        java.time.LocalDate today = java.time.LocalDate.now(org.jayjay.autosignin.util.Clock.SHANGHAI);
        java.time.LocalDate restDay = null;
        for (int offset = 0; offset < 14 && restDay == null; offset++) {
            java.time.LocalDate day = today.plusDays(offset);
            if (!WatchaReviewPlan.activeOn(day.toEpochDay(), 1.0d, seed)) {
                restDay = day;
            }
        }
        assertNotNull("静默周里 14 天内总该有空档", restDay);
        if (!restDay.equals(today)) {
            // 今天不是休息日时不跑任务，只验节奏模型本身的结论——避免为了测文案而真的发内容。
            assertFalse("休息日不该被判成活跃日",
                    WatchaReviewPlan.activeOn(restDay.toEpochDay(), 1.0d, seed));
            WatchaReviewPlan.Rhythm rhythm = WatchaReviewPlan.rhythmOn(
                    restDay.toEpochDay(), 1.0d, seed);
            assertTrue("要说明是静默周：" + rhythm.describe(), rhythm.describe().contains("静默周"));
            return;
        }

        WatchaCheckInTask task = questTask(environment);
        task.run();

        String message = task.getMessageBlocks().toString();
        assertFalse("休息日不该报成「都已评过」：" + message, message.contains("推荐产品都已评过"));
        assertTrue(message, message.contains("今日猹评：未安排"));
        // 最多向后找 14 天，连续静默时允许没有下次日期，文案应省略它。
        LocalDate nextActiveDay = WatchaReviewPlan.nextActiveDay(today, 1.0d, seed);
        if (nextActiveDay == null) {
            assertFalse(message, message.contains("（下次 "));
        } else {
            assertTrue(message, message.contains("今日猹评：未安排（下次 " + nextActiveDay + "）"));
        }
        assertFalse(message.contains("节奏模型"));
        assertEquals(SiteResult.OK, task.getNotificationSection().getResult());
        assertEquals("休息日不该去挑产品", 0, reviewRequests.get());
        assertEquals("休息日不该发猹评", 0, reviewPosts.get());
    }

    @Test
    public void restDayCheckUsesShanghaiDateBeforeChoosingProducts() {
        // 静默周概率 1 时一定有休息日；只要当天判定为休息，就不该再走挑产品的逻辑，
        // 否则又会出现「先查产品、再说不写」的浪费和误导性日志。
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_QUIET_WEEK_RATE", "1");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertTrue("没有推荐位也不该走到「没有推荐产品」那条分支：" + task.getMessageBlocks(),
                !task.getMessageBlocks().toString().contains("今天没有推荐产品"));
    }

    @Test
    public void stopsPublishingAfterTwoLostReviews() throws Exception {
        java.io.File ledger = new java.io.File(stateDir, "watcha-review-ledger.json");
        java.nio.file.Files.write(ledger.toPath(),
                ("{\"strikes\":2,\"published\":[{\"id\":100,\"product_id\":7,"
                        + "\"created_at\":\"2026-10-01T00:00:00Z\",\"gone\":true}]}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("熔断后不该再发猹评", 0, reviewPosts.get());
        boolean warned = task.getMessageBlocks().stream()
                .flatMap(block -> block.getLines().stream())
                .anyMatch(line -> line.toPlainText().contains("已自动停写"));
        assertTrue("通知里要说明已停写", warned);
    }

    @After
    public void tearDown() {
        server.stop(0);
    }

    // ==================== 站点禁言与真实失败 ====================

    @Test
    public void 站点禁言记进处罚记录且不算签到失败() throws Exception {
        // 线上实况 2026-12-05：签到成功、瓜子照发，只有「发布猹评」返回
        // 「你已被监猹委封禁，解封时间 2026-12-11 19:09:52」。
        reviewRejectMessage = "你已被监猹委封禁，解封时间 2026-12-11 19:09:52";
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        environment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("签到本身成功，不该判成失败", SiteResult.RESTRICTED,
                task.getNotificationSection().getResult());
        String message = task.getMessageBlocks().toString();
        assertTrue("要说清是站点禁言：" + message, message.contains("已被监猹委禁言"));
        assertTrue("要给出解封时间：" + message, message.contains("停写至：2026-12-11 19:09"));
        assertTrue("要标明不是故障：" + message, message.contains("非故障"));
        assertFalse("不能和台账熔断说成同一件事：" + message, message.contains("已自动停写"));
        assertFalse("不能承诺领奖一定成功：" + message, message.contains("签到与领奖照常"));
        // 处罚记录必须落盘：下次运行要靠它跳过，而不是每天再撞一次门。
        String saved = new String(java.nio.file.Files.readAllBytes(
                new java.io.File(stateDir, "watcha-restriction.json").toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue("要记下解封时间：" + saved, saved.contains("2026-12-11T11:09:52Z"));
        assertEquals("禁言不该混进 strikes", 0,
                WatchaReviewLedger.load(new java.io.File(stateDir, "watcha-review-ledger.json")).strikes());
    }

    @Test
    public void 禁言第二天的推送只留一行带倒计时() throws Exception {
        // 解封时间是固定的：首日说清原因、范围就够，之后每天重复同样三行只是噪音。
        // 线上 12-06 与 12-07 两天的推送除了瓜子数几乎逐字相同。
        java.nio.file.Files.write(new java.io.File(stateDir, "watcha-restriction.json").toPath(),
                ("{\"source\":\"site\",\"kind\":\"muted\",\"reason\":\"你已被监猹委封禁\","
                        + "\"since\":\"" + java.time.Instant.now().minusSeconds(3L * 86400) + "\","
                        + "\"until\":\"" + java.time.Instant.now().plusSeconds(4L * 86400) + "\"}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        String message = task.getMessageBlocks().toString();
        assertTrue("要说明还在禁言中：" + message, message.contains("禁言中"));
        assertTrue("要给倒计时：" + message, message.contains("还剩4 天"));
        assertFalse("首日的停写范围说明不该每天重复：" + message, message.contains("范围："));
        assertFalse("首日的「停写至」也不该每天重复：" + message, message.contains("停写至："));
        assertFalse("不该每天重复站点原文：" + message, message.contains("站点原文"));
        assertEquals("禁言期签到照常", SiteResult.RESTRICTED, task.getNotificationSection().getResult());
    }

    @Test
    public void 禁言首日仍给完整说明() throws Exception {
        // 第一次告知必须说清原因、解封时间和停写范围，否则第二天起只有一行会看不懂。
        java.nio.file.Files.write(new java.io.File(stateDir, "watcha-restriction.json").toPath(),
                ("{\"source\":\"site\",\"kind\":\"muted\",\"reason\":\"你已被监猹委封禁\","
                        + "\"since\":\"" + java.time.Instant.now() + "\","
                        + "\"until\":\"" + java.time.Instant.now().plusSeconds(6L * 86400) + "\"}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        String message = task.getMessageBlocks().toString();
        assertTrue("首日要说明是站点处罚：" + message, message.contains("已被监猹委禁言"));
        assertTrue("首日要给出解封时间：" + message, message.contains("停写至："));
        assertTrue("首日要说明停写范围：" + message, message.contains("范围："));
        assertTrue("首日要标明非故障：" + message, message.contains("非故障"));
    }

    @Test
    public void remainingDaysRoundsUpSoTheLastDayIsNotZero() {
        // 剩 4.2 天要显示「还剩 5 天」，否则最后一天会显示成 0 天却仍在禁言。
        java.time.Instant now = java.time.Instant.parse("2026-12-07T00:00:00Z");
        WatchaRestriction restriction = WatchaRestriction.read(writeRestriction(
                "2026-12-05T00:00:00Z", "2026-12-11T19:09:52Z"));
        assertEquals(5, restriction.remainingDays(now));

        WatchaRestriction soon = WatchaRestriction.read(writeRestriction(
                "2026-12-05T00:00:00Z", "2026-12-07T12:00:00Z"));
        assertEquals("只剩半天也要算 1 天", 1, soon.remainingDays(now));

        WatchaRestriction expired = WatchaRestriction.read(writeRestriction(
                "2026-12-05T00:00:00Z", "2026-12-06T00:00:00Z"));
        assertEquals("已过期返回 0", 0, expired.remainingDays(now));
    }

    @Test
    public void recordedTodayUsesShanghaiDate() {
        // 跨零点运行不能把昨天的记录误判成今天刚记的，否则又会退回首日长文案。
        WatchaRestriction today = WatchaRestriction.read(writeRestriction(
                "2026-12-07T01:00:00Z", "2026-12-11T19:09:52Z"));
        assertTrue(today.recordedToday(java.time.Instant.parse("2026-12-07T03:00:00Z")));

        WatchaRestriction yesterday = WatchaRestriction.read(writeRestriction(
                "2026-12-06T01:00:00Z", "2026-12-11T19:09:52Z"));
        assertFalse(yesterday.recordedToday(java.time.Instant.parse("2026-12-07T03:00:00Z")));
    }

    private java.io.File writeRestriction(String since, String until) {
        try {
            java.io.File file = java.io.File.createTempFile("watcha-restriction", ".json");
            file.deleteOnExit();
            java.nio.file.Files.write(file.toPath(),
                    ("{\"source\":\"site\",\"kind\":\"muted\",\"reason\":\"你已被监猹委封禁\","
                            + "\"since\":\"" + since + "\",\"until\":\"" + until + "\"}")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return file;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    public void 禁言期内不再挑产品也不再调AI() throws Exception {
        // 记录一条仍在有效期内的处罚，确认猹评链路整条跳过：
        // 不接任务、不读产品、不生成文案，也不再等随机延迟。
        java.nio.file.Files.write(new java.io.File(stateDir, "watcha-restriction.json").toPath(),
                ("{\"source\":\"site\",\"kind\":\"muted\",\"reason\":\"你已被监猹委封禁\","
                        + "\"since\":\"" + sinceEarlierToday() + "\","
                        + "\"until\":\"" + java.time.Instant.now().plusSeconds(86400) + "\"}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "true");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("禁言期不该发猹评", 0, reviewPosts.get());
        assertEquals("禁言期不该调 AI", 0, aiRequests.get());
        assertEquals("禁言期不该发帖子", 0, discussRequests.get());
        assertEquals("禁言期不该接任务", 0, receiveRequests.get());
        assertEquals("签到照常", 1, checkInRequests.get());
        assertEquals(SiteResult.RESTRICTED, task.getNotificationSection().getResult());
        assertTrue(task.getMessageBlocks().toString().contains("已被监猹委禁言"));
    }

    @Test
    public void 禁言期领奖失败要如实写进通知() throws Exception {
        // 「范围：签到与领奖不受影响」说的是不受这笔处罚限制，不是保证领奖一定成功。
        // 领奖失败必须写进推送，否则用户看到的永远是「一切正常」。
        java.nio.file.Files.write(new java.io.File(stateDir, "watcha-restriction.json").toPath(),
                ("{\"source\":\"site\",\"kind\":\"muted\",\"reason\":\"你已被监猹委封禁\","
                        + "\"since\":\"" + sinceEarlierToday() + "\","
                        + "\"until\":\"" + java.time.Instant.now().plusSeconds(86400) + "\"}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        product7Reviewed = true;
        claimFails = true;
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        String message = task.getMessageBlocks().toString();
        assertTrue("禁言提示要在：" + message, message.contains("已被监猹委禁言"));
        assertTrue("领奖失败要写进通知：" + message, message.contains("领取奖励失败：每日产品猹评"));
        assertTrue("要给出原因：" + message, message.contains("领奖服务暂不可用"));
        assertEquals("奖励明细\n每日签到：8 瓜子", task.getMessageBlocks().get(2).toString());
        assertEquals("领奖失败不该把签到判成失败", SiteResult.RESTRICTED,
                task.getNotificationSection().getResult());
    }

    @Test
    public void 禁言期读不到任务进度也要说出来() throws Exception {
        // claimQuietly 的 catch 以前只打一行控制台日志，推送里看不出领奖没跑。
        java.nio.file.Files.write(new java.io.File(stateDir, "watcha-restriction.json").toPath(),
                ("{\"source\":\"site\",\"kind\":\"muted\",\"reason\":\"你已被监猹委封禁\","
                        + "\"since\":\"" + java.time.Instant.now().minusSeconds(3600) + "\","
                        + "\"until\":\"" + java.time.Instant.now().plusSeconds(86400) + "\"}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        // completeQuests 里已经读过一次进度，从第二次开始失败。
        questFetchFailAfter = 1;
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        String message = task.getMessageBlocks().toString();
        assertTrue("领奖没跑成要说出来：" + message, message.contains("领取奖励：未完成"));
        assertTrue("要给出原因：" + message, message.contains("任务进度暂不可用"));
    }

    @Test
    public void 猹评和回评各用一行说明目标与结果() throws Exception {
        replyTargetExists = true;
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        environment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");
        environment.put("WATCHA_REPLY_REVIEW", "true");
        environment.put("WATCHA_REPLY_RATE", "1");
        // 回评有自己的随机延后（默认 8 分钟），不归零会让测试真的等下去。
        environment.put("WATCHA_REPLY_DELAY_MINUTES", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("应当真的回了一条", 1, replyPosts.get());
        String message = task.getMessageBlocks().toString();
        assertTrue(message, message.contains("今日猹评：切问（已发布）\n今日回评：路人甲（已回复）"));
        assertFalse(message.contains("目标："));
        assertFalse(message.contains("形状："));
    }

    @Test
    public void 禁言到期后重新提交() throws Exception {
        // 解封时间已过：不能再拿旧记录挡着，否则停写会永久化。
        java.nio.file.Files.write(new java.io.File(stateDir, "watcha-restriction.json").toPath(),
                ("{\"source\":\"site\",\"kind\":\"muted\",\"reason\":\"你已被监猹委封禁\","
                        + "\"since\":\"" + java.time.Instant.now().minusSeconds(86400) + "\","
                        + "\"until\":\"" + java.time.Instant.now().minusSeconds(60) + "\"}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        environment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("禁言已结束，应当恢复发布", 1, reviewPosts.get());
        assertEquals(SiteResult.OK, task.getNotificationSection().getResult());
    }

    @Test
    public void 真实异常仍然判成失败() {
        // 以前 catch 里只打日志不改状态，推送写「未完成」而看板显示「正常」。
        // 非禁言的异常必须落成 FAILED，看板才会标红。
        Map<String, String> environment = account();
        environment.put("WATCHA_AUTO_REVIEW", "true");
        environment.put("WATCHA_PUBLISH_POST", "false");
        // 任务中心不可用但没有处罚字样，属于真实故障。
        userPostsFail = true;

        WatchaCheckInTask task = task(environment);
        questServerFailsQuests();

        task.run();

        assertEquals("签到成功但后续任务真的失败了，要计入异常（PARTIAL），"
                        + "不能报成「本次签到失败」——那是文案撒谎", SiteResult.PARTIAL,
                task.getNotificationSection().getResult());
        assertTrue("要计入异常数，否则推送标题又会写 0 个异常",
                task.getNotificationSection().failed());
        assertTrue(task.getMessageBlocks().toString().contains("任务结果：未完成"));
    }

    @Test
    public void 处罚记录读不出来时按仍在禁言处理() throws Exception {
        // fail-closed：拿不准就不提交，代价只是少发一天，不会误发。
        java.nio.file.Files.write(new java.io.File(stateDir, "watcha-restriction.json").toPath(),
                "{broken".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("记录读不出来时不该提交", 0, reviewPosts.get());
        assertEquals(SiteResult.RESTRICTED, task.getNotificationSection().getResult());
        // 坏文件不能被覆盖，保留现场等人处理。
        assertEquals("{broken", new String(java.nio.file.Files.readAllBytes(
                new java.io.File(stateDir, "watcha-restriction.json").toPath()),
                java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    public void 解封时间解析不出来时停一天再试() {
        java.time.Instant until = WatchaRestriction.untilOf("你已被监猹委封禁");
        assertNull("站点没给时间就不要编", until);
        java.time.Instant parsed = WatchaRestriction.untilOf("你已被监猹委封禁，解封时间 2026-12-11 19:09:52");
        assertEquals("站点时间按上海时区解释，不能按容器时区算",
                java.time.Instant.parse("2026-12-11T11:09:52Z"), parsed);
        // 没有秒也认。
        assertEquals(java.time.Instant.parse("2026-12-11T11:09:00Z"),
                WatchaRestriction.untilOf("解封时间：2026-12-11 19:09"));
    }

    @Test
    public void 普通报错不会被误判成禁言() {
        assertFalse(WatchaRestriction.isMuteMessage("发布猹评失败：HTTP 500 busy"));
        assertFalse(WatchaRestriction.isMuteMessage("帖子已被删除"));
        assertTrue(WatchaRestriction.isMuteMessage("你已被监猹委封禁，解封时间 2026-12-11 19:09:52"));
        assertTrue(WatchaRestriction.isMuteMessage("账号已被禁言"));
    }

    // ==================== 站内警告（提前给的、还没封的） ====================

    /** 线上 12-03 21:13 收到的那条原文。 */
    private static final String WARNING_TEXT = "系统检测到您的账号在近7天内发布了疑似 AI 生成、"
            + "缺少真实使用体验的猹评，相关内容已被折叠。观猹致力于构建真实、专业的产品评价生态，"
            + "期待您基于实际体验分享更具洞见和建设性的观点。如认为判定有误，请在7天内发送邮件至 "
            + "support@watcha.cn 说明情况。再次违规，账号将被封禁7天。规范详情：docs.watcha.cn/post/review-rule/";

    @Test
    public void 警告期内不提交猹评并记下站点原文() throws Exception {
        // 线上实况：12-03 21:13 站点警告「再犯封 7 天」，程序完全不读通知，
        // 12-04 照常发了一条，12-05 就被封 7 天。读到警告就应该停手。
        warningNotice = WARNING_TEXT;
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "true");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        environment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("警告期内不该发猹评", 0, reviewPosts.get());
        assertEquals("警告期内不该发帖子", 0, discussRequests.get());
        assertEquals("警告期内不该接任务", 0, receiveRequests.get());
        assertEquals("签到照常", 1, checkInRequests.get());
        assertEquals("要有提示级别，不是失败", SiteResult.RESTRICTED,
                task.getNotificationSection().getResult());

        String message = task.getMessageBlocks().toString();
        assertTrue("要说清是站点警告：" + message, message.contains("站点警告") || message.contains("疑似 AI 生成"));
        assertTrue("要给出停写到期日：" + message, message.contains("停写至"));
        assertFalse("不能和已封禁混为一谈：" + message, message.contains("已被监猹委禁言"));

        // 警告必须落盘：下次运行靠它跳过，而不是每天再读一次通知才想起来。
        String saved = new String(java.nio.file.Files.readAllBytes(
                new java.io.File(stateDir, "watcha-warning.json").toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue("要记下通知 id：" + saved, saved.contains("8001"));
        assertTrue("要记下站点原文：" + saved, saved.contains("疑似 AI 生成"));
        // 停写期从警告发出那一刻起算 7 天，不是从读到那天起算：
        // 这里按警告时间推算，写死日期会在停写期结束后自己失效。
        String expectedUntil = java.time.LocalDate.parse(warningCreatedAt.substring(0, 10))
                .plusDays(org.jayjay.autosignin.task.WatchaWarning.WINDOW_DAYS).toString();
        assertTrue("要按警告时间算到期（应含 " + expectedUntil + "）：" + saved,
                saved.contains(expectedUntil));
    }

    @Test
    public void 警告期内重跑仍然停写() throws Exception {
        java.nio.file.Files.write(new java.io.File(stateDir, "watcha-warning.json").toPath(),
                ("{\"source\":\"site\",\"kind\":\"warned\",\"notice_id\":\"8001\","
                        + "\"since\":\"" + java.time.Instant.now().minusSeconds(3600) + "\","
                        + "\"until\":\"" + java.time.Instant.now().plusSeconds(86400) + "\","
                        + "\"reason\":\"疑似 AI 生成\"}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "true");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("状态文件里记着停写，就不该再提交", 0, reviewPosts.get());
        assertEquals("也不该调 AI", 0, aiRequests.get());
        assertEquals(SiteResult.RESTRICTED, task.getNotificationSection().getResult());
        assertTrue(task.getMessageBlocks().toString().contains("停写至"));
    }

    @Test
    public void 警告到期后恢复提交() throws Exception {
        // 停写必须有终点，否则和「永久停发」没区别。
        java.nio.file.Files.write(new java.io.File(stateDir, "watcha-warning.json").toPath(),
                ("{\"source\":\"site\",\"kind\":\"warned\",\"notice_id\":\"8001\","
                        + "\"since\":\"" + java.time.Instant.now().minusSeconds(8 * 86400L) + "\","
                        + "\"until\":\"" + java.time.Instant.now().minusSeconds(86400) + "\","
                        + "\"reason\":\"疑似 AI 生成\"}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        environment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("警告已过期，应当恢复发布", 1, reviewPosts.get());
        assertEquals(SiteResult.OK, task.getNotificationSection().getResult());
    }

    @Test
    public void 警告记录读不出来时按仍在停写处理() throws Exception {
        java.nio.file.Files.write(new java.io.File(stateDir, "watcha-warning.json").toPath(),
                "{broken".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("记录读不出来时不该提交", 0, reviewPosts.get());
        assertEquals(SiteResult.RESTRICTED, task.getNotificationSection().getResult());
        // 坏文件不能被覆盖，保留现场等人处理。
        assertEquals("{broken", new String(java.nio.file.Files.readAllBytes(
                new java.io.File(stateDir, "watcha-warning.json").toPath()),
                java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    public void 通知接口挂了不影响签到() {
        // 通知是附加信息来源，读不到只说明今天看不到警告，不能因此把签到判失败。
        // 用开关让已注册的通知处理器直接返 500，而不是再注册一个同路径的 context（JDK 不允许）。
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        // 这个用例验的是「通知读不到也不影响签到」，不是发布链路；
        // 不设延迟会真的按默认 25 分钟等下去。
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        notificationStatus = 500;

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertTrue("要真的请求过通知接口", notificationRequests.get() > 0);
        assertEquals("无法核实站点警告，保留签到结果并暂停发布", SiteResult.PARTIAL,
                task.getNotificationSection().getResult());
        assertEquals(0, reviewPosts.get());
        assertEquals(0, aiRequests.get());
        assertTrue(task.getMessageBlocks().toString().contains("无法核实站内警告"));
        assertEquals("签到照常", 1, checkInRequests.get());
    }

    @Test
    public void 普通推送不会被误判成警告() {
        assertFalse(WatchaWarning.isWarning("获得 30 瓜子，可前往个人主页【领取记录】Tab 查看"));
        assertFalse(WatchaWarning.isWarning("每日产品猹评 任务已完成，可前往「任务中心」领取奖励"));
        assertFalse(WatchaWarning.isWarning(""));
        assertTrue(WatchaWarning.isWarning(WARNING_TEXT));
        assertTrue(WatchaWarning.isWarning("经观猹监察委员会审核，您近期发布的内容未符合平台社区规范要求，相关内容已被折叠。"));
    }

    @Test
    public void 折叠的猹评要算成消失() {
        // 线上实测：被折叠的猹评 is_deleted 仍是 false，只有 status 从 1 变成 2，
        // 产品页公开列表里也查不到。以前只判 is_deleted，strikes 从上线起一直是 0。
        cn.hutool.json.JSONObject normal = JSONUtil.createObj().set("id", 1).set("status", 1)
                .set("is_deleted", false);
        cn.hutool.json.JSONObject folded = JSONUtil.createObj().set("id", 2).set("status", 2)
                .set("is_deleted", false);
        cn.hutool.json.JSONObject deleted = JSONUtil.createObj().set("id", 3).set("status", 1)
                .set("is_deleted", true);
        assertTrue("正常猹评要算活着", WatchaCheckInTask.visibleReview(normal));
        assertFalse("折叠的猹评要算消失", WatchaCheckInTask.visibleReview(folded));
        assertFalse("已删除的猹评要算消失", WatchaCheckInTask.visibleReview(deleted));
        // 老响应没有 status 字段时不能判消失，否则一次升级就把历史条目全算成违规。
        assertTrue("缺 status 字段时按还活着处理",
                WatchaCheckInTask.visibleReview(JSONUtil.createObj().set("id", 4).set("is_deleted", false)));
    }

    @Test
    public void 台账对账能把折叠的猹评记成违规() {
        // 这是安全阀的核心：折叠必须能推高 strikes，否则熔断永远不会触发。
        WatchaReviewLedger ledger = WatchaReviewLedger.load(null);
        String old = java.time.Instant.now().minusSeconds(10 * 86400L).toString();
        ledger.record(501, 7, old);
        ledger.record(502, 8, old);
        // 两条都被折叠：接口仍然返回它们，但 status=2，调用方把它们放进 folded 而不是 alive。
        java.util.Set<Long> alive = new java.util.HashSet<Long>();
        java.util.Set<Long> folded = new java.util.HashSet<Long>();
        folded.add(501L);
        folded.add(502L);
        assertEquals("两条折叠应记成两次违规", 2, ledger.reconcile(alive, folded));
        assertEquals(2, ledger.strikes());
        assertTrue("够阈值就该停写", ledger.paused(java.time.LocalDate.now(
                org.jayjay.autosignin.util.Clock.SHANGHAI)));
    }

    @Test
    public void 全部折叠不会被当成接口异常放过() {
        // 「一条都没命中」原本是接口异常的兜底，但全被折叠时也满足这个条件。
        // 折叠是站点给的直接证据，不能走宽容分支，否则线上全折叠时 strikes 永远 0。
        WatchaReviewLedger ledger = WatchaReviewLedger.load(null);
        String old = java.time.Instant.now().minusSeconds(10 * 86400L).toString();
        ledger.record(601, 7, old);
        java.util.Set<Long> folded = new java.util.HashSet<Long>();
        folded.add(601L);
        assertEquals("折叠是直接证据，不该被存疑逻辑吃掉", 1,
                ledger.reconcile(new java.util.HashSet<Long>(), folded));
        assertFalse("这不是接口异常", ledger.suspect());
    }

    @Test
    public void 空返回仍然按接口异常处理() {
        // 保护不能因为上面的改动丢掉：接口返回 200 空列表时仍然不能判违规。
        WatchaReviewLedger ledger = WatchaReviewLedger.load(null);
        String old = java.time.Instant.now().minusSeconds(10 * 86400L).toString();
        ledger.record(701, 7, old);
        assertEquals("查不到且无折叠证据时不计违规", 0,
                ledger.reconcile(new java.util.HashSet<Long>()));
        assertTrue(ledger.suspect());
    }

    @Test
    public void 已记过的折叠不会每天重复上报() {
        // 线上实况：接口里一直有 5 条 status=2 的历史猹评，台账只记了其中 1 条。
        // 每次都报「5 条被折叠」会让人以为今天又被折叠了五条。
        WatchaReviewLedger ledger = WatchaReviewLedger.load(null);
        String old = java.time.Instant.now().minusSeconds(10 * 86400L).toString();
        ledger.record(801, 7, old);
        java.util.Set<Long> folded = new java.util.HashSet<Long>();
        folded.add(801L);
        assertEquals(1, ledger.reconcile(new java.util.HashSet<Long>(), folded));
        assertEquals("第一次要报 1 条", 1, ledger.lastFolded());
        // 第二次对账：已经 gone 的条目不该再计一次。
        assertEquals("已记过的不再重复计", 0, ledger.reconcile(new java.util.HashSet<Long>(), folded));
        assertEquals("也不该重复报", 0, ledger.lastFolded());
        assertEquals("strikes 不能重复累加", 1, ledger.strikes());
    }

    private void questServerFailsQuests() {
        questServerEnabled = true;
        server.createContext("/api/v2/quests/", exchange -> {
            readBody(exchange);
            json(exchange, 500, "{\"statusCode\":500,\"message\":\"任务服务暂不可用\"}");
        });
        server.createContext("/api/v2/users/10174946/posts", this::handleUserPosts);
        server.createContext("/api/v2/products/", this::handleProduct);
        server.createContext("/api/v2/products", this::handleProductList);
    }

    @Test
    public void skipsWhenAccountIsNotConfigured() {
        WatchaCheckInTask task = task(new HashMap<String, String>());

        task.run();

        assertFalse(task.isEnabled());
        assertTrue(task.getMessageBlocks().isEmpty());
        assertEquals(0, checkInRequests.get());
    }

    @Test
    public void reportsIncompleteAccountConfiguration() {
        Map<String, String> environment = new HashMap<>();
        environment.put("WATCHA_USERNAME", "user@example.com");

        WatchaCheckInTask task = task(environment);
        task.run();

        assertTrue(task.isEnabled());
        assertEquals("签到结果：已跳过\n原因：用户名或密码配置不完整", task.getMessageBlocks().get(0).toString());
        assertEquals(0, checkInRequests.get());
    }

    @Test
    public void reportsExistingCheckInWithoutPostingAgain() {
        checkedIn = true;
        Map<String, String> environment = account();
        environment.put("WATCHA_AUTO_REVIEW", "false");

        WatchaCheckInTask task = task(environment);
        task.run();

        assertEquals(0, checkInRequests.get());
        assertEquals("Bearer login-token", authorization.get());
        assertEquals(1, task.getMessageBlocks().size());
        assertEquals("用户名：观猹用户\n瓜子：120\n连续签到：4 天\n签到结果：今日已签到",
                task.getMessageBlocks().get(0).toString());
        assertFalse(task.getMessageBlocks().toString().contains("secret-password"));
        assertFalse(task.getMessageBlocks().toString().contains("login-token"));
    }

    @Test
    public void checksInAndReportsReward() {
        Map<String, String> environment = account();
        environment.put("WATCHA_AUTO_REVIEW", "false");

        WatchaCheckInTask task = task(environment);
        task.run();

        JSONObject login = JSONUtil.parseObj(loginBody.get());
        assertEquals("user@example.com", login.getStr("account"));
        assertEquals("secret-password", login.getStr("password"));
        assertEquals(1, checkInRequests.get());
        assertTrue(checkedIn);
        assertEquals(2, task.getMessageBlocks().size());
        assertEquals("用户名：观猹用户\n瓜子：128（本次获得 8）\n连续签到：5 天\n签到结果：签到成功",
                task.getMessageBlocks().get(0).toString());
        assertEquals("奖励明细\n每日签到：8 瓜子", task.getMessageBlocks().get(1).toString());
        assertFalse(task.buildNotificationSection().toString().contains("secret-password"));
    }

    @Test
    public void keepsBalanceBeforeCheckInWhenFinalBalanceIsUnavailable() {
        balanceFailsAfterFirst = true;
        Map<String, String> environment = account();
        environment.put("WATCHA_AUTO_REVIEW", "false");

        WatchaCheckInTask task = task(environment);
        task.run();

        assertEquals(2, task.getMessageBlocks().size());
        assertEquals("用户名：观猹用户\n瓜子：120（签到前，任务后读取失败）\n连续签到：5 天\n签到结果：签到成功",
                task.getMessageBlocks().get(0).toString());
        assertEquals("奖励明细\n每日签到：8 瓜子", task.getMessageBlocks().get(1).toString());
    }

    @Test
    public void compactNotificationUsesUpdatedProgressAndSeparateRewardBlock() {
        productIds = new int[]{7};
        creditPublishedReview = true;
        Map<String, String> cfg = reviewConfig();
        cfg.put("WATCHA_REPLY_RATE", "1");
        cfg.put("WATCHA_PUBLISH_POST", "true");
        cfg.put("WATCHA_POST_FORCE", "false");
        cfg.put("WATCHA_POST_QUIET_WEEK_RATE", "0");
        // 选一个今天没有发帖安排的测试账号，确保每周都能覆盖同一份模板。
        LocalDate today = LocalDate.now(org.jayjay.autosignin.util.Clock.SHANGHAI);
        String account = java.util.stream.IntStream.range(0, 100)
                .mapToObj(i -> "reader" + i + "@example.com")
                .filter(name -> !WatchaReviewPlan.postRhythmOn(today, 0, Math.abs(name.hashCode()) % 997 * 7 + 131).today)
                .findFirst().orElseThrow();
        cfg.put("WATCHA_USERNAME", account);
        WatchaCheckInTask task = questTask(cfg);
        task.run();

        assertEquals(1, reviewPosts.get());
        assertEquals(0, discussRequests.get());
        assertEquals(3, questFetches.get());
        assertEquals(2, balanceRequests.get());
        assertEquals(3, task.getMessageBlocks().size());
        assertEquals("用户名：观猹用户\n瓜子：188（本次获得 68）\n连续签到：5 天\n签到结果：签到成功",
                task.getMessageBlocks().get(0).toString());
        assertEquals("今日猹评：切问（已发布）\n今日回评：暂无合适目标\n本周猹评：1/3 篇\n本周发帖：0/3 篇（今日未安排）",
                task.getMessageBlocks().get(1).toString());
        assertEquals("奖励明细\n每日签到：8 瓜子\n每日猹评：30 瓜子\n每周猹评：30 瓜子",
                task.getMessageBlocks().get(2).toString());
        var sections = Collections.singletonList(task.getNotificationSection());
        String markdown = MessageRenderer.toMarkdown(sections);
        assertTrue(markdown.contains("签到结果：签到成功\n\n今日猹评：切问（已发布）"));
        assertTrue(markdown.contains("（今日未安排）\n\n奖励明细  \n每日签到：8 瓜子"));
        String html = MessageRenderer.toHtml(sections);
        assertTrue(html.contains("签到结果：签到成功</p><p>今日猹评：切问（已发布）"));
        assertTrue(html.contains("（今日未安排）</p><p>奖励明细<br>每日签到：8 瓜子"));
    }

    @Test
    public void reportsTotalWhenOnlyQuestRewardsAreEarned() {
        checkedIn = true;
        product7Reviewed = true;
        postedToday = true;

        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertEquals("用户名：观猹用户\n瓜子：180（本次获得 60）\n连续签到：4 天\n签到结果：今日已签到",
                task.getMessageBlocks().get(0).toString());
        assertEquals("奖励明细\n每日猹评：30 瓜子\n每周猹评：30 瓜子", task.getMessageBlocks().get(2).toString());
    }

    @Test
    public void labelsClaimedItemsByQuestType() {
        JSONObject weekly = JSONUtil.createObj()
                .set("title", "发布 2 篇猹评")
                .set("progress", JSONUtil.createObj().set("current", 2).set("target", 2));
        JSONObject milestone = JSONUtil.createObj()
                .set("title", "笔耕不辍 I")
                .set("description", "发布 20 篇猹评")
                .set("progress", JSONUtil.createObj().set("current", 20).set("target", 20));
        JSONObject newbie = JSONUtil.createObj().set("title", "完善个人资料");
        JSONObject noTarget = JSONUtil.createObj().set("title", "发布 1 篇帖子");

        assertEquals("每周猹评", WatchaCheckInTask.claimLabel("weekly.review", "每周猹评", weekly));
        assertEquals("笔耕不辍 I（发布 20 篇猹评）",
                WatchaCheckInTask.claimLabel("milestone.review", "笔耕不辍", milestone));
        assertEquals("新手任务 · 完善个人资料",
                WatchaCheckInTask.claimLabel("growth.newbie.v2", "新手任务", newbie));
        assertEquals("每周发帖", WatchaCheckInTask.claimLabel("weekly.posting", "每周发帖", noTarget));
    }

    @Test
    public void sumsOnlyGuaziRewards() {
        JSONObject reward = JSONUtil.parseObj("{\"items\":[{\"promotion_name\":\"瓜子\",\"count\":30},"
                + "{\"promotion_name\":\"兑换码\",\"count\":1},{\"promotion_name\":\"瓜子\",\"count\":5}]}");

        assertEquals(35, WatchaCheckInTask.guaziReward(reward));
        assertEquals(0, WatchaCheckInTask.guaziReward(JSONUtil.parseObj("{\"items\":[]}")));
        assertEquals(0, WatchaCheckInTask.guaziReward(null));
    }

    @Test
    public void reportsOnlyMeasuredPositiveBalanceChanges() {
        assertEquals(Integer.valueOf(8), WatchaCheckInTask.guaziIncrease(120, 128));
        assertNull(WatchaCheckInTask.guaziIncrease(120, 120));
        assertNull(WatchaCheckInTask.guaziIncrease(120, 119));
        assertNull(WatchaCheckInTask.guaziIncrease(null, 128));
        assertNull(WatchaCheckInTask.guaziIncrease(120, null));
        assertEquals(Integer.valueOf(83), WatchaCheckInTask.guaziIncrease(120, 203));
        assertEquals(Integer.valueOf(60), WatchaCheckInTask.guaziIncrease(120, 180));
    }

    @Test
    public void reportsLoginFailureWithoutPassword() {
        loginStatus = 400;
        loginMessage = "账号或密码错误";

        WatchaCheckInTask task = task(account());
        task.run();

        assertEquals("签到结果：签到失败\n原因：登录失败：账号或密码错误", task.getMessageBlocks().get(0).toString());
        assertFalse(task.getMessageBlocks().toString().contains("secret-password"));
        assertEquals(0, checkInRequests.get());
    }

    @Test
    public void reportsCaptchaRequirement() {
        loginStatus = 449;
        loginMessage = "需要验证码";

        WatchaCheckInTask task = task(account());
        task.run();

        assertEquals("签到结果：签到失败\n原因：登录失败：需要完成验证码", task.getMessageBlocks().get(0).toString());
    }

    @Test
    public void remindsAndPublishesOnlyTheDiscussionPost() {
        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertEquals(2, pauses.get());
        assertEquals(1, aiRequests.get());
        assertEquals(1, searchRequests.get());
        assertEquals(0, nativeSearchRequests.get());
        assertTrue(searchQueries.get(0).contains("q=切问 官网"));
        assertEquals(0, reviewRequests.get());
        assertEquals(1, discussRequests.get());
        assertEquals("Bearer ai-test-key", aiAuthorization.get());
        assertEquals("Bearer login-token", authorization.get());
        assertTrue(aiBodies.get(0).contains("\"model\":\"test-model\""));
        assertTrue(aiBodies.get(0).contains("体裁：帖子"));
        assertTrue(aiBodies.get(0).contains("官网资料补充"));
        assertFalse(aiBodies.toString().contains("secret-password"));
        assertFalse(aiBodies.toString().contains("login-token"));
        JSONObject post = JSONUtil.parseObj(discussBody.get());
        assertEquals(Integer.valueOf(7), post.getInt("product_id"));
        assertEquals("doc", post.getJSONObject("content").getStr("type"));
        assertEquals(POST_TITLE, post.getStr("title"));
        assertEquals(1, claimPaths.size());
        assertTrue(claimPaths.get(0).contains("posting_1"));
        assertTrue(claimBodies.get(0).contains("102"));
        assertTrue(task.getMessageBlocks().get(0).toString().contains("瓜子：143（本次获得 23）"));
        String quest = task.getMessageBlocks().get(1).toString();
        assertTrue(quest.contains("切问 " + baseUrl + "/products/7"));
        assertTrue(quest.contains("时者 " + baseUrl + "/products/8"));
        assertTrue(quest.contains("本周发帖：1/3 篇（今日已发布）"));
        assertTrue(quest.contains("标题：" + POST_TITLE));
        assertEquals("奖励明细\n每日签到：8 瓜子\n每周发帖：15 瓜子", task.getMessageBlocks().get(2).toString());
    }

    @Test
    public void claimsDelayedPostRewardEvenWhenFirstRoundClaimedOthers() {
        product7Reviewed = true;
        postProgressLags = true;

        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertEquals(1, discussRequests.get());
        assertEquals(2, pauses.get());
        assertEquals(3, claimPaths.size());
        assertTrue(claimPaths.get(0).contains("/quests/19/claim-reward"));
        assertTrue(claimPaths.get(1).contains("review_1"));
        assertTrue(claimPaths.get(2).contains("posting_1"));
        assertTrue(task.getMessageBlocks().get(0).toString().contains("瓜子：203（本次获得 83）"));
        assertEquals("今日猹评：已完成\n本周猹评：1/3 篇\n本周发帖：1/3 篇（今日已发布）\n标题：" + POST_TITLE,
                task.getMessageBlocks().get(1).toString());
        assertEquals("奖励明细\n每日签到：8 瓜子\n每日猹评：30 瓜子\n每周猹评：30 瓜子\n每周发帖：15 瓜子",
                task.getMessageBlocks().get(2).toString());
    }

    @Test
    public void skipsPostWhenTodayAlreadyPosted() {
        postedToday = true;

        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertEquals(0, discussRequests.get());
        String quest = task.getMessageBlocks().get(1).toString();
        assertTrue(quest.contains("本周发帖：0/3 篇（今日已发过）"));
    }

    @Test
    public void postsAgainWhenLatestPostWasYesterday() {
        postedYesterday = true;

        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertEquals(1, discussRequests.get());
    }

    @Test
    public void postRhythmSkipsTodayWhenNotScheduled() {
        // 线上实况：每周都在周一到周三把 3 篇配额发满，后四天一条没有。
        // 这里先用节奏模型算出「今天这个账号到底轮不轮到」，再断言任务行为与之一致——
        // 否则断言会随「今天跑的是哪一天」飘，也抓不到「节奏被整个绕过」的回归。
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        int weekSeed = Math.abs("user@example.com".hashCode()) % 997 * 7 + 131;
        WatchaReviewPlan.PostRhythm rhythm = WatchaReviewPlan.postRhythmOn(today, 0.4, weekSeed);

        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_POST_FORCE", "false");
        environment.put("WATCHA_POST_QUIET_WEEK_RATE", "0.4");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        String message = task.getMessageBlocks().get(1).toString();
        if (rhythm.today) {
            assertTrue("节奏排到今天时应当正常发帖，实际通知：" + message,
                    discussRequests.get() == 1 || message.contains("最近已经发过帖")
                            || message.contains("介绍太短") || message.contains("没有今日推荐"));
        } else {
            assertEquals("节奏没排今天就不该发帖（" + today + "），实际通知：" + message,
                    0, discussRequests.get());
            assertTrue(message, message.contains("本周发帖：0/3 篇（" + (rhythm.quota == 0 ? "本周" : "今日") + "未安排）"));
            assertFalse(message.contains("节奏模型"));
            assertEquals(SiteResult.OK, task.getNotificationSection().getResult());
        }
    }

    @Test
    public void skipsPostWhenWeeklyQuotaIsAlreadyWritten() throws Exception {
        // 站点 count 有审核延迟。只看 count < 3 会让「本周只排 2 篇」的周真的发到 3 篇，
        // 所以本机配额也是上限，两个取小。
        weeklyPostCount = 2; // 站点口径已完成 2 篇，仍未到 3
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_POST_FORCE", "false");

        // 该账号本周节奏配额是不是 2，决定这条用例能否断言「不再发」。
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        int seed = Math.abs("user@example.com".hashCode()) % 997 * 7 + 131;
        int quota = WatchaReviewPlan.postRhythmOn(today, 0.4, seed).quota;

        WatchaCheckInTask task = questTask(environment);
        task.run();
        String message = task.getMessageBlocks().get(1).toString();

        if (quota <= 2) {
            assertEquals("配额 " + quota + " 已写满 2 篇，不该再发：" + message,
                    0, discussRequests.get());
            assertTrue(message, message.contains(quota == 0 ? "本周未安排" : "本周计划已完成"));
        } else {
            // 配额 3 时站点 count=2 还没满，今天若轮到就该继续发（节奏本身由其他用例覆盖）。
            assertFalse("配额 3 时不该报写满：" + message, message.contains("本周计划已完成"));
        }
    }

    @Test
    public void skipsPostWhenProductWasPostedRecently() throws Exception {
        // 线上实况：11-30 Pavo、12-01 妙呀、12-02 妙呀，推荐位没变时每次都挑中列表里第一个，
        // 连着两天在同一个产品下发帖。
        postedYesterday = true;
        postedProductId = 7; // 推荐列表里的第一个产品

        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertFalse("刚在这个产品下发过帖，不该再发第二篇：" + discussBody.get(),
                discussBody.get() != null && discussBody.get().contains("\"product_id\":7"));
        String message = task.getMessageBlocks().get(1).toString();
        if (discussRequests.get() == 0) {
            assertTrue("跳过时要说清原因是产品重复：" + message, message.contains("最近已经发过帖"));
        } else {
            assertEquals("跳过重复产品后应当落到下一个推荐位", 1, discussRequests.get());
        }
    }

    @Test
    public void skipsPostWhenEveryRecommendationWasPostedRecently() throws Exception {
        // 推荐位里的产品都刚发过时，没有可写的目标，应当如实跳过而不是硬发。
        postedYesterday = true;
        postedProductId = 7;
        productIds = new int[]{7};

        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertEquals("所有推荐位都刚发过，不该再发", 0, discussRequests.get());
        assertTrue("要说明原因是产品重复：" + task.getMessageBlocks().get(1).toString(),
                task.getMessageBlocks().get(1).toString().contains("最近已经发过帖"));
    }

    @Test
    public void postsToAnotherProductWhenFirstChoiceWasUsedRecently() throws Exception {
        // 推荐位里还有第二个产品时不该直接放弃，应当跳过刚发过的那个。
        postedYesterday = true;
        postedProductId = 7;

        Map<String, String> environment = accountWithAi();
        // 让第一个产品介绍太短、只有第二个可用时最容易暴露「没跳过重复产品」的写法，
        // 这里反过来：第一个刚发过，第二个应当被选中。
        WatchaCheckInTask task = questTask(environment);
        task.run();

        if (discussRequests.get() == 1) {
            assertTrue("应当落在第二个产品上，实际请求体：" + discussBody.get(),
                    discussBody.get().contains("\"product_id\":8"));
        } else {
            // 两个推荐产品都被判为近期发过时，跳过也算正确行为。
            assertTrue(task.getMessageBlocks().get(1).toString().contains("最近已经发过帖"));
        }
    }

    @Test
    public void skipsPostWhenReviewedSameProductToday() throws Exception {
        // 12-02 那天妙呀同时拿到：讨论帖 + 猹评 + 回评。同一产品一天两次写操作最像刷。
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        environment.put("WATCHA_REPLY_REVIEW", "false");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        if (reviewPosts.get() == 1) {
            assertTrue("猹评已经写过产品 7，帖子不该再落在同一个产品上：" + discussBody.get(),
                    discussRequests.get() == 0 || !discussBody.get().contains("\"product_id\":7"));
        }
    }

    @Test
    public void recentlyPostedProductIdsRespectsTheCooldownWindow() {
        LocalDate today = LocalDate.of(2026, 12, 4);
        List<JSONObject> posts = new ArrayList<JSONObject>();
        posts.add(JSONUtil.createObj().set("product_id", 2169).set("create_at", "2026-12-02T01:30:09.935Z"));
        posts.add(JSONUtil.createObj().set("product_id", 2413).set("create_at", "2026-11-30T01:33:00.029Z"));
        posts.add(JSONUtil.createObj().set("product_id", 999).set("create_at", "2026-11-01T01:33:00.029Z"));

        Set<Integer> sevenDays = WatchaCheckInTask.recentlyPostedProductIds(posts, today, 7);
        assertTrue("2 天前发过的产品要排除", sevenDays.contains(2169));
        assertTrue("4 天前发过的产品要排除", sevenDays.contains(2413));
        assertFalse("30 天前的不该挡", sevenDays.contains(999));

        Set<Integer> threeDays = WatchaCheckInTask.recentlyPostedProductIds(posts, today, 3);
        assertTrue(threeDays.contains(2169));
        assertFalse("4 天前已超出 3 天冷却", threeDays.contains(2413));
    }

    @Test
    public void recentlyPostedProductIdsFailsSafeOnUnreadableDates() {
        // 时间读不出来时按「刚发过」处理：宁可少发一篇，也不要在同一产品下连发。
        List<JSONObject> posts = new ArrayList<JSONObject>();
        posts.add(JSONUtil.createObj().set("product_id", 2169).set("create_at", "not-a-date"));
        posts.add(JSONUtil.createObj().set("product_id", 2413));

        Set<Integer> ids = WatchaCheckInTask.recentlyPostedProductIds(
                posts, LocalDate.of(2026, 12, 4), 7);

        assertTrue("解析不了的时间按刚发过处理", ids.contains(2169));
        assertTrue("缺时间也按刚发过处理", ids.contains(2413));
        assertTrue("空列表不该炸", WatchaCheckInTask.recentlyPostedProductIds(
                new ArrayList<JSONObject>(), LocalDate.of(2026, 12, 4), 7).isEmpty());
    }

    @Test
    public void skipsPostWhenPostListIsUnavailable() {
        userPostsFail = true;

        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertEquals(0, discussRequests.get());
        String message = task.getMessageBlocks().get(1).toString();
        assertEquals(SiteResult.PARTIAL, task.getNotificationSection().getResult());
        // 不能报成「今日已发过」：今天根本没发，那是没发生过的事，会把排查方向带偏。
        assertFalse("读不到列表不等于今天发过：" + message, message.contains("今日已发过"));
        assertTrue("要如实说读不到帖子列表：" + message, message.contains("读不到自己的帖子列表"));
    }

    @Test
    public void comparesPostDateInShanghaiTime() {
        LocalDate day = LocalDate.of(2026, 11, 4);

        assertTrue(WatchaCheckInTask.sameDayShanghai("2026-11-03T16:49:30.813Z", day));
        assertFalse(WatchaCheckInTask.sameDayShanghai("2026-11-03T15:12:36.997Z", day));
        assertFalse(WatchaCheckInTask.sameDayShanghai(null, day));
        assertTrue(WatchaCheckInTask.sameDayShanghai("2026-11-04 08:00:00", day));
    }

    @Test
    public void autoReviewListsProductsWithoutCallingAi() {
        Map<String, String> environment = account();
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_AUTO_REVIEW", "true");
        dailyReceivable = true;
        weeklyPostCount = 1;
        productIds = new int[]{7, 7, 8};
        WatchaCheckInTask task = questTask(environment);
        task.run();

        String message = task.getMessageBlocks().get(1).toString();
        assertEquals("今日猹评：体验后可在产品页填写\n切问 " + baseUrl + "/products/7\n时者 " + baseUrl
                + "/products/8\n本周猹评：0/3 篇", message);
        assertEquals(1, questFetches.get());
        assertEquals(0, receiveRequests.get());
        assertTrue(claimPaths.isEmpty());
        assertEquals(0, pauses.get());
        assertEquals(0, searchRequests.get());
        assertEquals(0, aiRequests.get());
        assertEquals(0, reviewRequests.get());
        assertEquals(0, discussRequests.get());
    }

    @Test
    public void autoReviewSwitchesIndependentlyFromPost() {
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_POST", "true");
        productIds = new int[]{7};

        WatchaCheckInTask task = questTask(environment);
        task.run();

        // 只要帖子不要提醒：任务块里只有帖子结果，没有推荐清单
        assertEquals(1, discussRequests.get());
        assertEquals(0, reviewRequests.get());
        assertFalse(task.getMessageBlocks().toString().contains("体验后可在产品页填写"));
    }

    @Test
    public void legacyReminderKeyStillWorks() {
        Map<String, String> environment = account();
        environment.put("WATCHA_REVIEW_REMINDER", "true");
        productIds = new int[]{7};

        WatchaCheckInTask task = questTask(environment);
        task.run();

        // 旧键作为新键的后备值
        assertTrue(task.getMessageBlocks().get(1).toString().contains("体验后可在产品页填写"));
    }

    @Test
    public void reviewReminderIsOnByDefault() {
        // 提醒只读、不调 AI、不产生站内内容，所以默认开启
        Map<String, String> environment = account();
        productIds = new int[]{7};

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertTrue(task.getMessageBlocks().get(1).toString().contains("体验后可在产品页填写"));
        assertEquals(0, aiRequests.get());
        assertEquals(0, reviewRequests.get());
    }

    @Test
    public void reviewReminderCanBeTurnedOff() {
        Map<String, String> environment = account();
        environment.put("WATCHA_AUTO_REVIEW", "false");
        productIds = new int[]{7};

        WatchaCheckInTask task = questTask(environment);
        task.run();

        // 提醒关掉、帖子也没开，只有签到概况和签到奖励。
        assertEquals(2, task.getMessageBlocks().size());
        assertEquals("奖励明细\n每日签到：8 瓜子", task.getMessageBlocks().get(1).toString());
        assertFalse(task.getMessageBlocks().toString().contains("体验后可在产品页填写"));
    }

    @Test
    public void receivesQuestBeforePublishing() {
        dailyReceivable = true;

        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertEquals(1, receiveRequests.get());
        assertEquals(1, discussRequests.get());
        assertEquals(0, reviewRequests.get());
    }

    @Test
    public void publishesReviewAfterReceivingQuestThatHidesRecommendedProducts() {
        // 线上实况：任务待接取时 product_ids 为空，接取后才有推荐位。
        // 旧实现拿接取前的进度判断「评没评过」，把空推荐位误判成「推荐产品都已评过」。
        dailyReceivable = true;
        productIdsOnlyAfterReceive = true;
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        environment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("接取任务要发生在判猹评之前", 1, receiveRequests.get());
        assertEquals("接取后拿到推荐位，应当真的发一条猹评", 1, reviewPosts.get());
        assertFalse("不该再报「都已评过」", task.getMessageBlocks().toString().contains("推荐产品都已评过"));
    }

    @Test
    public void tellsMissingRecommendationApartFromAllReviewed() {
        // 没有推荐位时说清是「今天没有推荐」，不能和「都评过」共用一句，否则分不清原因。
        productIds = new int[0];
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        // 「不走推荐位」是按日期抽的概率，抽中就先去挑普通产品，这条用例就测不到「没有推荐位」了。
        // 固定成 0 才能让断言只依赖被测逻辑，而不是取决于今天跑的是哪天。
        environment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        String message = task.getMessageBlocks().toString();
        assertTrue("要说明是当天没有推荐产品：" + message,
                message.contains("今日猹评：今天没有推荐产品"));
        assertFalse(message.contains("推荐产品都已评过"));
        assertEquals(0, reviewRequests.get());
    }

    @Test
    public void warnsAboutQuestRewardOnlyWhenTargetIsOffQuest() throws Exception {
        // fromQuest 曾经是反的：走普通产品时说「不是推荐位」，走推荐位时反而不说。
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        environment.put("WATCHA_REVIEW_REPLY_RATE", "0");
        environment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");

        WatchaCheckInTask fromQuest = questTask(environment);
        fromQuest.run();
        assertEquals(1, reviewPosts.get());
        assertFalse("选的是推荐位产品，不该提示拿不到今日奖励",
                fromQuest.getMessageBlocks().toString().contains("目标不是当日推荐位"));

        Map<String, String> offQuestEnvironment = new HashMap<String, String>(environment);
        offQuestEnvironment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "1");
        // 换成另一份状态目录，避免台账/会话互相影响
        offQuestEnvironment.put("WATCHA_STATE_DIR",
                java.nio.file.Files.createTempDirectory("watcha-off-quest").toString());
        // 上一轮已经发过一条，重新置位后才是「今天还没评」的初始状态
        product7Reviewed = false;
        myReviewExists = false;
        WatchaCheckInTask offQuest = questTask(offQuestEnvironment);
        offQuest.run();
        assertTrue("走的不是推荐位，必须提示今日奖励不领",
                offQuest.getMessageBlocks().toString().contains("目标不是当日推荐位"));
    }

    @Test
    public void skipsWritingWhenTodayAndThisWeekAreDone() {
        product7Reviewed = true;
        dailyClaimed = true;
        reviewItemClaimed = true;
        weeklyPostCount = 3;
        postingClaimed = true;

        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertEquals(0, pauses.get());
        assertEquals(0, aiRequests.get());
        assertEquals(0, reviewRequests.get());
        assertEquals(0, discussRequests.get());
        assertEquals("今日猹评：已完成\n本周猹评：1/3 篇\n本周发帖：3/3 篇（已完成）",
                task.getMessageBlocks().get(1).toString());
    }

    @Test
    public void skipsThinProductWithoutCallingAi() {
        thinProducts = true;

        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertEquals(0, aiRequests.get());
        assertEquals(0, reviewRequests.get());
        String message = task.getMessageBlocks().get(1).toString();
        assertTrue(message.contains("切问 " + baseUrl + "/products/7"));
        assertTrue(message.endsWith("本周发帖：0/3 篇（已跳过）\n原因：推荐产品介绍太短，写不出有依据的内容"));
    }

    @Test
    public void rejectedPostDoesNotSuppressReviewReminder() {
        aiMode = "banned";
        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertEquals(2, aiRequests.get());
        assertEquals(1, searchRequests.get());
        assertEquals(0, reviewRequests.get());
        assertEquals(0, discussRequests.get());
        String message = task.getMessageBlocks().get(1).toString();
        assertTrue(message.contains("切问 " + baseUrl + "/products/7"));
        assertTrue(message.contains("本周发帖：0/3 篇（已跳过）\n原因：出现了不适合的说法"));
    }

    @Test
    public void retriesWithFallbackModelWhenMainModelFails() {
        aiMode = "mainError";
        Map<String, String> environment = accountWithAi();
        environment.put("AI_FALLBACK_MODEL", "lite-model");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals(2, aiRequests.get());
        assertTrue(aiBodies.get(0).contains("\"model\":\"test-model\""));
        assertTrue(aiBodies.get(1).contains("\"model\":\"lite-model\""));
        assertEquals(0, reviewRequests.get());
        assertEquals(1, discussRequests.get());
    }

    @Test
    public void keepsMainModelForRewriteAfterRejectedCopy() {
        aiMode = "banned";
        Map<String, String> environment = accountWithAi();
        environment.put("AI_FALLBACK_MODEL", "lite-model");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        for (String body : aiBodies) {
            assertTrue(body.contains("\"model\":\"test-model\""));
        }
    }

    @Test
    public void switchesToFallbackModelWhenCopyIsNotJson() {
        aiMode = "unparsablePost";
        Map<String, String> environment = accountWithAi();
        environment.put("AI_FALLBACK_MODEL", "lite-model");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        // 主模型返回的正文不是 JSON，第二次改用备用模型重写，帖子最终发布成功
        long postRequests = aiBodies.stream().filter(body -> body.contains("体裁：帖子")).count();
        assertEquals(2, postRequests);
        String first = aiBodies.stream().filter(body -> body.contains("体裁：帖子")).findFirst().orElse("");
        String second = aiBodies.stream().filter(body -> body.contains("体裁：帖子")).reduce((a, b) -> b).orElse("");
        assertTrue(first.contains("\"model\":\"test-model\""));
        assertTrue(second.contains("\"model\":\"lite-model\""));
        assertEquals(1, discussRequests.get());
    }

    @Test
    public void skipsPostWhenCopyServiceIsDown() {
        aiMode = "error";

        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertEquals(2, aiRequests.get());
        assertEquals(0, reviewRequests.get());
        assertEquals(0, discussRequests.get());
        String quest = task.getMessageBlocks().get(1).toString();
        assertEquals(SiteResult.PARTIAL, task.getNotificationSection().getResult());
        assertTrue(quest.contains("文案生成失败"));
        assertTrue(quest.contains("busy"));
        assertTrue(quest.contains("本周发帖：0/3 篇（已跳过）\n原因：文案生成失败：busy"));
        assertFalse(quest.contains("文案接口不可用"));
    }

    @Test
    public void skipsPublishingWhenProductSearchFails() {
        searchFails = true;

        WatchaCheckInTask task = questTask(accountWithAi());
        task.run();

        assertEquals(1, checkInRequests.get());
        assertEquals(4, searchRequests.get());
        assertEquals(0, nativeSearchRequests.get());
        assertEquals(0, aiRequests.get());
        assertEquals(0, reviewRequests.get());
        assertEquals(0, discussRequests.get());
        String quest = task.getMessageBlocks().get(1).toString();
        assertTrue(quest.contains("本周发帖：0/3 篇（已跳过）\n原因：文案生成失败：公开搜索返回 HTTP 503"));
        assertFalse(quest.contains("文案接口不可用"));
    }

    @Test
    public void usesNativeSearchOnlyWhenConfigured() {
        Map<String, String> environment = accountWithAi();
        environment.put("AI_NATIVE_SEARCH", "true");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals(1, nativeSearchRequests.get());
        assertEquals(0, searchRequests.get());
        assertEquals(0, reviewRequests.get());
        assertTrue(task.getMessageBlocks().get(1).toString().contains("unexpected native search"));
    }

    @Test
    public void reportsIncompleteCopyConfigurationAfterCheckIn() {
        Map<String, String> environment = account();
        environment.put("WATCHA_PUBLISH", "true");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("AI_MODEL", "test-model");

        WatchaCheckInTask task = task(environment);
        task.run();

        assertEquals(1, checkInRequests.get());
        assertEquals(0, aiRequests.get());
        assertEquals("本周发帖：已跳过\n原因：文案接口配置不完整", task.getMessageBlocks().get(1).toString());
    }

    @Test
    public void skipsPublishingWhenSwitchIsOff() {
        WatchaCheckInTask task = questTask(accountWithAiDisabled());
        task.run();

        assertEquals(1, checkInRequests.get());
        assertEquals(0, aiRequests.get());
        assertEquals(0, reviewRequests.get());
        assertEquals(0, discussRequests.get());
        assertEquals(2, task.getMessageBlocks().size());
        assertEquals("奖励明细\n每日签到：8 瓜子", task.getMessageBlocks().get(1).toString());
    }

    @Test
    public void invalidPostSwitchDoesNotDisableReviewReminder() {
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "maybe");
        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals(1, checkInRequests.get());
        assertEquals(0, aiRequests.get());
        assertEquals(0, discussRequests.get());
        String message = task.getMessageBlocks().get(1).toString();
        assertTrue(message.contains("配置有误：WATCHA_PUBLISH_POST"));
        assertTrue(message.contains("切问 " + baseUrl + "/products/7"));
    }

    @Test
    public void legacyPublishOnlyEnablesPosts() {
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "");
        environment.put("WATCHA_PUBLISH", "1");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals(1, discussRequests.get());
        assertEquals(0, reviewRequests.get());
        assertFalse(task.getMessageBlocks().toString().contains("今日猹评"));
    }

    @Test
    public void explicitPostOffOverridesLegacyPublish() {
        Map<String, String> environment = accountWithAiDisabled();
        environment.put("WATCHA_PUBLISH", "true");
        questTask(environment).run();

        assertEquals(0, questFetches.get());
        assertEquals(0, reviewRequests.get());
        assertEquals(0, discussRequests.get());
    }

    @Test
    public void newPostSwitchWorksWithInvalidReminderAndLegacyOff() {
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH", "false");
        environment.put("WATCHA_REVIEW_REMINDER", "maybe");
        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals(1, discussRequests.get());
        assertEquals(0, reviewRequests.get());
        String message = task.getMessageBlocks().get(1).toString();
        assertTrue(message.contains("配置有误：WATCHA_REVIEW_REMINDER"));
        assertFalse(message.contains("今日猹评"));
    }

    @Test
    public void incompletePostConfigurationStillGivesReviewEntry() {
        Map<String, String> environment = account();
        environment.put("WATCHA_PUBLISH_POST", "true");
        environment.put("AI_MODEL", "test-model");
        environment.put("WATCHA_REVIEW_REMINDER", "true");
        productIds = new int[0];
        WatchaCheckInTask task = questTask(environment);
        task.run();

        String message = task.getMessageBlocks().get(1).toString();
        assertTrue(message.contains("文案接口配置不完整"));
        assertTrue(message.contains(baseUrl + "/quest"));
        assertEquals(0, aiRequests.get());
        assertEquals(0, discussRequests.get());
    }

    // ==================== 令牌续期（15 分钟令牌 vs 25 分钟延迟） ====================

    /**
     * 线上实况：access_token 只有 15 分钟（iat→exp 恰好 900 秒），而猹评随机延迟最长 25 分钟。
     * 2026-12-12 那条失败就是提交时令牌已过期 9 分 13 秒，站点回「用户未登录或令牌无效」。
     * 这里让登录签发的令牌只剩 60 秒（落在 120 秒余量内），验证提交前会自动换新令牌。
     */
    @Test
    public void 令牌快过期时提交前自动换新() {
        accessTokenTtlSeconds = 60;
        refreshFail = false;
        // 站点真的会拒收过期令牌，否则「有没有换」在测试里测不出来。
        rejectExpiredJwt = true;

        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        environment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("快过期就该换令牌，实际一次都没换", 1, refreshRequests.get());
        assertEquals("换到新令牌后猹评应当提交成功", 1, reviewPosts.get());
        assertTrue("请求体里要带 refresh_token 字段：" + refreshBodies,
                refreshBodies.get(0).contains("refresh_token"));
        String auth = reviewAuth.get() == null ? "" : reviewAuth.get();
        assertTrue("提交时应当用新令牌，实际：" + auth, auth.startsWith("Bearer "));
        assertEquals("签到成功、猹评也成功，不该报异常", SiteResult.OK,
                task.getNotificationSection().getResult());
    }

    /**
     * 兜底路径：本地判断放过去了（时钟偏差、请求恰好卡在过期那一刻），服务端仍回 401。
     * 这时强制换一次令牌再重试，不能白丢一条猹评。
     */
    @Test
    public void 服务端判令牌无效时换新令牌重试一次() {
        // 非 JWT 的令牌让本地判断直接跳过，只留下「被拒后重试」这一条路径。
        accessTokenTtlSeconds = 0;
        rejectReviewPosts.set(1);

        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        environment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("被拒后应当换一次令牌", 1, refreshRequests.get());
        assertEquals("重试应当让猹评最终发出去", 1, reviewPosts.get());
        assertTrue("换新后，余额等后续请求也要用新令牌", reviewAuth.get().equals(balanceAuth.get()));
        assertEquals("不该因为一次 401 就判失败", SiteResult.OK,
                task.getNotificationSection().getResult());
    }

    /**
     * refresh_token 也换不到（已过期或被吊销）时，不能假装成功：要如实标成「签到成功但某项没做完」。
     */
    @Test
    public void 换不到令牌时如实报部分未完成() {
        accessTokenTtlSeconds = 0;
        refreshFail = true;
        rejectReviewPosts.set(1);

        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        environment.put("WATCHA_PUBLISH_REVIEW", "true");
        environment.put("WATCHA_REVIEW_FORCE", "true");
        environment.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        environment.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");

        WatchaCheckInTask task = questTask(environment);
        task.run();

        assertEquals("换不到令牌就不该发出猹评", 0, reviewPosts.get());
        assertEquals("签到成功、猹评失败，应当是 PARTIAL 而不是「签到失败」",
                SiteResult.PARTIAL, task.getNotificationSection().getResult());
        assertTrue("要计入异常数", task.getNotificationSection().failed());
    }

    /**
     * 复用会话的主路径：会话文件里的 access_token 是上一次运行签发的，正常已经过期。
     * 必须「先换令牌，再用换到的令牌探活并开始签到」——2026-12-13 那轮就是在这里返回了旧令牌：
     * 探活内部换了令牌却把结果丢掉，activeToken 被覆盖成过期值，接着 30 秒节流内所有请求
     * 都带着过期令牌，签到、瓜子、任务进度全线 401「用户未登录或令牌无效」。
     */
    @Test
    public void 过期会话先换令牌再用新令牌签到() throws Exception {
        writeSessionFile(watchaJwt(-60, "expired"), "refresh-token");
        refreshFail = false;
        // 站点真的拒收过期令牌，否则「用的是新令牌还是旧令牌」在测试里区分不出来。
        rejectExpiredJwt = true;

        Map<String, String> environment = account();
        environment.put("WATCHA_AUTO_REVIEW", "false");

        WatchaCheckInTask task = task(environment);
        task.run();

        assertEquals("应当用 refresh_token 换一次令牌", 1, refreshRequests.get());
        assertNull("换到令牌就不该再送密码登录", loginBody.get());
        assertEquals(1, checkInRequests.get());
        assertEquals("签到应当成功", SiteResult.OK, task.getNotificationSection().getResult());
        assertTrue("要如实写出签到成功：" + task.getMessageBlocks(),
                task.getMessageBlocks().toString().contains("签到结果：签到成功"));
        assertFalse("不该出现未登录：" + task.getMessageBlocks(),
                task.getMessageBlocks().toString().contains("未登录"));
    }

    /** 把会话文件按线上格式落盘，供「复用已有会话」的用例起步。 */
    private void writeSessionFile(String accessToken, String refreshToken) throws Exception {
        JSONObject session = JSONUtil.createObj()
                .set("access_token", accessToken)
                .set("refresh_token", refreshToken)
                .set("saved_at", System.currentTimeMillis() - 86400000L);
        java.nio.file.Files.write(new java.io.File(stateDir, "watcha-session.json").toPath(),
                session.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static final String PRODUCT_7 = "面向科研人员。提供深度检索，还没写清推荐依据。";
    private static final String PRODUCT_8 = "面向排盘学习者。重点是时间规则，没有写明起算日期。";
    private static final String POST_TITLE = "时间规则从哪一天起算";
    private static final String POST_BODY = "我试了这款面向排盘学习者的工具，拿自己会排的例子对了一下时间规则。排盘时我最在意的还是起算日期，口径对不上，后面的结果就得重新核。大家碰到这种情况怎么处理？";
    private static final String POST_FOR_PRODUCT_7 = "我用过这款面向科研人员的工具，试了拿同一个问题换个问法继续检索。相关内容找起来顺了一些，不过我用下来还是会核对推荐依据，不能只看结论。";

    private WatchaCheckInTask task(Map<String, String> environment) {
        return new WatchaCheckInTask(environment, baseUrl);
    }

    private WatchaCheckInTask questTask(Map<String, String> environment) {
        enableQuestServer();
        return new WatchaCheckInTask(environment, baseUrl, new WatchaPause() {
            @Override
            public void betweenActions() {
                pauses.incrementAndGet();
            }
        });
    }

    private Map<String, String> accountWithAi() {
        Map<String, String> environment = account();
        environment.put("WATCHA_PUBLISH_POST", "true");
        environment.put("WATCHA_AUTO_REVIEW", "true");
        // 发帖有周节奏（可能整周不写、也可能今天不轮到）。这些用例验的是发帖链路本身，
        // 不是节奏，固定成强制发一篇，否则断言会随「今天跑的是哪一天」飘。
        environment.put("WATCHA_POST_FORCE", "true");
        environment.put("AI_BASE_URL", baseUrl + "/v1");
        environment.put("AI_API_KEY", "ai-test-key");
        environment.put("AI_MODEL", "test-model");
        environment.put("AI_SEARCH_URL", baseUrl + "/search");
        return environment;
    }

    private Map<String, String> accountWithAiDisabled() {
        Map<String, String> environment = accountWithAi();
        environment.put("WATCHA_PUBLISH_POST", "false");
        environment.put("WATCHA_AUTO_REVIEW", "false");
        return environment;
    }

    private void enableQuestServer() {
        if (questServerEnabled) {
            return;
        }
        questServerEnabled = true;
        server.createContext("/api/v2/quests/", this::handleQuest);
        server.createContext("/api/v2/products/", this::handleProduct);
        server.createContext("/api/v2/products", this::handleProductList);
        server.createContext("/api/v2/discuss/posts", this::handleDiscuss);
        server.createContext("/api/v2/reviews/", this::handleReplies);
        server.createContext("/v1/chat/completions", this::handleAi);
        server.createContext("/v1/responses", exchange -> {
            nativeSearchRequests.incrementAndGet();
            json(exchange, 500, "{\"error\":{\"message\":\"unexpected native search\"}}");
        });
        server.createContext("/search", this::handleSearch);
        server.createContext("/api/v2/users/10174946/posts", this::handleUserPosts);
        server.createContext("/api/v2/infra/external-resources/image", this::handleMirror);
        server.createContext("/api/v2/notifications", this::handleNotifications);
        server.createContext("/site", this::handleTrialSite);
    }

    /**
     * 站内通知。测试只关心「有没有一条警告」，所以用两个开关控制：
     * {@link #warningNotice} 有值时返回一条正文与它相同的警告推送。
     */
    private void handleNotifications(HttpExchange exchange) throws IOException {
        readBody(exchange);
        notificationRequests.incrementAndGet();
        if (notificationStatus != 200) {
            json(exchange, notificationStatus,
                    "{\"statusCode\":" + notificationStatus + ",\"message\":\"通知服务暂不可用\"}");
            return;
        }
        JSONArray items = new JSONArray();
        if (!warningNotice.isEmpty()) {
            items.add(JSONUtil.createObj()
                    .set("id", 8001)
                    .set("create_at", warningCreatedAt)
                    .set("category", "push")
                    .set("data", JSONUtil.createObj().set("content", warningNotice)));
        }
        json(exchange, 200, JSONUtil.createObj()
                .set("statusCode", 200)
                .set("data", JSONUtil.createObj().set("items", items))
                .toString());
    }

    private Map<String, String> account() {
        Map<String, String> environment = new HashMap<>();
        environment.put("WATCHA_USERNAME", "user@example.com");
        environment.put("WATCHA_PASSWORD", "secret-password");
        // 状态目录指到临时目录，别让测试读到真实的会话和台账
        environment.put("WATCHA_STATE_DIR", stateDir.getParentFile().getParent());
        return environment;
    }

    private void handleLogin(HttpExchange exchange) throws IOException {
        loginBody.set(readBody(exchange));
        if (loginStatus != 200) {
            json(exchange, loginStatus, "{\"statusCode\":" + loginStatus + ",\"message\":\"" + loginMessage + "\"}");
            return;
        }
        json(exchange, 200, "{\"statusCode\":200,\"data\":{\"access_token\":\"" + accessToken()
                + "\",\"refresh_token\":\"refresh-token\"}}");
    }

    /**
     * refresh_token 换令牌。真站点换过一次不会轮换 refresh_token（实测响应里的值与请求相同），
     * 这里照这个行为模拟；{@link #refreshFail} 为真时模拟换令牌失败。
     */
    private void handleRefreshToken(HttpExchange exchange) throws IOException {
        String body = readBody(exchange);
        refreshRequests.incrementAndGet();
        refreshBodies.add(body);
        if (refreshFail) {
            json(exchange, 401, "{\"statusCode\":401,\"message\":\"刷新令牌失败\"}");
            return;
        }
        json(exchange, 200, "{\"statusCode\":200,\"data\":{\"access_token\":\""
                + token(refreshedTokenTtlSeconds, "refresh")
                + "\",\"refresh_token\":\"refresh-token\",\"token_type\":\"access\"}}");
    }

    /**
     * 登录时该发的 access_token。
     * <p>
     * {@link #accessTokenTtlSeconds} 为 0 时沿用固定的字面量（既有用例都按它断言，
     * 那种 token 不是 JWT，续期逻辑会主动跳过，行为与改动前一致）。
     * 给正数则签发一个真 JWT，寿命就是那个秒数，用来驱动「快过期就换新的」这条路径。
     */
    private String accessToken() {
        if (accessTokenTtlSeconds <= 0) {
            return "login-token";
        }
        return token(accessTokenTtlSeconds, "login");
    }

    private String token(int ttlSeconds, String kind) {
        tokenIssued.incrementAndGet();
        return watchaJwt(ttlSeconds, kind);
    }

    /** 造一个只有 payload 有意义的三段式 JWT；本地与测试都只读 exp，不校验签名。 */
    private static String watchaJwt(int expiresInSeconds, String kind) {
        java.util.Base64.Encoder encoder = java.util.Base64.getUrlEncoder().withoutPadding();
        String header = encoder.encodeToString("{\"alg\":\"HS256\"}".getBytes(StandardCharsets.UTF_8));
        long exp = System.currentTimeMillis() / 1000L + expiresInSeconds;
        String payload = encoder.encodeToString(("{\"id\":10174946,\"kind\":\"" + kind
                + "\",\"exp\":" + exp + "}").getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + ".signature";
    }

    /**
     * 请求头里的令牌是不是已经过期（或解不出 exp）。
     * <p>
     * 用来模拟服务端真正会拒收过期令牌，而不是「随便什么令牌都放行」——
     * 否则「有没有换令牌」这件事在测试里根本测不出来。
     */
    private static boolean expiredJwt(String authorization) {
        if (authorization == null) {
            return true;
        }
        String token = authorization.replaceFirst("(?i)^Bearer\\s+", "").trim();
        long expiresAt = WatchaSession.expiresAt(token);
        return expiresAt <= 0 ? token.startsWith("expired-") : expiresAt <= System.currentTimeMillis() / 1000L;
    }

    private void handleUser(HttpExchange exchange) throws IOException {
        readBody(exchange);
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        authorization.set(auth);
        if (rejectExpiredJwt && expiredJwt(auth)) {
            unauthorized(exchange);
            return;
        }
        json(exchange, 200, "{\"statusCode\":200,\"data\":{\"id\":10174946,\"nickname\":\"观猹用户\",\"username\":\"watcha-user\"}}");
    }

    /** 线上语义：令牌过期后任何鉴权请求都回 401「用户未登录或令牌无效」。 */
    private void unauthorized(HttpExchange exchange) throws IOException {
        json(exchange, 401, "{\"statusCode\":401,\"code\":\"UNAUTHORIZED\",\"message\":\"用户未登录或令牌无效\"}");
    }

    private void handleUserPosts(HttpExchange exchange) throws IOException {
        readBody(exchange);
        if (userPostsFail) {
            json(exchange, 500, "{\"statusCode\":500,\"message\":\"busy\"}");
            return;
        }
        JSONArray items = new JSONArray();
        if (postedToday) {
            items.add(JSONUtil.createObj()
                    .set("id", 31)
                    .set("title", "今天的帖子")
                    .set("product_id", postedProductId)
                    .set("create_at", todayIso()));
        }
        if (postedYesterday) {
            items.add(JSONUtil.createObj()
                    .set("id", 30)
                    .set("title", "昨天的帖子")
                    .set("product_id", postedProductId)
                    .set("create_at", yesterdayIso()));
        }
        json(exchange, 200, JSONUtil.createObj()
                .set("statusCode", 200)
                .set("data", JSONUtil.createObj().set("count", items.size()).set("items", items))
                .toString());
    }

    private static String todayIso() {
        return java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))
                .toInstant().toString();
    }

    private static String yesterdayIso() {
        return java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))
                .minusDays(1).toInstant().toString();
    }

    private void handleToday(HttpExchange exchange) throws IOException {
        readBody(exchange);
        authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
        if (authRejected(exchange)) {
            return;
        }
        int streak = checkedIn ? 4 : 3;
        json(exchange, 200, "{\"statusCode\":200,\"data\":{\"checked_in\":" + checkedIn + ",\"streak_days\":" + streak + "}}");
    }

    private void handleCheckIn(HttpExchange exchange) throws IOException {
        readBody(exchange);
        if (!"POST".equals(exchange.getRequestMethod())) {
            json(exchange, 405, "{\"statusCode\":405,\"message\":\"method not allowed\"}");
            return;
        }
        if (authRejected(exchange)) {
            return;
        }
        checkInRequests.incrementAndGet();
        checkedIn = true;
        authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
        json(exchange, 200, "{\"statusCode\":200,\"data\":{\"reward_count\":8,\"streak_days\":5}}");
    }

    /**
     * 线上所有鉴权接口共用一道网关：令牌一过期，读资料、签到、余额、任务进度统统 401。
     * 打开 {@link #rejectExpiredJwt} 后照这个行为模拟，否则「复用会话时用的是新令牌还是旧令牌」
     * 只在 /users/me 这一个接口上体现得出来，其它路径会假装正常。
     */
    private boolean authRejected(HttpExchange exchange) throws IOException {
        if (rejectExpiredJwt && expiredJwt(exchange.getRequestHeaders().getFirst("Authorization"))) {
            unauthorized(exchange);
            return true;
        }
        return false;
    }

    private void handleBalances(HttpExchange exchange) throws IOException {
        readBody(exchange);
        if (authRejected(exchange)) {
            return;
        }
        balanceAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
        int count = balanceRequests.incrementAndGet();
        if (balanceFailsAfterFirst && count > 1) {
            json(exchange, 500, "{\"statusCode\":500,\"message\":\"busy\"}");
            return;
        }
        int amount = 120 + (checkInRequests.get() > 0 ? 8 : 0) + claimedGuazi.get();
        json(exchange, 200, "{\"statusCode\":200,\"data\":{\"balances\":[{\"promotion_name\":\"瓜子\",\"amount\":"
                + amount + "},{\"promotion_name\":\"其他\",\"amount\":1}]}}");
    }

    private void handleQuest(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String body = readBody(exchange);
        if (path.endsWith("/receive")) {
            receiveRequests.incrementAndGet();
            dailyReceived = true;
            json(exchange, 200, "{\"statusCode\":200,\"data\":{}}");
            return;
        }
        if (path.endsWith("/claim-reward")) {
            claimPaths.add(path);
            claimBodies.add(body);
            if (claimFails) {
                json(exchange, 500, "{\"statusCode\":500,\"message\":\"领奖服务暂不可用\"}");
                return;
            }
            if (path.contains("/completion-items/review_1/")) {
                reviewItemClaimed = true;
                claimedGuazi.addAndGet(30);
            } else if (path.contains("/completion-items/posting_1/")) {
                postingClaimed = true;
                claimedGuazi.addAndGet(15);
            } else {
                dailyClaimed = true;
                claimedGuazi.addAndGet(30);
            }
            json(exchange, 200, "{\"statusCode\":200,\"data\":{}}");
            return;
        }
        questFetches.incrementAndGet();
        if (questFetchFailAfter > 0 && questFetches.get() > questFetchFailAfter) {
            json(exchange, 500, "{\"statusCode\":500,\"message\":\"任务进度暂不可用\"}");
            return;
        }
        json(exchange, 200, questPayload());
        weeklyPostCount += pendingPosts;
        pendingPosts = 0;
    }

    /** 产品列表，给「顺手用过的」那条路径挑目标用。 */
    private void handleProductList(HttpExchange exchange) throws IOException {
        readBody(exchange);
        JSONArray items = new JSONArray();
        for (int id : new int[]{8, 9}) {
            items.add(JSONUtil.createObj()
                    .set("id", id)
                    .set("name", id == 8 ? "时者" : "旁通")
                    .set("website_url", baseUrl + "/site"));
        }
        json(exchange, 200, JSONUtil.createObj()
                .set("statusCode", 200)
                .set("data", JSONUtil.createObj().set("items", items))
                .toString());
    }

    private void handleProduct(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        // 请求体只读一次：再读一次会把流读空，客户端看到的是「Unexpected end of file」
        String requestBody = readBody(exchange);
        int id = productId(path);
        if (path.endsWith("/reviews/user")) {
            String body = myReviewExists
                    ? "{\"statusCode\":200,\"data\":{\"reviews\":[{\"id\":9001}]}}"
                    : "{\"statusCode\":200,\"data\":{\"reviews\":[]}}";
            json(exchange, 200, body);
            return;
        }
        if (path.contains("/reviews")) {
            reviewRequests.incrementAndGet();
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                reviewAuth.set(auth);
                // 线上语义：令牌过期后提交返回 401「用户未登录或令牌无效」。
                // 打开这个开关后，用例就能区分「真的换了令牌」与「只是没报错」。
                if (rejectExpiredJwt && expiredJwt(auth)) {
                    json(exchange, 401, "{\"statusCode\":401,\"code\":\"UNAUTHORIZED\","
                            + "\"message\":\"用户未登录或令牌无效\"}");
                    return;
                }
                // 无条件拒收前 N 次：验证「401 后换令牌重试一次」这条兜底路径。
                if (rejectReviewPosts.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                    json(exchange, 401, "{\"statusCode\":401,\"code\":\"UNAUTHORIZED\","
                            + "\"message\":\"用户未登录或令牌无效\"}");
                    return;
                }
                if (!reviewRejectMessage.isEmpty()) {
                    // 线上实况：提交猹评时站点返回「你已被监猹委封禁，解封时间 …」。
                    json(exchange, 403, JSONUtil.createObj()
                            .set("statusCode", 403)
                            .set("message", reviewRejectMessage).toString());
                    return;
                }
                reviewBody.set(requestBody);
                reviewPosts.incrementAndGet();
                if (creditPublishedReview) {
                    product7Reviewed = true;
                }
                myReviewExists = !delayReviewVisibility;
                json(exchange, 200, omitReviewId ? "{\"statusCode\":200,\"data\":{}}" : "{\"statusCode\":200,\"data\":{\"id\":9001}}");
                return;
            }
            // 回评目标：一条别人写的、内容和时间都合格的猹评。
            JSONArray items = new JSONArray();
            if (replyTargetExists) {
                items.add(JSONUtil.createObj()
                        .set("id", 7001)
                        .set("user_id", 20250101)
                        .set("reply_count", 0)
                        .set("is_deleted", false)
                        .set("create_at", java.time.Instant.now().minusSeconds(3600).toString())
                        .set("content", "这款工具我用了一周，界面清爽，导出速度也稳定，"
                                + "就是批量处理的时候偶尔要等一会儿，整体还算顺手，"
                                + "希望后面能把快捷键做得更统一一点。")
                        .set("user", JSONUtil.createObj().set("nickname", "路人甲")));
            }
            json(exchange, 200, JSONUtil.createObj()
                    .set("statusCode", 200)
                    .set("data", JSONUtil.createObj().set("items", items))
                    .toString());
            return;
        }
        String name = id == 8 ? "时者" : "切问";
        String description = thinProducts ? "一个工具。" : (id == 8 ? PRODUCT_8 : PRODUCT_7);
        JSONObject product = JSONUtil.createObj()
                .set("id", id)
                .set("name", name)
                .set("slogan", "看看它解决什么")
                .set("description", description)
                .set("categories", JSONUtil.createArray().put(JSONUtil.createObj().set("name", "效率工具")))
                .set("website_url", baseUrl + "/site")
                .set("image_url", baseUrl + "/site/cover.png");
        json(exchange, 200, JSONUtil.createObj().set("statusCode", 200).set("data", product).toString());
    }

    private void handleDiscuss(HttpExchange exchange) throws IOException {
        discussBody.set(readBody(exchange));        discussRequests.incrementAndGet();
        if (postProgressLags) {
            pendingPosts++;
        } else {
            weeklyPostCount++;
        }
        json(exchange, 200, "{\"statusCode\":200,\"data\":{\"id\":21}}");
    }

    /**
     * 回评接口：{@code /api/v2/reviews/{id}/replies}。
     * <p>
     * GET 用来判「我回没回过」，POST 才是真的提交。
     */
    private void handleReplies(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String body = readBody(exchange);
        if (!path.endsWith("/replies")) {
            json(exchange, 404, "{\"statusCode\":404,\"message\":\"not found\"}");
            return;
        }
        if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            replyPosts.incrementAndGet();
            replyBody.set(body);
            json(exchange, 200, "{\"statusCode\":200,\"data\":{\"id\":7100}}");
            return;
        }
        // 还没回过：空列表。回过之后如果同一目标再被挑中会被拦，这里不需要模拟。
        json(exchange, 200, "{\"statusCode\":200,\"data\":{\"items\":[]}}");
    }

    /** 试用采集用的假官网，带 og:image。 */
    private void handleTrialSite(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.endsWith("/cover.png")) {
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            byte[] bytes = new byte[]{(byte) 0x89, 'P', 'N', 'G'};
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
            return;
        }
        html(exchange, 200, "<html><head><title>切问官网</title>"
                + "<meta property=\"og:image\" content=\"" + baseUrl + "/site/cover.png\">"
                + "<meta name=\"description\" content=\"面向科研人员的检索工具\">"
                + "</head><body><h1>切问</h1><p>深度检索，整理依据</p></body></html>");
    }

    private void handleMirror(HttpExchange exchange) throws IOException {
        mirrorCalls.incrementAndGet();
        json(exchange, 200, "{\"statusCode\":200,\"data\":{\"url\":"
                + "\"https://tos.watcha.cn/external-images/test/hash.png\"}}");
    }

    private void handleAi(HttpExchange exchange) throws IOException {
        String request = readBody(exchange);
        // 回评的提示词也以「体裁：猹评底下的回复」开头，必须先判它，否则会被猹评分支截走。
        if (request.contains("体裁：猹评底下的回复")) {
            aiBodies.add(request);
            aiRequests.incrementAndGet();
            JSONObject payload = JSONUtil.createObj()
                    .set("reply", "你说的导出卡顿我也遇到过，关掉其它标签页之后会顺一些。");
            JSONObject message = JSONUtil.createObj().set("content", payload.toString());
            json(exchange, 200, JSONUtil.createObj().set("choices",
                    JSONUtil.createArray().put(JSONUtil.createObj().set("message", message))).toString());
            return;
        }
        if (request.contains("体裁：猹评")) {
            aiBodies.add(request);
            aiRequests.incrementAndGet();
            json(exchange, 200, reviewAiResponse(request));
            return;
        }
        aiRequests.incrementAndGet();
        aiBodies.add(request);
        aiAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
        if ("error".equals(aiMode)
                || ("mainError".equals(aiMode) && request.contains("\"model\":\"test-model\""))) {
            json(exchange, 500, "{\"error\":{\"message\":\"busy\"}}");
            return;
        }
        String body = request.contains("面向科研人员") ? POST_FOR_PRODUCT_7 : POST_BODY;
        if ("banned".equals(aiMode)) {
            body = "亲测很好用。";
        }
        JSONObject content = JSONUtil.createObj().set("title", POST_TITLE)
                .set("paragraphs", JSONUtil.createArray().put(body));
        String text = content.toString();
        if ("unparsablePost".equals(aiMode) && request.contains("\"model\":\"test-model\"")) {
            // 主模型只回了一段说明，完全不是 JSON，模拟线上偶发的「返回内容无法读取」
            text = "抱歉，这次我直接说说自己的感受吧，没用过就先不评价了。";
        }
        JSONObject message = JSONUtil.createObj().set("content", text);
        JSONArray choices = JSONUtil.createArray().put(JSONUtil.createObj().set("message", message));
        json(exchange, 200, JSONUtil.createObj().set("choices", choices).toString());
    }

    /**
     * 按提示词里要求的段数和字数生成一条猹评，形状必须和计划一致，否则本地校验会打回。
     */
    private String reviewAiResponse(String request) {
        int paragraphs = 2;
        int min = 60;
        int max = 200;
        Matcher matcher = Pattern.compile("写 (\\d+) 段，合计约 \\d+ 个字（(\\d+) 到 (\\d+) 字之间）")
                .matcher(request);
        if (matcher.find()) {
            paragraphs = Integer.parseInt(matcher.group(1));
            min = Integer.parseInt(matcher.group(2));
            max = Integer.parseInt(matcher.group(3));
        }
        int target = Math.max(min, Math.min(max, (min + max) / 2));
        String fill = "offTopic".equals(aiMode) ? "等水烧开还得好一会儿，索性把门口那双鞋洗了晾上。"
                : "我用切问把同一批资料过了两遍，第二遍明显快一些。";
        StringBuilder all = new StringBuilder();
        while (all.length() < target) {
            all.append(fill);
        }
        String text = all.substring(0, target);
        JSONArray lines = JSONUtil.createArray();
        int each = Math.max(1, text.length() / paragraphs);
        for (int index = 0; index < paragraphs; index++) {
            int from = index * each;
            int to = index == paragraphs - 1 ? text.length() : Math.min(text.length(), from + each);
            lines.add(text.substring(from, to));
        }
        JSONObject payload = JSONUtil.createObj().set("paragraphs", lines).set("heading", "用了一周的感受");
        return JSONUtil.createObj()
                .set("choices", JSONUtil.createArray().put(
                        JSONUtil.createObj().set("message", JSONUtil.createObj().set("content", payload.toString()))))
                .toString();
    }

    private void handleSearch(HttpExchange exchange) throws IOException {
        searchRequests.incrementAndGet();
        searchQueries.add(URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8));
        if (searchFails) {
            html(exchange, 503, "<html><body>search unavailable</body></html>");
            return;
        }
        StringBuilder page = new StringBuilder("<ol>");
        for (int index = 1; index <= 3; index++) {
            page.append("<li class='b_algo'><h2><a href='https://example.com/product").append(index)
                    .append("'>产品官网 ").append(index).append("</a></h2><div class='b_caption'><p>")
                    .append("官网资料补充：可对任务结果进一步核对。").append("</p></div></li>");
        }
        html(exchange, 200, page.append("</ol>").toString());
    }

    private static void html(HttpExchange exchange, int status, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private String questPayload() {
        JSONObject items = JSONUtil.createObj();
        items.set("daily.product_review", dailyQuest());
        items.set("weekly.review", weeklyQuest(17, "每周猹评", "review", product7Reviewed ? 1 : 0,
                product7Reviewed, reviewItemClaimed));
        items.set("weekly.posting", weeklyQuest(18, "每周发帖", "posting", weeklyPostCount,
                weeklyPostCount >= 1, postingClaimed));
        return JSONUtil.createObj()
                .set("statusCode", 200)
                .set("data", JSONUtil.createObj().set("items", items))
                .toString();
    }

    private JSONObject dailyQuest() {
        String status;
        if (dailyReceivable && !dailyReceived) {
            status = "receivable";
        } else if (!product7Reviewed) {
            status = "in_progress";
        } else if (!dailyClaimed) {
            status = "claimable";
        } else {
            status = "completed";
        }
        JSONArray ids = new JSONArray();
        if (!productIdsOnlyAfterReceive || dailyReceived) {
            for (int id : productIds) {
                ids.add(id);
            }
        }
        return JSONUtil.createObj()
                .set("quest_id", 19)
                .set("name", "每日产品猹评")
                .set("status", status)
                .set("quest_instance_id", 100)
                .set("state", JSONUtil.createObj().set("product_ids", ids).set("reviewed", product7Reviewed))
                .set("reward", guazi(30))
                .set("completion_items", new JSONArray());
    }

    private static JSONObject guazi(int count) {
        JSONObject item = JSONUtil.createObj()
                .set("type", "asset")
                .set("template_id", 103)
                .set("promotion_name", "瓜子")
                .set("count", count);
        return JSONUtil.createObj().set("items", JSONUtil.createArray().put(item));
    }

    private static JSONObject weeklyQuest(int questId, String name, String itemPrefix, int count,
                                           boolean firstDone, boolean firstClaimed) {
        JSONArray completion = new JSONArray();
        String label = "review".equals(itemPrefix) ? "猹评" : "帖子";
        for (int tier = 1; tier <= 3; tier++) {
            String itemStatus = "in_progress";
            if (tier == 1 && firstDone) {
                itemStatus = firstClaimed ? "claimed" : "claimable";
            }
            completion.add(JSONUtil.createObj()
                    .set("item_id", itemPrefix + "_" + tier)
                    .set("title", "发布 " + tier + " 篇" + label)
                    .set("reward", guazi("review".equals(itemPrefix) ? 30 : 15))
                    .set("status", itemStatus)
                    .set("progress", JSONUtil.createObj().set("current", Math.min(count, tier)).set("target", tier)));
        }
        return JSONUtil.createObj()
                .set("quest_id", questId)
                .set("name", name)
                .set("status", "in_progress")
                .set("quest_instance_id", questId == 17 ? 101 : 102)
                .set("state", JSONUtil.createObj().set("count", count))
                .set("completion_items", completion);
    }

    private static int productId(String path) {
        String rest = path.substring(path.indexOf("/products/") + "/products/".length());
        int slash = rest.indexOf('/');
        return Integer.parseInt(slash < 0 ? rest : rest.substring(0, slash));
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream input = exchange.getRequestBody()) {
            byte[] buffer = new byte[1024];
            int length;
            while ((length = input.read(buffer)) >= 0) {
                output.write(buffer, 0, length);
            }
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private Map<String, String> reviewConfig() {
        Map<String, String> cfg = accountWithAiDisabled();
        cfg.put("WATCHA_PUBLISH_REVIEW", "true");
        cfg.put("WATCHA_REVIEW_FORCE", "true");
        cfg.put("WATCHA_REVIEW_DELAY_MINUTES", "0");
        cfg.put("WATCHA_REPLY_RATE", "0");
        cfg.put("WATCHA_REVIEW_OFF_QUEST_RATE", "0");
        return cfg;
    }

    @Test
    public void switchingAccountsRequiresNewLoginAndKeepsOriginalSession() {
        Map<String, String> cfg = accountWithAiDisabled();
        task(cfg).run();
        loginBody.set(null);
        cfg.put("WATCHA_USERNAME", "other@example.com");
        task(cfg).run();
        assertEquals("other@example.com", JSONUtil.parseObj(loginBody.get()).getStr("account"));
        loginBody.set(null);
        task(accountWithAiDisabled()).run();
        assertNull(loginBody.get());
    }

    @Test
    public void legacyRestrictionWithBrokenDateStopsSubmission() throws Exception {
        Map<String, String> cfg = reviewConfig();
        java.nio.file.Path old = java.nio.file.Path.of(cfg.get("WATCHA_STATE_DIR"), "watcha-restriction.json");
        String invalid = "{\"since\":\"bad\",\"until\":\"2099-01-01T00:00:00Z\"}";
        java.nio.file.Files.writeString(old, invalid);
        questTask(cfg).run();
        assertEquals(0, reviewPosts.get());
        assertEquals(0, aiRequests.get());
        assertEquals(invalid, java.nio.file.Files.readString(old));
    }

    @Test
    public void reviewIdInResponseWinsOverDelayedListing() {
        delayReviewVisibility = true;
        questTask(reviewConfig()).run();
        new WatchaCheckInTask(reviewConfig(), baseUrl, WatchaPause.NONE).run();
        assertEquals(1, reviewPosts.get());
        assertEquals(1, WatchaReviewLedger.load(new java.io.File(stateDir, "watcha-review-ledger.json")).publishedCount());
    }

    @Test
    public void delayedReviewIsRecoveredAcrossRunsWithoutResubmission() {
        delayReviewVisibility = true;
        omitReviewId = true;
        Map<String, String> cfg = reviewConfig();
        java.io.File file = new java.io.File(stateDir, "watcha-review-ledger.json");
        assertEquals(SiteResult.PARTIAL, questTask(cfg).run().getNotificationSection().getResult());
        assertTrue(WatchaReviewLedger.load(file).pendingProduct() > 0);
        new WatchaCheckInTask(cfg, baseUrl, WatchaPause.NONE).run();
        assertEquals(1, reviewPosts.get());
        myReviewExists = true;
        new WatchaCheckInTask(cfg, baseUrl, WatchaPause.NONE).run();
        assertEquals(1, reviewPosts.get());
        assertEquals(0, WatchaReviewLedger.load(file).pendingProduct());
        assertEquals(1, WatchaReviewLedger.load(file).publishedCount());
    }

    @Test
    public void dryRunWithImageNeverMirrorsOrPublishes() {
        Map<String, String> cfg = reviewConfig();
        cfg.put("WATCHA_REVIEW_DRY_RUN", "true");
        int product = 1;
        while (product == 8 || !WatchaReviewPlan.planForced(java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")),
                product, 0, WatchaReviewPlan.Persona.MEDIUM).image) {
            product++;
        }
        productIds = new int[]{product};
        WatchaCheckInTask task = questTask(cfg);
        task.run();
        assertTrue(task.getMessageBlocks().toString().contains("（试运行，未提交）"));
        assertFalse(task.getMessageBlocks().toString().contains("形状："));
        assertTrue(aiRequests.get() > 0);
        assertEquals(0, reviewPosts.get());
        assertEquals(0, mirrorCalls.get());
    }

    @Test
    public void delaysFitRemainingSiteBudget() {
        WatchaCheckInTask task = task(reviewConfig());
        task.setDeadlineNanos(System.nanoTime() + java.time.Duration.ofMinutes(25).toNanos());
        assertEquals(6, task.cappedDelay(20, 4));
        assertEquals(12, task.cappedDelay(25, 2));
        task.setDeadlineNanos(System.nanoTime() + java.time.Duration.ofSeconds(70).toNanos());
        assertEquals(0, task.cappedDelay(25, 2));
    }

    @Test
    public void failedDraftIsPartialAndNeverSubmitted() {
        aiMode = "offTopic";
        WatchaCheckInTask task = questTask(reviewConfig());
        task.run();
        assertEquals(1, checkInRequests.get());
        assertEquals(2, aiRequests.get());
        assertEquals(0, reviewPosts.get());
        assertTrue(task.getMessageBlocks().toString().contains("没有带上产品材料"));
        assertEquals(SiteResult.PARTIAL, task.getNotificationSection().getResult());
    }

    @Test
    public void missingPostListNeverCountsAsEmpty() {
        WatchaCheckInTask task = questTask(accountWithAi());
        String path = "/api/v2/users/10174946/posts";
        server.removeContext(path);
        server.createContext(path, exchange -> json(exchange, 200, "{\"statusCode\":200,\"data\":{}}"));
        task.run();
        assertEquals(0, discussRequests.get());
        assertEquals(0, aiRequests.get());
        assertEquals(SiteResult.PARTIAL, task.getNotificationSection().getResult());
    }

    @Test
    public void invalidPostTimeCannotPermitASecondPost() {
        WatchaCheckInTask task = questTask(accountWithAi());
        String path = "/api/v2/users/10174946/posts";
        server.removeContext(path);
        server.createContext(path, exchange -> json(exchange, 200,
                "{\"statusCode\":200,\"data\":{\"items\":[{\"id\":5,\"create_at\":\"bad\"}]}}"));
        task.run();
        assertEquals(0, discussRequests.get());
        assertEquals(SiteResult.PARTIAL, task.getNotificationSection().getResult());
    }

    @Test
    public void failedSignInWillNotProceedToPublish() {
        WatchaCheckInTask task = questTask(reviewConfig());
        String path = "/api/v2/checkins/today";
        server.removeContext(path);
        server.createContext(path, exchange -> json(exchange, 503, "{\"statusCode\":503,\"message\":\"busy\"}"));
        task.run();
        assertEquals(SiteResult.FAILED, task.getNotificationSection().getResult());
        assertEquals(0, aiRequests.get());
        assertEquals(0, reviewPosts.get());
    }

    @Test
    public void missingCheckInStateDoesNotStartWrites() {
        WatchaCheckInTask task = questTask(reviewConfig());
        String path = "/api/v2/checkins/today";
        server.removeContext(path);
        server.createContext(path, exchange -> json(exchange, 200, "{\"statusCode\":200,\"data\":{}}"));
        task.run();
        assertEquals(0, checkInRequests.get());
        assertEquals(0, reviewPosts.get());
        assertEquals(SiteResult.FAILED, task.getNotificationSection().getResult());
    }

    @Test
    public void lostReconciliationDoesNotEraseStrikesOrSubmit() throws Exception {
        java.io.File file = new java.io.File(stateDir, "watcha-review-ledger.json");
        String ledger = "{\"strikes\":1,\"published\":[{\"id\":11,\"product_id\":55,"
                + "\"created_at\":\"2026-10-01T00:00:00Z\"}]}";
        java.nio.file.Files.writeString(file.toPath(), ledger);
        WatchaCheckInTask task = questTask(reviewConfig());
        server.createContext("/api/v2/users/10174946/reviews", exchange ->
                json(exchange, 200, "{\"statusCode\":200,\"data\":{}}"));
        task.run();
        assertEquals(1, checkInRequests.get());
        assertEquals(0, reviewPosts.get());
        assertEquals(0, aiRequests.get());
        assertEquals(SiteResult.PARTIAL, task.getNotificationSection().getResult());
        assertEquals(ledger, java.nio.file.Files.readString(file.toPath()));
    }
}
