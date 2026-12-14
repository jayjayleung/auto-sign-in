package org.jayjay.autosignin.task;

import org.jayjay.autosignin.util.Clock;
import org.jayjay.autosignin.config.Options;
import cn.hutool.core.util.StrUtil;
import org.jayjay.autosignin.state.StateStore;
import org.jayjay.autosignin.util.AiClient;
import org.jayjay.autosignin.util.TextUtil;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.jayjay.autosignin.entity.NotificationSection;

import java.net.HttpCookie;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 西门子工业支持中心签到。
 * <p>
 * 除了每日签到，还会读取每日任务列表并把未完成项逐项做掉：收藏、回帖、评论、发帖、提问、回答。
 * 文案由商城「西游 AI 助手」生成，走同一套 ONEID 账号。
 * <p>
 * 具体动作拆分在 {@link SiemensForumActions} 和 {@link SiemensAnswerActions}，本类只负责编排、
 * 登录签到、抽奖、AI 生成以及风控（同日去重、同类间隔、连续失败熔断）。
 * <p>
 * 这个类有 100 多个方法，按职责分成若干段，阅读时可以按下面的目录跳转
 * （行号会随改动漂移，用编辑器搜索分区标题）：
 * <pre>
 *   会话复用      登录态恢复与保存
 *   签到主流程    run / execute：复用会话 → 签到 → 抽奖 → 每日任务 → 领奖答题
 *   开关判定      SIEMENS_ENABLED / DAILY_TASKS / STORY_POST 的解析
 *   每日任务编排  逐项执行、失败熔断、结果归类、补库、上报
 *   任务列表      拉取站点任务清单、判断待完成项
 *   风控          同日去重、同类提交间隔、任务状态标记
 *   签到与抽奖    签到接口、抽奖、西币汇总
 *   AI 生成       文案生成入口（实现在 {@link SiemensCopywriter}）
 *   登录          密码登录、商城 token、登录结果判定
 *   签到结果判定  判断站点返回是否可信、是否真的签成
 *   请求与工具    HTTP 通道（实现在 {@link SiemensHttp}）、路径、状态标记、文本工具
 * </pre>
 * 真正有状态的逻辑已经外移：{@link SiemensHttp} 管请求与 Cookie，
 * {@link SiemensCopywriter} 管文案与熔断，{@link SiemensContentMatch} 管相关性判定。
 * 留在本类的只有「按什么顺序做什么」。
 */
public class SiemensCheckInTask extends CheckInTask {

    static final String USERNAME_KEY = "SIEMENS_USERNAME";
    static final String PASSWORD_KEY = "SIEMENS_PASSWORD";
    /**
     * 总开关，默认开启。
     * 设为 false 时整个西门子签到（含每日任务）都不执行，通知里也不再出现这一组，
     * 适合临时停掉账号但不删配置。
     */
    static final String ENABLED_KEY = "SIEMENS_ENABLED";
    /** 设为 false 可以只签到、不执行发帖类每日任务。 */
    static final String DAILY_TASKS_KEY = "SIEMENS_DAILY_TASKS";
    /**
     * 设为 false 时跳过故事帖任务。
     * 故事帖要站点人工审核，AI 生成的内容常被判「非原创」驳回，
     * 想彻底不投就关掉这个开关，其余每日任务照常执行。
     */
    static final String STORY_POST_KEY = "SIEMENS_STORY_POST";

    private static final String DEFAULT_SUPPORT_BASE_URL = "https://www.ad.siemens.com.cn";
    private static final String LOGIN_API_PATH = "/api/bff/v1.2/developer/ciam/login/pwd";
    private static final String TASKS_URL = "/MySupport/AjaxAPI/EventTasksAjax.ashx";
    /** 商城西游 AI 助手，用于生成每日任务里的帖子、回答和评论内容。 */
    private static final String AI_CHAT_URL = "https://dida-server.siemens.com.cn/v1/external_chat/qa";
    private static final String MALL_CLIENT_ID = "455ae4c460b858b72ec04825e8296d6180ZM6Q5JnIM";
    private static final String ONEID_ORIGIN = "https://api.oneid.siemens.com.cn";
    private static final String MALL_REFERER = "https://mall.siemens.com.cn/pcweb/xiyouAi?platform=3";

    private static final int TIMEOUT_MILLIS = 30000;
    /**
     * 单条文案生成的超时。
     * <p>
     * 实测单条 2-30 秒，但三个容器早上在同一分钟内起跑、同时打同一个本地网关时，
     * 排队能把主模型推到 60 秒以上并整体超时。放宽到 100 秒，配合失败后换备用模型重试，
     * 让「回帖、评论、回答」这类必须贴合原文的任务有机会做完，而不是一超时就整项跳过。
     */
    private static final int AI_TIMEOUT_MILLIS = 100_000;
    /** 同类提交之间的最小间隔，站点规则要求提问/回答/评论间隔至少 2 分钟。 */
    private static final long MIN_INTERVAL_MILLIS = 120_000L;
    private static final String GROUP_FORUM = "forum";
    private static final String GROUP_ANSWER = "answer";
    /** 连续失败达到上限就停止后续任务，避免风控期间继续请求。 */
    private static final int MAX_CONSECUTIVE_FAILURES = 2;
    /**
     * 外部 AI 连续失败几次后本轮不再尝试。
     * <p>
     * 三个容器原先几乎同时起跑，同时打同一个文案网关，单次 60 秒的生成请求经常整体超时。
     * 超时本身该由备用模型再救一次，但如果连备用模型都不通，就说明网关确实不可用，
     * 继续每项任务都等满超时只会把整轮运行拖长，所以连续两次失败直接熔断。
     */
    private static final int AI_FAILURE_LIMIT = 2;
    /** 相似度超过这个值就判为雷同并重写。收紧到 0.6，减少回帖和评论跨天重复。 */
    private static final double DUPLICATE_THRESHOLD = 0.6;
    /**
     * 回帖、评论、回答与原文的最低重合度。
     * 只用来拦「明显跑题」的通用套话，阈值取很低，正常贴合主题的内容远高于它。
     */
    private static final double RELATED_THRESHOLD = 0.06;
    private static final Pattern FID_PATTERN = Pattern.compile("fId\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern APP_ID_PATTERN = Pattern.compile("idaasAppId\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern USER_ID_PATTERN = Pattern.compile("userId\\s*=\\s*(\\d+)");
    private static final Pattern COIN_IN_TEXT = Pattern.compile("(\\d+)\\s*西币");

    /** AI 助手不可用时的兜底文案，按天轮换。 */
    static final String[] POST_TITLES = {
            "S7-1500 与 PROFINET 组网经验交流",
            "1500 做 PN 通讯的几个坑",
            "S7-1500 从站掉站处理分享",
            "1500 与变频器 PN 通讯调试小结",
    };
    static final String[] POST_BODIES = {
            "最近在做一条线的 PN 组网，主站用 1516，带了十几个 ET200 和几个 G120。"
                    + "分享几点：设备名一定要在上线前统一规划，别现场临时起名；"
                    + "拓扑视图能对上实物会省很多排查时间；换端口或者换交换机后记得重新校验。"
                    + "有类似场景的可以一起交流下经验。",
            "S7-1500 走 PROFINET 的时候，比较容易被忽略的是更新时间设置。"
                    + "站多的时候把更新时间调得过短，反而容易出现丢站或者报警。"
                    + "我们做法是按实际工艺节拍给，别一味追求快。另外交换机上最好把 PN 口和办公网分开。",
            "遇到过 1500 从站偶发掉站，最后查到是网线屏蔽没做好，和柜内变频器走线太近。"
                    + "换屏蔽网线、分开桥架之后就稳定了。提醒大家布线阶段就把 PN 线和动力线分开。",
            "1516 带 PN 从站，现场调试时习惯先在拓扑视图里对一遍实际接线，"
                    + "能提前发现端口接错。设备名用 TIA 里的功能批量分配，比一个个点快很多。"
                    + "改完组态记得重新下载硬件，不然诊断信息会对不上。",
    };
    static final String[] STORY_TITLES = {
            "记一次夜班抢修",
            "第一次独立调试",
            "现场那根接错的网线",
            "通宵调变频的那晚",
    };
    static final String[] STORY_BODIES = {
            "刚入行那年跟着师傅做一个包装线的改造。晚上十点多产线突然全停，上位机全是通讯报警。"
                    + "师傅让我先看交换机的灯，果然有一个口在闪黄。顺着线查过去，是白天施工碰松的一根 PN 线。"
                    + "重新压好水晶头，重启从站就恢复了。那晚我记住了：先看物理层，别急着翻程序。",
            "第一次独立负责一条小线的调试，压力挺大。开机后有两个从站一直起不来，"
                    + "我把设备名、IP、拓扑挨个对了一遍，发现是其中一个模块的固件版本和组态不一致。"
                    + "升级固件重新下载之后全部正常。这件事让我养成了先核对版本再排查逻辑的习惯。",
            "有条老线换控制器，图纸上标的是 A 柜到 B 柜一根网线，实际现场接成了两根中间过交换机。"
                    + "结果拓扑死活对不上，报警一直消不掉。后来顺着桥架一根根摸，才发现多了个交换机。"
                    + "补进拓扑之后一次就过了。现场永远比图纸复杂，动手前先走一遍线。",
            "调试一条新线到凌晨三点，变频器一直报通讯超时。改了更新时间、换了网线都没用。"
                    + "最后发现是有一台设备的设备名和另一台重名，两台轮流上线。"
                    + "改完名字整个世界都安静了。回去路上天都亮了，但那次的教训一直记着。",
    };
    static final String[] ASK_TITLES = {
            "S7-1500 与第三方 PN 设备通讯超时",
            "1516 带 PN 从站偶发掉站",
            "S7-1500 组态里设备名如何批量分配",
            "1500 通过 PN 读取变频器参数异常",
            "S7-1500 下载硬件组态后从站起不来",
            "1516 与 WinCC 通讯偶发中断怎么排查",
            "S7-1500 做 MRP 环网需要注意什么",
            "1500 的 IP 和 PN 设备名冲突如何定位",
            "S7-1500 走 OPC UA 读数据延迟偏大",
            "1500 程序块在线监控看不到实际值",
            "S7-1500 与 S7-1200 做 PN 通讯配置要点",
            "1500 固件升级后组态报错怎么回退",
    };
    static final String[] ASK_BODIES = {
            "项目里用 1516 主站带一台第三方 PROFINET 设备，组态里能识别到设备，"
                    + "但在线诊断提示通讯超时。更新时间和看门狗都按手册设过，网线也换过。"
                    + "想请教一下这类情况一般先查哪些点？",
            "一条线上 1516 带了十几个 ET200 从站，运行几小时后偶尔有一两个掉站，重新上电就恢复。"
                    + "交换机是管理型的，暂时没看到明显错误包。这种情况一般是布线问题还是更新时间设置问题？",
            "S7-1500 的组态里要分配几十个从站的设备名，目前是一个个点开改，效率很低。"
                    + "想确认一下有没有批量分配或者在线的批量改法，用 TIA 哪个版本比较稳？",
            "用 1500 通过 PROFINET 读变频器参数，个别参数读回来是 0 或者异常值，"
                    + "但同一台变频器用面板看是正常的。报文是标准报文，组态也核对过。"
                    + "想请教下一般是什么原因？",
    };
    /*
     * 回帖、评论、回答必须贴合原帖，所以这几类没有通用兜底文案：
     * 拿不到原帖内容或生成结果偏离主题时直接跳过本次任务，宁可当天少做一项，
     * 也不往别人的帖子下面塞一段和主题无关的话。
     */

    /** 每日任务的稳定代码，站点改中文名或增删任务时这里才需要跟着改。 */
    static final String TASK_SIGN_IN = "NewMySupport_SignIn";
    static final String TASK_ASK = "NewMySupport_FAQuestion";
    static final String TASK_ANSWER = "NewMySupport_FAAnswer";
    static final String TASK_COLLECT_QUESTION = "NewMySupport_CollectionQA";
    static final String TASK_COMMENT_BEST_ANSWER = "NewMySupport_CommentBestAnswer";
    static final String TASK_PUBLISH_POST = "NewMySupport_BBSPostArticle";
    static final String TASK_PUBLISH_STORY = "NewMySupport_BBSPostStoryArticle";
    static final String TASK_REPLY_POST = "NewMySupport_BBSReplyArticle";
    static final String TASK_COLLECT_POST = "NewMySupport_CollectionArticle";
    static final String TASK_COMMENT_POST = "NewMySupport_CommentArticle";

    private final Map<String, String> environment;
    private final String supportBaseUrl;
    private final String entryUrl;
    private final String signUrl;
    private final SiemensCookieJar cookies = new SiemensCookieJar();
    /** HTTP 通道：请求装配、重定向跟随、会话 Cookie 都在这里。 */
    private final SiemensHttp http = new SiemensHttp(cookies, userAgent);
    /** 文案生成：两条链路、熔断、去重、内置兜底，状态都在它自己手里。 */
    private final SiemensCopywriter copywriter;
    private final Map<String, Long> lastSubmitAt = new HashMap<>();
    private final boolean dailyTasksByDefault;

    private String currentUserId = "";
    private String cachedAiToken;
    /**
     * AI 助手不可用时置位（要验证码、超时等）。置位后本次运行不再重试登录，
     * 改用内置文案兜底，避免一次 AI 故障把整轮每日任务带崩。
     */
    private boolean aiUnavailable;
    /** 外部文案接口连续失败几次，到 {@link #AI_FAILURE_LIMIT} 就熔断本轮。 */
    private int aiFailures;
    /** 本次运行是否已经因为文案接口连续失败而放弃，用来把日志和通知说清楚。 */
    private boolean aiGaveUp;
    /** 兜底文案每种类型已经用过几次，用来在同一次运行内换着取，避免重复。 */
    private final Map<String, Integer> fallbackUses = new HashMap<>();
    private int consecutiveFailures;
    boolean lastTaskFailed;
    /** 本次任务被站点额度挡住，既不算成功也不算失败。 */
    boolean lastTaskSkipped;
    /**
     * 本次任务没有合适的目标而主动跳过（例如最新帖里没有技术主题的帖子可回）。
     * 这与失败、额度受限都不同：不计入连续失败，也不会中止剩余任务。
     */
    boolean lastTaskNoTarget;
    /** 本次运行是否按配置主动跳过了故事帖。 */
    private boolean storySkipped;
    /** 被额度挡下的任务，通知里单独说明，避免误报成「已提交待审核」。 */
    private final Set<String> quotaLimited = new HashSet<>();
    /** 因为没有合适目标而跳过的任务，通知里单独说明，避免误报成失败。 */
    final Set<String> noTargetTasks = new HashSet<>();
    /** 本次运行已经处理过的任务代码。 */
    private final Set<String> handled = new HashSet<>();
    /** 预制内容库，懒加载。 */
    private volatile ContentBank contentBank;
    /** 三账号互相配合的轮次文件，懒加载。 */
    private volatile SiemensPipeline pipeline;
    /** 指向真实站点时才复用并保存会话，测试用的假站点不落盘。 */
    private final boolean sessionReuseEnabled;
    /** 外部文案接口的共用客户端；请求构造与错误分类都在 util.AiClient 里。 */
    private final AiClient aiClient;

    public SiemensCheckInTask() {
        this(Options.fromEnvironment().asMap(), DEFAULT_SUPPORT_BASE_URL, true);
    }

    SiemensCheckInTask(Map<String, String> environment, String supportBaseUrl) {
        this(environment, supportBaseUrl, false);
    }

    SiemensCheckInTask(Map<String, String> environment, String supportBaseUrl, boolean dailyTasksByDefault) {
        this.environment = environment;
        this.supportBaseUrl = trimTrailingSlash(StrUtil.blankToDefault(supportBaseUrl, DEFAULT_SUPPORT_BASE_URL));
        this.entryUrl = this.supportBaseUrl + "/MySupport/index.aspx";
        this.signUrl = this.supportBaseUrl + "/MySupport/AjaxAPI/SignInAjax.ashx";
        this.dailyTasksByDefault = dailyTasksByDefault;
        // 只有指向真实站点的实例才复用会话；测试用的本地假站点不落盘，避免相互串会话。
        this.sessionReuseEnabled = DEFAULT_SUPPORT_BASE_URL.equals(this.supportBaseUrl);
        this.aiClient = new AiClient(environment, "");
        // 商城 token 的获取仍走本类的登录流程，通过函数注入给文案生成，
        // 这样文案生成不必知道密码登录怎么走。
        this.copywriter = new SiemensCopywriter(aiClient, http, stateDir(), environment,
                this::mallAccessToken);
    }

    /** 用账号密码走一遍 ONEID 登录流程；成功返回 null，失败返回原因。 */
    private String loginWithPassword(String username, String password) {
        System.out.println("[西门子] 打开登录页");
        Page loginPage = follow(entryUrl);
        if (loginPage == null || !isOneIdLoginPage(loginPage.body)) {
            return "没有打开登录页";
        }
        String flowId = group(FID_PATTERN, loginPage.body);
        String appId = group(APP_ID_PATTERN, loginPage.body);
        if (StrUtil.isBlank(flowId) || StrUtil.isBlank(appId)) {
            return "登录页缺少会话信息";
        }

        System.out.println("[西门子] 开始登录");
        JSONObject loginBody = login(loginPage.url, appId, flowId, username, password);
        if (loginBody == null) {
            return "登录没有返回结果";
        }
        if (!isLoginSuccess(loginBody)) {
            String reason = describeLoginFailure(loginBody);
            System.out.println("[西门子] 登录失败：" + reason);
            return reason;
        }
        JSONObject data = loginBody.getJSONObject("data");
        String flowType = data == null ? null : data.getStr("flowType");
        if (StrUtil.isNotBlank(flowType) && flowType.startsWith("NEED_")) {
            String reason = describeLoginCode(flowType);
            System.out.println("[西门子] 登录未完成：" + reason);
            return reason;
        }
        String redirectUrl = data == null ? null : data.getStr("redirectUrl");
        if (StrUtil.isBlank(redirectUrl)) {
            return "登录成功但没有返回跳转地址";
        }

        System.out.println("[西门子] 跟随登录跳转");
        Page landed = follow(resolveUrl(loginPage.url, redirectUrl));
        if (landed == null || isOneIdLoginPage(landed.body)) {
            return "登录后仍停在登录页";
        }
        return null;
    }

    // ==================== 会话复用 ====================

    /**
     * 尝试用上次保存的 cookie 恢复会话。
     * 会话 cookie 本身带过期时间，所以这里只关心站点是否还认这个登录态。
     */
    private boolean tryRestoreSession(String username) {
        if (!sessionReuseEnabled) {
            return false;
        }
        Path file = sessionFile(username);
        if (file == null || !Files.exists(file)) {
            return false;
        }
        cookies.clear();
        boolean loaded;
        try {
            loaded = cookies.load(file);
        } catch (Exception e) {
            return false;
        }
        if (!loaded) {
            return false;
        }
        Page page = follow(entryUrl);
        return page != null && !isOneIdLoginPage(page.body) && USER_ID_PATTERN.matcher(page.body).find();
    }

    private void saveSession(String username) {
        if (!sessionReuseEnabled) {
            return;
        }
        Path file = sessionFile(username);
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.getParent());
            cookies.save(file);
        } catch (Exception e) {
            // 保存失败只影响下次复用，不影响本次执行。
        }
    }

    /** 清掉指定账号保存的会话，返回之前是否存在。 */
    private boolean clearSession(String username) {
        if (!sessionReuseEnabled) {
            return false;
        }
        Path file = sessionFile(username);
        if (file == null) {
            return false;
        }
        try {
            return Files.deleteIfExists(file);
        } catch (Exception e) {
            return false;
        }
    }

    /** 会话文件按账号区分，多个账号在同一容器里不会互相覆盖。 */
    private Path sessionFile(String username) {
        if (StrUtil.isBlank(username)) {
            return null;
        }
        String key = sha1Hex(username.trim()).substring(0, 12);
        return stateDir().resolve("siemens-session-" + key + ".txt");
    }

    @Override
    public NotificationSection buildNotificationSection() {
        return new NotificationSection("西门子签到", messageBlocks);
    }

    // ==================== 签到主流程 ====================

    @Override
    public CheckInTask run() {
        try {
            if (!siemensEnabled()) {
                System.out.println("[西门子] 已按配置关闭，跳过签到");
                enabled = false;
                markSkipped();
                return this;
            }
            System.out.println("[西门子] 签到任务开始");
            String username = environment == null ? null : environment.get(USERNAME_KEY);
            String password = environment == null ? null : environment.get(PASSWORD_KEY);
            if (StrUtil.isBlank(username) || StrUtil.isBlank(password)) {
                System.out.println("[西门子] 用户名或密码未配置，跳过签到");
                enabled = false;
                markSkipped();
                return this;
            }
            String failure = execute(username.trim(), password);
            if (failure != null) {
                addMessage("签到失败：" + failure);
                markFailed();
            }
        } catch (Exception e) {
            e.printStackTrace();
            addMessage("西门子签到失败，请查看日志");
            markFailed();
        }
        System.out.println("[西门子] 签到任务结束");
        return this;
    }

    private String execute(String username, String password) {
        // 优先复用上次保存的会话，避免每次都密码登录把账号打到要图形验证码。
        if (tryRestoreSession(username)) {
            System.out.println("[西门子] 复用上次的登录会话");
        } else {
            String failure = loginWithPassword(username, password);
            if (failure != null) {
                return failure;
            }
            saveSession(username);
        }

        System.out.println("[西门子] 查询签到状态");
        JSONObject detail = readSignDetail();
        if (!isTrustedSignDetail(detail)) {
            String failure = reloginAndReload(username, password);
            if (failure != null) {
                return failure;
            }
            detail = readSignDetail();
            if (!isTrustedSignDetail(detail)) {
                return "登录后没有进入支持中心";
            }
        }
        String result = "今日已签到";
        if (!Boolean.TRUE.equals(detail.getBool("TodayHaveSign"))) {
            System.out.println("[西门子] 开始签到");
            String signBody = postSign("sign");
            System.out.println("[西门子] 签到响应：" + abbreviate(signBody));
            if (!signedSuccessfully(signBody)) {
                return "签到接口返回失败";
            }
            result = "签到成功";
            JSONObject refreshed = readSignDetail();
            if (isTrustedSignDetail(refreshed)) {
                detail = refreshed;
            }
        } else {
            System.out.println("[西门子] 今日已签到");
        }
        // 无论本轮刚签上还是进来时就已签过，都记下今天已签到：
        // 看板据此显示「今日已签到」，而不是拿「每日任务跑过没有」当代理指标。
        markSignedToday();

        Profile profile = loadProfile();
        Integer coinBefore = parseIntOrNull(profile.coin);
        if (StrUtil.isNotBlank(profile.userId)) {
            currentUserId = profile.userId;
        }
        playLottery(readSignDetail());

        if (dailyTasksEnabled()) {
            completeDailyTasks();
        }
        runPostSignExtras();

        // 任务都做完后再读一次余额，用差额体现今天实际增加了多少西币。
        // 签到和西币合成一句放在最后输出，因为余额要等任务跑完才准确。
        Profile after = loadProfile();
        String coinValue = StrUtil.blankToDefault(after.coin, profile.coin);
        Integer coinAfter = parseIntOrNull(coinValue);
        Integer gained = coinBefore != null && coinAfter != null && coinAfter >= coinBefore
                ? coinAfter - coinBefore : null;
        addMessageFirst(signSummary(result, detail.getStr("SignCount"), coinValue, gained));
        return null;
    }

    /**
     * 签到之后的附带动作：领奖与 7 天挑战赛。
     * <p>
     * 两者都属于「顺带做、失败不影响签到结果」：
     * <ul>
     *   <li>论坛发帖、回答被采纳这类奖励只发一条站内消息，要手动点「领取」才入账，
     *       60 天内不领会作废，所以每天扫一遍消息中心补齐；</li>
     *   <li>签到弹层底部的「7 天挑战赛」题库接口直接带正确答案，中断一天就重新计轮次。</li>
     * </ul>
     * 挑战赛归在每日任务里，{@code SIEMENS_DAILY_TASKS=false} 时不做。
     */
    private void runPostSignExtras() {
        claimCoinRewards();
        if (dailyTasksEnabled()) {
            answerDailyChallenge();
        }
    }

    /**
     * 会话被判为不可信时重新登录一次。
     * <p>
     * 保存的 cookie 可能刚好过期，表现为「页面能开但读不到签到详情」。
     * 这种情况下清掉旧会话再走一次密码登录，比直接报失败更接近真实原因。
     *
     * @return 失败原因；成功返回 null
     */
    private String reloginAndReload(String username, String password) {
        if (!clearSession(username)) {
            return "登录后没有进入支持中心";
        }
        System.out.println("[西门子] 保存的会话已失效，改用密码登录");
        String failure = loginWithPassword(username, password);
        if (failure != null) {
            return failure;
        }
        saveSession(username);
        return null;
    }

    /**
     * 领取消息中心里的西币奖励。
     * <p>
     * 论坛发帖、回帖、找答案活动这类奖励只发一条站内消息，要求手动点「领取」才入账，
     * 60 天内不领会作废；签到和抽奖是自动到账的，不在这里处理。
     * 领取失败不影响签到结果，奖励有 60 天有效期，下次运行还会再试。
     */
    private void claimCoinRewards() {
        try {
            SiemensCoinRewards.Result result = new SiemensCoinRewards(this).collect();
            if (result.claimed > 0) {
                addMessage("消息奖励：", "领取 " + result.claimed + " 笔，西币 " + result.coins);
            }
            if (result.failed > 0) {
                addMessage("消息奖励：", result.failed + " 笔领取未成功，稍后会重试");
            }
        } catch (Exception e) {
            System.out.println("[西门子] 领取消息西币异常：" + e.getMessage());
        }
    }

    /**
     * 7 天挑战赛的每日答题。题目由站点随机下发，接口里连正确答案一起返回，
     * 所以不需要猜答案；活动按连续 7 天计轮次，中断一天就重来，因此每天都要跟。
     * 失败只记日志，不影响签到和每日任务。
     */
    private void answerDailyChallenge() {
        try {
            SiemensChallenge.Result result = new SiemensChallenge(this).run();
            if (StrUtil.isNotBlank(result.skipReason)) {
                System.out.println("[西门子] 7 天挑战赛跳过：" + result.skipReason);
            }
            // 今天没答题、也没补领到任何东西时不必占一行通知。
            if (!result.answered && !result.claimed && StrUtil.isBlank(result.drawMessage)) {
                return;
            }
            List<String> parts = new ArrayList<>();
            if (result.answered) {
                parts.add(result.correct ? "答题正确" : "答题错误");
            }
            if (result.claimed) {
                parts.add("已领答题奖励");
            }
            if (StrUtil.isNotBlank(result.drawMessage)) {
                parts.add("抽奖：" + result.drawMessage);
            }
            addMessage("7 天挑战：", String.join("，", parts));
        } catch (Exception e) {
            System.out.println("[西门子] 7 天挑战赛异常：" + e.getMessage());
        }
    }

    /**
     * 签到结果的自然句，例如「签到成功，连续 5 天，西币 153（+9）」。
     * 通知本身就是当天的结果，「今日」「当前」这类词属于冗余，一律省掉；
     * 缺失的信息自动省略，不留空括号或多余分隔符。
     */
    static String signSummary(String result, String signCount, String coinValue, Integer gained) {
        // 站点返回的结果可能自带「今日」前缀，这里统一去掉，避免拼成「今日今日…」。
        String state = StrUtil.blankToDefault(result, "已签到").trim();
        while (state.startsWith("今日")) {
            state = state.substring(2);
        }
        List<String> parts = new ArrayList<>();
        if (StrUtil.isNotBlank(state)) {
            parts.add(state);
        }
        if (StrUtil.isNotBlank(signCount)) {
            parts.add("连续 " + signCount.trim() + " 天");
        }
        if (StrUtil.isNotBlank(coinValue)) {
            parts.add("西币 " + coinValue.trim()
                    + (gained != null && gained > 0 ? "（+" + gained + "）" : ""));
        }
        return String.join("，", parts);
    }

    // ==================== 开关判定 ====================

    /**
     * 总开关，默认开启。
     * 只有显式配 false 或 0 才整体跳过，留空时保持原来的行为。
     */
    boolean siemensEnabled() {
        String flag = environment == null ? null : environment.get(ENABLED_KEY);
        if (StrUtil.isBlank(flag)) {
            return true;
        }
        String trimmed = flag.trim();
        return !"false".equalsIgnoreCase(trimmed) && !"0".equals(trimmed);
    }

    private boolean dailyTasksEnabled() {
        String flag = environment == null ? null : environment.get(DAILY_TASKS_KEY);
        if (StrUtil.isNotBlank(flag)) {
            return !"false".equalsIgnoreCase(flag.trim());
        }
        return dailyTasksByDefault;
    }

    /**
     * 故事帖开关，默认开启。
     * 站点对故事帖人工审核，AI 生成内容常被判非原创，想彻底不投时设
     * SIEMENS_STORY_POST=false，其余每日任务不受影响。
     */
    boolean storyPostEnabled() {
        String flag = environment == null ? null : environment.get(STORY_POST_KEY);
        if (StrUtil.isBlank(flag)) {
            return true;
        }
        return !"false".equalsIgnoreCase(flag.trim());
    }

    // ==================== 每日任务编排 ====================

    /** 把剩下的每日任务做掉，逐项独立执行，某一项失败不影响其他项。 */
    private void completeDailyTasks() {
        if (alreadyRanToday()) {
            System.out.println("[西门子] 今天已经执行过每日任务，跳过，避免重复发帖");
            addMessage("今天已执行过每日任务，跳过以免重复发帖");
            return;
        }
        JSONObject tasks = readTasks();
        if (tasks == null) {
            // 拿不到任务列表时不能当成「全部完成」，也不能写当天标记，留给下次重试。
            System.out.println("[西门子] 拿不到每日任务列表，跳过本次每日任务");
            markPartial();
            addMessage("读取任务列表失败，未执行每日任务");
            return;
        }
        List<String> pending = pendingDailyTasks(tasks);
        if (pending.isEmpty()) {
            System.out.println("[西门子] 每日任务已全部完成");
            markRanToday();
            return;
        }
        System.out.println("[西门子] 待完成每日任务：" + pending);
        prepareForDailyTasks();
        SiemensForumActions forum = new SiemensForumActions(this);
        readStoryReviews(forum);
        SiemensAnswerActions answer = new SiemensAnswerActions(this);
        String questionId = null;
        String aborted = null;
        for (String code : pending) {
            requireRunning();
            lastTaskFailed = false;
            lastTaskSkipped = false;
            lastTaskNoTarget = false;
            try {
                questionId = dispatchTask(code, forum, answer, questionId);
            } catch (Exception e) {
                e.printStackTrace();
                System.out.println("[西门子] 任务失败：" + code);
                lastTaskFailed = true;
            }
            if (lastTaskFailed) {
                markPartial();
                consecutiveFailures++;
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    System.out.println("[西门子] 连续失败 " + consecutiveFailures + " 次，停止剩余任务，避免触发风控");
                    aborted = "连续失败 " + consecutiveFailures + " 次，已中止";
                    break;
                }
            } else {
                // 没失败就清零熔断计数，再按「跳过 / 无目标 / 完成」归类。
                consecutiveFailures = 0;
                classifyTaskResult(code);
            }
        }
        // 中止时不写「今天已执行」标记，留出后续重试的机会；已完成的项站点会标记，重跑不会重复发。
        if (aborted == null) {
            markRanToday();
        }
        // 补库放在所有任务之后：它一次要生成十几条内容、独占文案网关好几分钟，
        // 排在前面会把回帖、评论、回答这些必须现场生成的任务挤到超时。
        // 即使这一轮补库没补完也没关系，库存是跨天累积的，下次运行时还会继续补。
        refillContentBanks(pending);
        reportRemaining(aborted);
    }

    /**
     * 把「没失败」的任务归成三类，各自语义不同、通知里说法也不同：
     * <ul>
     *   <li>额度受限：站点今天不让做，明天会重试；</li>
     *   <li>没有合适目标：今天确实没得做，不重试也不计失败；</li>
     *   <li>完成：正常做完了。</li>
     * </ul>
     * 三者都不能计入连续失败，否则一项跳过就会把后面本来能做的任务全部熔断。
     */
    private void classifyTaskResult(String code) {
        if (lastTaskSkipped) {
            // 按配置关闭的故事帖不算额度受限，否则通知会误报「明天会重试」。
            if (!(TASK_PUBLISH_STORY.equals(code) && storySkipped)) {
                quotaLimited.add(code);
            }
            return;
        }
        if (lastTaskNoTarget) {
            noTargetTasks.add(code);
            return;
        }
        handled.add(code);
    }

    /**
     * 每日任务开始前的协同准备：登记本账号、采纳兄弟账号的回答。
     * <p>
     * 三个账号互相当托才能形成闭环：站点只允许提问者采纳最佳答案，单账号自己转不起来。
     * 失败时按单账号流程继续——协同是「更好」，不该挡住当天的签到。
     */
    private void prepareForDailyTasks() {
        try {
            pipeline().beforeDailyTasks(currentUserId);
        } catch (Exception e) {
            System.out.println("[西门子] 轮次协同准备失败，按单账号流程继续：" + e.getMessage());
        }
    }

    /**
     * 读取上次提交的故事帖审核结果。
     * <p>
     * 故事帖要等站点人工审核，结果在下一次运行时才知道。天天报「N 篇未过审」只会变成噪音
     * （程序自己已经标记作废并会跳过），所以只在连续多天全被拒、该考虑关掉故事帖时提醒一次。
     */
    private void readStoryReviews(SiemensForumActions forum) {
        try {
            List<String[]> reviews = forum.readStoryReviews();
            if (reviews.isEmpty()) {
                return;
            }
            forum.markRejectedStories(reviews);
            String alert = SiemensForumActions.rejectStreakAlert(
                    forum.recordReviewOutcome(SiemensForumActions.allRejected(reviews)));
            if (StrUtil.isNotBlank(alert)) {
                addMessage(alert);
            }
        } catch (Exception e) {
            System.out.println("[西门子] 读取故事审核结果失败：" + e.getMessage());
        }
    }

    /**
     * 按任务代码分派到具体动作，返回新的「收藏问题 ID」。
     * <p>
     * 抽成独立方法而不是留在循环里：主循环现在只负责「失败计数、熔断、归类」，
     * 分派表改动时不必在 100 多行的循环体里找位置。
     * <p>
     * 用任务代码而不是中文名分发，是因为站点随时会调整中文名与排序。
     *
     * @param questionId 之前收藏的问题 ID；收藏问题任务会产出新的，其余任务原样透传
     * @return 之后的收藏问题 ID
     */
    private String dispatchTask(String code, SiemensForumActions forum,
                                SiemensAnswerActions answer, String questionId) {
        if (TASK_COLLECT_QUESTION.equals(code)) {
            return answer.collectQuestion(questionId);
        }
        if (TASK_COLLECT_POST.equals(code)) {
            forum.collectPost();
        } else if (TASK_ANSWER.equals(code)) {
            answer.answerQuestion();
        } else if (TASK_COMMENT_BEST_ANSWER.equals(code)) {
            answer.commentBestAnswer();
        } else if (TASK_REPLY_POST.equals(code)) {
            forum.replyPost();
        } else if (TASK_COMMENT_POST.equals(code)) {
            forum.commentPost();
        } else if (TASK_PUBLISH_POST.equals(code)) {
            forum.publishPost();
        } else if (TASK_PUBLISH_STORY.equals(code)) {
            if (storyPostEnabled()) {
                forum.publishStory();
            } else {
                // 主动关掉的项不算失败，也不该出现在未完成里，单独记一笔即可。
                System.out.println("[西门子] 故事帖开关已关闭，跳过");
                lastTaskSkipped = true;
                storySkipped = true;
            }
        } else if (TASK_ASK.equals(code)) {
            answer.askQuestion();
        } else {
            System.out.println("[西门子] 新增的未支持任务：" + code + "，跳过");
        }
        return questionId;
    }

    /**
     * 只在本次确实要做某项任务时才补充对应的内容库，避免白花时间生成用不上的内容。
     * <p>
     * 三个库共享一份总预算，并且**按剩余库数均分**：以前是把同一个截止时间依次传下去，
     * 第一个库的主模型一旦等到 240 秒超时，后面的库就只剩几十秒，直接「预算已用尽」跳过
     * （11-21 就是这样：ask 等满 240 秒后，story 只剩 25 秒，一条没补上）。
     * 均分后前一个库再怎么慢，也不会把后面本来能补的库饿死。
     */
    private void refillContentBanks(List<String> pending) {
        ContentBank bank = contentBank();
        List<String> kinds = new ArrayList<>();
        if (pending.contains(TASK_ASK) && bank.needsRefill(ContentBank.ASK)) {
            kinds.add(ContentBank.ASK);
        }
        if (pending.contains(TASK_PUBLISH_POST) && bank.needsRefill(ContentBank.POST)) {
            kinds.add(ContentBank.POST);
        }
        if (pending.contains(TASK_PUBLISH_STORY) && storyPostEnabled()
                && bank.needsRefill(ContentBank.STORY)) {
            kinds.add(ContentBank.STORY);
        }
        long deadline = System.currentTimeMillis() + ContentBank.REFILL_BUDGET_MILLIS;
        // 按「类型权重」切预算：故事帖正文最长、最容易整批超时，给它双份，
        // 否则 ask/post 先跑完后它只剩零头，一批都发不完（11-23 主账号就是这样归零的）。
        int remainingWeight = 0;
        for (String kind : kinds) {
            remainingWeight += refillWeight(kind);
        }
        for (int i = 0; i < kinds.size(); i++) {
            long now = System.currentTimeMillis();
            long left = deadline - now;
            if (left <= 0) {
                System.out.println("[西门子] 补库总预算已用尽，剩余 " + (kinds.size() - i) + " 个内容库今天不补");
                break;
            }
            String kind = kinds.get(i);
            int weight = refillWeight(kind);
            // 最后一个库自然拿到剩下的全部预算。
            bank.refillIfLow(kind, sliceDeadlineByWeight(now, deadline, weight, remainingWeight));
            remainingWeight -= weight;
        }
    }

    /** 补库预算权重：故事帖正文最长，给双份；其它类型各一份。 */
    static int refillWeight(String kind) {
        return ContentBank.STORY.equals(kind) ? 2 : 1;
    }

    /**
     * 按权重切出当前类型可用的截止时间。
     * <p>
     * 与均分的 {@link #sliceDeadline} 相比，这里允许某些库拿更大的份额：
     * 权重越大拿到的预算越多，最后一个库直接拿到剩余全部。
     *
     * @param now            当前时间
     * @param deadline       整轮补库的总截止时间
     * @param weight         当前类型的权重
     * @param remainingWeight 还包括当前这个在内、待补类型的权重合计
     */
    static long sliceDeadlineByWeight(long now, long deadline, int weight, int remainingWeight) {
        if (remainingWeight <= weight) {
            return deadline;
        }
        long left = deadline - now;
        if (left <= 0) {
            // 预算已经耗尽，返回当前时间让 refillIfLow 立刻停下。
            return now;
        }
        return now + Math.max(1, left * weight / remainingWeight);
    }

    /**
     * 按「剩余库数」均分出一份截止时间，等价于每个库权重都为 1 的
     * {@link #sliceDeadlineByWeight}。保留这个方法是因为默认均分仍是大多数场景的语义，
     * 调用方不需要关心权重细节。
     *
     * @param now    当前时间
     * @param deadline 整轮补库的总截止时间
     * @param remainingKinds 还包括当前这个在内、待补的库数量
     */
    static long sliceDeadline(long now, long deadline, int remainingKinds) {
        if (remainingKinds <= 1) {
            return deadline;
        }
        return sliceDeadlineByWeight(now, deadline, 1, remainingKinds);
    }

    /**
     * 重新读任务列表，把没做的项写进通知。
     * 故事帖提交后进入站点审核，任务状态当天不会变成已完成，只要本次提交成功就算已处理。
     */
    private void reportRemaining(String aborted) {
        JSONObject tasks = readTasks();
        if (tasks == null) {
            // 读不到就只报告本次执行结果，不能编造成「已全部完成」。
            markPartial();
            String text = aborted != null ? aborted : "任务跑完了，但读取任务列表失败";
            if (!handled.isEmpty()) {
                text = text + "（本次处理了 " + handled.size() + " 项）";
            }
            text = text + skipNotes();
            addMessage("每日任务：", text);
            return;
        }
        String text = remainingText(pendingDailyTasks(tasks),
                handled.contains(TASK_PUBLISH_STORY), aborted, storySkipped);
        text = text + skipNotes();
        addMessage("每日任务：", text);
    }

    /**
     * 把「跳过但没做成」的两类原因拼成通知后缀。
     * 额度受限和无合适目标是两回事，混成一句话会让人以为明天一定重试。
     */
    String skipNotes() {
        StringBuilder notes = new StringBuilder();
        if (!quotaLimited.isEmpty()) {
            notes.append("（受站点每日主贴上限限制，明天会重试）");
        }
        if (!noTargetTasks.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (String code : noTargetTasks) {
                names.add(taskDisplayName(code));
            }
            notes.append("（").append(String.join("、", names)).append("今天没有合适的目标，已跳过）");
        }
        return notes.toString();
    }

    /**
     * 三个参数的重载：故事帖开关默认视为打开，等价于 {@code storySkipped=false}。
     * 保留它是为了单元测试读起来更直白，正式流程一律走四参版本。
     */
    static String remainingText(List<String> pending, boolean submittedStory, String aborted) {
        return remainingText(pending, submittedStory, aborted, false);
    }

    /**
     * 把剩余任务拼成通知文案。
     * 只有本次确实提交成功的故事帖才算已处理，失败时仍要出现在未完成列表里；
     * 主动关掉故事帖开关时不算未完成，单独说明一句。
     */
    static String remainingText(List<String> pending, boolean submittedStory, String aborted,
                                boolean storySkipped) {
        List<String> left = new ArrayList<>(pending == null ? new ArrayList<>() : pending);
        if (submittedStory || storySkipped) {
            left.remove(TASK_PUBLISH_STORY);
        }
        List<String> names = new ArrayList<>();
        for (String code : left) {
            names.add(taskDisplayName(code));
        }
        if (names.isEmpty() && aborted == null) {
            String text = submittedStory ? "全部完成，故事帖已提交待审核" : "全部完成";
            if (storySkipped) {
                text = text + "（故事帖已关闭）";
            }
            return text;
        }
        StringBuilder text = new StringBuilder();
        if (aborted != null) {
            // 中止时也要把剩余项列清楚，否则看不出到底卡在哪。
            text.append(aborted);
            if (!names.isEmpty()) {
                text.append("，未完成 ").append(String.join("、", names));
            }
        } else {
            text.append("还有 ").append(names.size()).append(" 项未完成：").append(String.join("、", names));
        }
        if (submittedStory) {
            text.append("（故事帖已提交待审核）");
        }
        return text.toString();
    }

    /** 业务时区固定北京时间：容器和 GitHub Actions 的 TZ 不同，日期口径必须显式指定。 */

    /**
     * 判断今天是否已经跑过每日任务。同一账号被多个容器或 Actions 同时配置时，
     * 重复运行会重复发帖被判灌水，所以用账号维度记录当天是否已执行。
     * <p>
     * 日期固定按北京时间算：容器设了 TZ=Asia/Shanghai，而 GitHub Actions 的 runner 是 UTC，
     * 用默认时区会让同一账号在两处对「今天」的判断差 8 小时、去重标记互相不认。
     */
    boolean alreadyRanToday() {
        String username = environment == null ? null : environment.get(USERNAME_KEY);
        if (StrUtil.isBlank(username)) {
            return false;
        }
        Path file = runMarkerPath(username.trim());
        try {
            if (!Files.exists(file)) {
                return false;
            }
            String content = StateStore.readText(file).trim();
            return LocalDate.now(Clock.SHANGHAI).toString().equals(content);
        } catch (Exception e) {
            return false;
        }
    }

    /** 写入当天标记，日期口径与 {@link #alreadyRanToday()} 一致，都按北京时间取当天。 */
    void markRanToday() {
        String username = environment == null ? null : environment.get(USERNAME_KEY);
        if (StrUtil.isBlank(username)) {
            return;
        }
        Path file = runMarkerPath(username.trim());
        // 标记文件很小，但也不该裸写：半截文件会让「今天跑过没有」判错。
        StateStore.of(stateDir()).writeAtomic(file, LocalDate.now(Clock.SHANGHAI).toString());
    }

    private Path runMarkerPath(String username) {
        String key = sha1Hex(username).substring(0, 12);
        return stateDir().resolve("siemens-ran-" + key + ".txt");
    }

    /**
     * 取当前账号的稳定序号（0 起），用来让多个容器的账号错开挑选目标，
     * 避免所有容器每天扎堆操作同一条问答或帖子。
     * 取模 3 是为了让序号落在很前面：跳过太多目标就要多翻好几页详情，很慢。
     */
    int accountIndex() {
        String username = environment == null ? null : environment.get(USERNAME_KEY);
        if (StrUtil.isBlank(username)) {
            return 0;
        }
        return Math.abs(username.trim().hashCode()) % 3;
    }

    // ==================== 任务列表 ====================

    /**
     * 读取每日任务列表，TaskType 1 是每日任务，EventTasksStatus 2 表示已完成。
     * 网络或会话异常时返回 null，调用方必须区分「拿不到任务列表」和「任务全完成」，
     * 否则一次接口抖动就会被误判成全部完成、当天不再重试。
     */
    private JSONObject readTasks() {
        HttpResult result = post(supportBaseUrl + TASKS_URL,
                "action=GetAllEventTasksByActiveType&activityType=10", signHeaders());
        if (result.status != 200) {
            System.out.println("[西门子] 读取任务列表失败：HTTP " + result.status);
            return null;
        }
        JSONObject body = parseObject(result.body);
        if (body == null || body.getJSONArray("TaskList") == null) {
            System.out.println("[西门子] 读取任务列表失败：响应不是任务列表");
            return null;
        }
        return body;
    }

    /** 找出还没完成的每日任务代码。 */
    static List<String> pendingDailyTasks(JSONObject tasks) {
        List<String> pending = new ArrayList<>();
        if (tasks == null) {
            return pending;
        }
        JSONArray list = tasks.getJSONArray("TaskList");
        if (list == null) {
            return pending;
        }
        for (int i = 0; i < list.size(); i++) {
            JSONObject task = list.getJSONObject(i);
            if (task == null || task.getInt("TaskType", 0) != 1) {
                continue;
            }
            if (task.getInt("EventTasksStatus", 0) != 2) {
                String code = task.getStr("TaskName");
                pending.add(StrUtil.blankToDefault(code, task.getStr("TaskNameCN", "unknown")));
            }
        }
        return pending;
    }

    /** 把任务代码翻译成中文名，写进通知。 */
    static String taskDisplayName(String code) {
        if (code == null) {
            return "";
        }
        switch (code) {
            case TASK_SIGN_IN:
                return "网站签到";
            case TASK_ASK:
                return "找答案提问";
            case TASK_ANSWER:
                return "找答案回答";
            case TASK_COLLECT_QUESTION:
                return "收藏问答";
            case TASK_COMMENT_BEST_ANSWER:
                return "评论最佳答案";
            case TASK_PUBLISH_POST:
                return "论坛发帖";
            case TASK_PUBLISH_STORY:
                return "论坛发故事帖";
            case TASK_REPLY_POST:
                return "论坛回帖";
            case TASK_COLLECT_POST:
                return "收藏帖子";
            case TASK_COMMENT_POST:
                return "评论帖子";
            default:
                return code;
        }
    }

    /**
     * 查某个每日任务的完成状态，读不到任务列表时返回 null。
     * 三态区分很重要：false 是「确认还没完成」，null 是「无法判断」。
     */
    Boolean taskStatus(String taskCode) {
        JSONObject tasks = readTasks();
        JSONArray list = tasks == null ? null : tasks.getJSONArray("TaskList");
        if (list == null) {
            return null;
        }
        for (int i = 0; i < list.size(); i++) {
            JSONObject task = list.getJSONObject(i);
            if (task != null && taskCode.equals(task.getStr("TaskName"))) {
                return task.getInt("EventTasksStatus", 0) == 2;
            }
        }
        return null;
    }

    // ==================== 风控 ====================

    /** 同类提交间隔不足 2 分钟时先等待，避免被判「短时间内多次发帖」。 */
    void waitBeforeSubmit(String group) {
        Long last = lastSubmitAt.get(group);
        if (last == null) {
            return;
        }
        long wait = MIN_INTERVAL_MILLIS - (System.currentTimeMillis() - last);
        if (wait <= 0) {
            return;
        }
        System.out.println("[西门子] " + group + " 距上次提交不足 2 分钟，等待 "
                + Math.round(wait / 1000.0) + " 秒");
        try {
            Thread.sleep(wait);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void markSubmitted(String group) {
        lastSubmitAt.put(group, System.currentTimeMillis());
    }

    void markTaskFailed(boolean failed) {
        lastTaskFailed = failed;
    }

    /**
     * 标记本次任务被站点额度挡下：既不算成功也不能算失败。
     * 通知里要照实列为未完成，但不要触发连续失败熔断。
     */
    void markTaskSkipped() {
        lastTaskSkipped = true;
    }

    /** 本次任务是否被站点额度挡下，供动作类决定日志措辞。 */
    boolean wasTaskSkipped() {
        return lastTaskSkipped;
    }

    /**
     * 标记本次任务因「没有合适的目标」而跳过，例如最新帖里没有技术主题的帖子可回。
     * 这既不是失败也不是额度受限：不计入连续失败，也不会中止后续任务，
     * 只在通知里说明「今天没有合适的目标」。
     */
    void markTaskNoTarget() {
        lastTaskNoTarget = true;
    }

    /** 本次任务是否因为找不到合适目标而跳过。 */
    boolean wasTaskNoTarget() {
        return lastTaskNoTarget;
    }

    // ==================== 签到与抽奖 ====================

    private JSONObject readSignDetail() {
        return parseObject(postSign("getsignbydate"));
    }

    private String postSign(String action) {
        HttpResult result = post(signUrl, "action=" + action, signHeaders());
        return result.body;
    }

    private Map<String, String> signHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Requested-With", "XMLHttpRequest");
        headers.put("Origin", origin(supportBaseUrl));
        headers.put("Referer", entryUrl);
        return headers;
    }

    /**
     * 签到后把攒下的抽奖机会用掉。次数由签到发放，NextSignGiveCoinAwardCount 为 true
     * 表示下一次签到会再给一次，所以每天要先检查再抽，否则机会会一直攒着。
     */
    private void playLottery(JSONObject detail) {
        int coinChances = detail == null ? 0 : detail.getInt("GetCoinAwardCount", 0);
        int bigChances = detail == null ? 0 : detail.getInt("GetBigAwardCount", 0);
        if (coinChances <= 0 && bigChances <= 0) {
            System.out.println("[西门子] 今天没有抽奖机会");
            return;
        }
        int coinDraws = 0;
        int coinTotal = 0;
        for (int i = 0; i < Math.max(coinChances, 0); i++) {
            JSONObject prize = parseObject(postSign("awardcoin"));
            if (prize == null) {
                break;
            }
            if (prize.getInt("awardType", -1) == -1) {
                System.out.println("[西门子] 抽西币未成功：" + prize.getStr("msg"));
                break;
            }
            coinDraws++;
            coinTotal += coinAmount(prize);
            System.out.println("[西门子] 抽西币：" + prize.getStr("msg"));
            if (prize.getInt("awardCoinCount", 0) <= 0) {
                break;
            }
        }
        String bigResult = "";
        int bigDraws = 0;
        for (int i = 0; i < Math.max(bigChances, 0); i++) {
            JSONObject prize = parseObject(postSign("bigaward"));
            if (prize == null) {
                break;
            }
            bigDraws++;
            String message = prize.getStr("msg");
            System.out.println("[西门子] 抽实物奖：" + message);
            if (StrUtil.isNotBlank(message)) {
                bigResult = message;
            }
            if (prize.getInt("bigAwardCount", 0) <= 0) {
                break;
            }
        }
        List<String> summary = new ArrayList<>();
        if (coinDraws > 0) {
            summary.add("西币 " + coinDraws + " 次" + (coinTotal > 0 ? "共 " + coinTotal : ""));
        }
        if (bigDraws > 0) {
            summary.add("实物奖 " + bigDraws + " 次" + (StrUtil.isNotBlank(bigResult) ? "：" + bigResult : ""));
        }
        if (!summary.isEmpty()) {
            addMessage("抽奖：", String.join("，", summary));
        }
    }

    /** 从返回里尽量解析本次抽到的西币数，解析不出按 0 处理。 */
    static int coinAmount(JSONObject prize) {
        for (String key : new String[]{"awardCoin", "coin", "awardValue", "awardNum"}) {
            Integer value = prize.getInt(key);
            if (value != null && value > 0) {
                return value;
            }
        }
        Matcher matcher = COIN_IN_TEXT.matcher(StrUtil.blankToDefault(prize.getStr("msg"), ""));
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
    }

    // ==================== AI 生成 ====================

        /**
     * 生成「自己发起」的内容（发帖、故事帖、提问）。
     * <p>
     * 实现在 {@link SiemensCopywriter}；这里只负责把「生成失败」翻译成任务状态，
     * 因为失败计数属于编排层，不该让文案生成反过来依赖任务对象。
     */
    String generateUnique(String prompt, String kind) {
        SiemensCopywriter.Result result = copywriter.unique(prompt, kind);
        if (result.failed()) {
            lastTaskFailed = true;
        }
        return result.content();
    }

        /**
     * 生成必须贴合原帖的内容（回帖、评论、回答），没有兜底。
     * <p>
     * 实现在 {@link SiemensCopywriter}，原因同上。
     */
    String generateRelated(String prompt, String kind, String source) {
        SiemensCopywriter.Result result = copywriter.related(prompt, kind, source);
        if (result.failed()) {
            lastTaskFailed = true;
        }
        return result.content();
    }

    


    

    

    

    

    /**
     * 本轮是否已经确定再也拿不到 AI 文案。
     * 调用方据此中止「逐个候选重试」的循环：没有文案时再换一个候选也只是白等。
     */
    /** 本轮是否已确定拿不到 AI 文案。实现在 {@link SiemensCopywriter}。 */
    boolean aiExhausted() {
        return copywriter.exhausted();
    }

    /**
     * 直接走「两条链路」拿到一段文案，不套用去重与兜底逻辑。
     * <p>
     * 实现在 {@link SiemensCopywriter}；保留这个入口是因为调用方（以及测试）
     * 需要单独验证「两条链路是否真的按顺序尝试」。
     */
    String generateWithAi(String prompt, String avoid) {
        return copywriter.generateWithAi(prompt, avoid);
    }

    /**
     * 内置兜底文案；该类型没有兜底时返回 null。
     * <p>
     * 实现在 {@link SiemensCopywriter}：兜底文案与账号、日期相关，
     * 归它自己管理比留在主类更合适。
     */
    String fallbackContent(String kind) {
        return copywriter.fallbackContent(kind);
    }

    


    /**
     * 去掉商城 AI 附带的引用痕迹：RAG 角标和「本回复知识来源」尾注。
     * <p>
     * 只在这条兜底链路上出现（外部网关返回的是纯正文），但清一次成本极低，
     * 清完为空时返回空串让调用方按「没拿到内容」处理，避免把空白发出去。
     */
    static String stripAiCitations(String text) {
        if (StrUtil.isBlank(text)) {
            return text;
        }
        String cleaned = text;
        // 「本回复知识来源：…」整段到尾，可能还带网址。
        cleaned = cleaned.replaceAll("(?m)^\\s*本回复知识来源[:：].*$", "");
        cleaned = cleaned.replaceAll("(?s)\\s*本回复知识来源[:：].*$", "");
        // 行内散落的角标：[1]、[12]、[1][2] 以及全角版本。
        cleaned = cleaned.replaceAll("[\\[［]\\s*\\d+\\s*[\\]］]", "");
        // 只剩网址的行（引用来源链接）整行去掉，正文里的链接不受影响。
        cleaned = cleaned.replaceAll("(?m)^\\s*(?:https?://|www\\.)\\S*\\s*$", "");
        // 角标删掉后常在标点前留下多余空格，中文里不该有。
        cleaned = cleaned.replaceAll("[ \\t]+(?=[。，、；：？！）】》])", "");
        cleaned = cleaned.replaceAll("(?<=[（【《])[ \\t]+", "");
        // 清理后可能留下连续空行和行尾空格。
        cleaned = cleaned.replaceAll("[ \\t]+\\n", "\n").replaceAll("\\n{3,}", "\n\n");
        return StrUtil.trim(cleaned).replaceAll("[ \\t]{2,}", " ");
    }

    /** 用商城 client_id 走 ONEID 密码登录，拿到调用 AI 用的 access_token。 */
    private String mallAccessToken() {
        if (StrUtil.isNotBlank(cachedAiToken)) {
            return cachedAiToken;
        }
        String authUrl = ONEID_ORIGIN + "/api/v1.2/sso/" + MALL_CLIENT_ID
                + "?prompt=login&baseUrl=" + encode(ONEID_ORIGIN)
                + "&showFrameLogo=0&showFrameName=0&source=IDaaSLoginSDK";
        Page page = follow(authUrl);
        if (page == null || !isOneIdLoginPage(page.body)) {
            return null;
        }
        String flowId = group(FID_PATTERN, page.body);
        String appId = group(APP_ID_PATTERN, page.body);
        if (StrUtil.isBlank(flowId) || StrUtil.isBlank(appId)) {
            return null;
        }
        String username = environment == null ? null : environment.get(USERNAME_KEY);
        String password = environment == null ? null : environment.get(PASSWORD_KEY);
        JSONObject body = login(page.url, appId, flowId, username.trim(), password);
        if (!isLoginSuccess(body)) {
            System.out.println("[西门子] AI 助手登录失败：" + describeLoginFailure(body));
            // 密码接口要图形验证码或触发频率限制时，继续重试只会加重风控，直接放弃 AI。
            aiUnavailable = true;
            return null;
        }
        JSONObject data = body.getJSONObject("data");
        cachedAiToken = data == null ? null : data.getStr("access_token");
        return cachedAiToken;
    }


    

    // ==================== 登录 ====================

    private JSONObject login(String loginPageUrl, String appId, String flowId, String username, String password) {
        JSONObject payload = JSONUtil.createObj();
        payload.set("agreeConsent", true);
        payload.set("username", username);
        payload.set("password", password);
        payload.set("captchaCode", "");
        payload.set("captchaText", "");
        payload.set("fId", flowId);
        payload.set("userType", "default");
        payload.set("language", "zh");
        payload.set("readTerms", new JSONArray());
        String timestamp = String.valueOf(System.currentTimeMillis());
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json, text/plain, */*");
        headers.put("Origin", origin(loginPageUrl));
        headers.put("Referer", loginPageUrl);
        headers.put("idaasAppId", appId);
        headers.put("idaasTimeStamp", timestamp);
        headers.put("idaasSign", sha1Hex(appId + timestamp));
        HttpResult result = post(origin(loginPageUrl) + LOGIN_API_PATH, payload.toString(),
                "application/json;charset=UTF-8", headers, TIMEOUT_MILLIS);
        JSONObject loginJson = parseObject(result.body);
        System.out.println("[西门子] 登录 HTTP " + result.status
                + (loginJson == null ? "" : " " + loginJson.getStr("code")));
        return loginJson;
    }

    static boolean isCaptchaRequired(JSONObject body) {
        String code = body == null ? null : body.getStr("code");
        String message = body == null ? null : body.getStr("message");
        return "Params.Blank.CaptchaText".equals(code) || "Params.Blank.CaptchaCode".equals(code)
                || "Operation.Failure.Captcha.Invalid".equals(code)
                || (message != null && message.contains("Captcha"));
    }

    static boolean isLoginThrottled(JSONObject body) {
        String code = body == null ? null : body.getStr("code");
        return code != null && code.contains("Too.Frequency");
    }

    static boolean isLoginSuccess(JSONObject body) {
        return body != null && ("Operation.Success".equals(body.getStr("code"))
                || Boolean.TRUE.equals(body.getBool("success")));
    }

    static boolean isOneIdLoginPage(String html) {
        return html != null && html.contains("window.idaas") && html.contains("idaasAppId");
    }

    static String describeLoginFailure(JSONObject body) {
        String message = body == null ? null : body.getStr("message");
        String code = body == null ? null : body.getStr("code");
        String token = StrUtil.blankToDefault(message, code);
        if (StrUtil.isBlank(token)) {
            return "登录失败";
        }
        if (containsHan(token)) {
            return token;
        }
        return describeLoginCode(token);
    }

    static String describeLoginCode(String code) {
        if ("Operation.Failure.Username.Or.Password.Error".equals(code)) {
            return "用户名或密码错误";
        }
        if ("Operation.Failure.Auth.Too.Frequency".equals(code)
                || code != null && code.contains("Too.Frequency")) {
            return "登录太频繁已被限制，请稍后重试";
        }
        if ("Operation.Failure.User.Locked".equals(code) || code != null && code.contains("User.Locked")) {
            return "账号被临时锁定，请稍后重试";
        }
        if ("Params.Blank.CaptchaText".equals(code) || "Params.Blank.CaptchaCode".equals(code)
                || "Operation.Failure.Captcha.Invalid".equals(code)) {
            return "登录需要图形验证码，请稍后重试";
        }
        if ("Operation.Failure.FId.Not.Found".equals(code) || "Params.Blank.FId".equals(code)) {
            return "登录会话已失效";
        }
        if (code != null && code.contains("Captcha")) {
            return "登录需要验证码，请稍后重试";
        }
        if ("NEED_TWO_FACTOR".equals(code)) {
            return "账号开启了二次验证，无法自动登录";
        }
        if ("NEED_UPDATE_PASSWORD".equals(code)) {
            return "账号需要先修改密码";
        }
        if ("NEED_READ_TERMS".equals(code)) {
            return "账号需要先同意协议";
        }
        return code;
    }

    // ==================== 签到结果判定 ====================

    /**
     * 未登录时接口返回 TodayHaveSign=true，且 SignDetail.UserID 为 -1。
     * 已登录但今天还没签到时，SignDetail 为 null，TodayHaveSign 为 false。
     */
    static boolean isTrustedSignDetail(JSONObject detail) {
        if (detail == null || !detail.containsKey("TodayHaveSign")) {
            return false;
        }
        JSONObject signDetail = detail.getJSONObject("SignDetail");
        if (signDetail == null || signDetail.isEmpty()) {
            return !Boolean.TRUE.equals(detail.getBool("TodayHaveSign"));
        }
        Integer userId = signDetail.getInt("UserID");
        return userId != null && userId > 0;
    }

    static boolean signedSuccessfully(String body) {
        if (body == null) {
            return false;
        }
        String trimmed = body.trim();
        if ("true".equalsIgnoreCase(trimmed) || "1".equals(trimmed)) {
            return true;
        }
        if (trimmed.isEmpty() || "false".equalsIgnoreCase(trimmed) || "0".equals(trimmed)) {
            return false;
        }
        JSONObject json = parseObject(trimmed);
        if (json == null) {
            return trimmed.contains("成功");
        }
        if (json.containsKey("TodayHaveSign")) {
            return Boolean.TRUE.equals(json.getBool("TodayHaveSign"));
        }
        if (json.containsKey("success") && !Boolean.TRUE.equals(json.getBool("success"))) {
            return false;
        }
        if (json.containsKey("status")) {
            return json.getInt("status", 0) == 1;
        }
        return true;
    }

    // ==================== 请求与工具 ====================

    HttpResult get(String url) {
        return wrap(http.get(url));
    }

    /** 带自定义头的 GET：评论区等接口需要 Referer 指回帖子详情页。 */
    HttpResult get(String url, Map<String, String> headers) {
        return wrap(http.get(url, headers));
    }

    HttpResult post(String url, String body, Map<String, String> headers) {
        requireRunning();
        return wrap(http.post(url, body, headers));
    }

    HttpResult post(String url, String body, String contentType, Map<String, String> headers, int timeoutMillis) {
        requireRunning();
        return wrap(http.post(url, body, contentType, headers, timeoutMillis));
    }

    Page follow(String url) {
        SiemensHttp.Page page = http.follow(url);
        return page == null ? null : new Page(page.url, page.body);
    }

    /** 把通道路由的结果包装成主类的兼容壳类型。 */
    private static HttpResult wrap(SiemensHttp.HttpResult result) {
        return new HttpResult(result.status, result.body, result.location);
    }

    private Profile loadProfile() {
        Page page = follow(entryUrl);
        if (page == null || isOneIdLoginPage(page.body)) {
            return Profile.empty();
        }
        Matcher userId = USER_ID_PATTERN.matcher(page.body);
        return new Profile(userId.find() ? userId.group(1) : "",
                readableText(elementText(page.body, "h6.singleLine")),
                readableText(elementText(page.body, "a[href*=MyPrize]")));
    }

    /** 取首页上的用户名和西币，用 Jsoup 解析，失败返回 null。 */
    static String elementText(String html, String selector) {
        try {
            org.jsoup.nodes.Element element = org.jsoup.Jsoup.parse(html).selectFirst(selector);
            return element == null ? null : element.text();
        } catch (Exception e) {
            return null;
        }
    }

    String supportBaseUrl() {
        return supportBaseUrl;
    }

    Map<String, String> environment() {
        return environment;
    }

    /** 内容库文件，跟着 state 目录走，重建容器只要挂载了 state 就不会丢。 */
    ContentBank contentBank() {
        if (contentBank == null) {
            contentBank = new ContentBank(this, stateDir().resolve("siemens-content-bank.json"));
        }
        return contentBank;
    }

    /** 三账号互相配合的轮次文件，懒加载。 */
    SiemensPipeline pipeline() {
        if (pipeline == null) {
            pipeline = new SiemensPipeline(this);
        }
        return pipeline;
    }

    /** 已经上报过的故事审核通知 ID，按账号存，避免每天重复报同一批结果。 */
    Set<String> handledReviewIds() {
        Set<String> ids = new HashSet<>();
        Path file = reviewIdsPath();
        if (file == null || !Files.exists(file)) {
            return ids;
        }
        try {
            String text = StateStore.readText(file);
            for (String line : text.split("\\R")) {
                if (StrUtil.isNotBlank(line)) {
                    ids.add(line.trim());
                }
            }
        } catch (Exception e) {
            // 读不到就当没处理过，最多重复报一次。
        }
        return ids;
    }

    void markReviewHandled(String noticeId) {
        if (StrUtil.isBlank(noticeId)) {
            return;
        }
        Path file = reviewIdsPath();
        if (file == null) {
            return;
        }
        // 一行一条的台账，追加即可，不需要整体重写。
        StateStore.of(stateDir()).appendLine(file, noticeId);
    }

    /**
     * 已经确认处理过的西币奖励通知 ID，按账号存。
     * 领取接口对同一笔奖励幂等（重复提交回「已领取过」），所以记账只是为了少抓详情页；
     * 只有真的领到、或站点明确说已领过才写，网络失败不写，留给下次重试。
     */
    Set<String> handledCoinNotices() {
        Set<String> ids = new HashSet<>();
        Path file = coinNoticePath();
        if (file == null || !Files.exists(file)) {
            return ids;
        }
        try {
            String text = StateStore.readText(file);
            for (String line : text.split("\\R")) {
                if (StrUtil.isNotBlank(line)) {
                    ids.add(line.trim());
                }
            }
        } catch (Exception e) {
            // 读不到就当没处理过，最多重复提交一次，站点会回「已领取」。
        }
        return ids;
    }

    void markCoinNoticeHandled(String noticeId) {
        if (StrUtil.isBlank(noticeId)) {
            return;
        }
        Path file = coinNoticePath();
        if (file == null) {
            return;
        }
        // 一行一条的台账，追加即可。
        StateStore.of(stateDir()).appendLine(file, noticeId);
    }

    private Path coinNoticePath() {
        String username = environment == null ? null : environment.get(USERNAME_KEY);
        if (StrUtil.isBlank(username)) {
            return null;
        }
        return stateDir().resolve("siemens-coin-notices-" + sha1Hex(username.trim()).substring(0, 12) + ".txt");
    }

    /**
     * 7 天挑战赛今天是否已经答过。
     * 答题接口不限制当天重复提交（同一题连答三次都返回成功），所以「今天答过没有」
     * 只能靠本地记录，否则多容器或重跑会把站点当刷分入口。
     */
    boolean challengeAnsweredToday() {
        Path file = challengeMarkerPath();
        if (file == null || !Files.exists(file)) {
            return false;
        }
        try {
            String saved = StateStore.readText(file).trim();
            return LocalDate.now(Clock.SHANGHAI).toString().equals(saved);
        } catch (Exception e) {
            return false;
        }
    }

    void markChallengeAnswered() {
        Path file = challengeMarkerPath();
        if (file == null) {
            return;
        }
        StateStore.of(stateDir()).writeAtomic(file, LocalDate.now(Clock.SHANGHAI).toString());
    }

    /**
     * 今天是否已经签到过，用于看板「今日已签到」与头条显示。
     * <p>
     * 与 {@link #alreadyRanToday()} 严格分开：那个标记是 {@link #completeDailyTasks()}
     * 的去重闸门，写进去就会让当天的每日任务一条都不做（防止重复发帖被判灌水）。
     * 签到与每日任务是两件事——{@code SIEMENS_DAILY_TASKS=false} 时只签到不做任务，
     * 那种情况下如果把签到记进 ran 标记，将来重新打开任务开关会整天被这道闸门挡掉。
     */
    boolean signedToday() {
        Path file = signMarkerPath();
        if (file == null || !Files.exists(file)) {
            return false;
        }
        try {
            return LocalDate.now(Clock.SHANGHAI).toString().equals(StateStore.readText(file).trim());
        } catch (Exception e) {
            return false;
        }
    }

    /** 记下今天已签到。日期口径与 {@link #signedToday()} 一致，都按北京时间。 */
    void markSignedToday() {
        Path file = signMarkerPath();
        if (file == null) {
            return;
        }
        StateStore.of(stateDir()).writeAtomic(file, LocalDate.now(Clock.SHANGHAI).toString());
    }

    private Path signMarkerPath() {
        String username = environment == null ? null : environment.get(USERNAME_KEY);
        if (StrUtil.isBlank(username)) {
            return null;
        }
        return stateDir().resolve("siemens-signed-" + sha1Hex(username.trim()).substring(0, 12) + ".txt");
    }

    private Path challengeMarkerPath() {
        String username = environment == null ? null : environment.get(USERNAME_KEY);
        if (StrUtil.isBlank(username)) {
            return null;
        }
        return stateDir().resolve("siemens-challenge-" + sha1Hex(username.trim()).substring(0, 12) + ".txt");
    }

    private Path reviewIdsPath() {
        String username = environment == null ? null : environment.get(USERNAME_KEY);
        if (StrUtil.isBlank(username)) {
            return null;
        }
        return stateDir().resolve("siemens-story-reviews-" + sha1Hex(username.trim()).substring(0, 12) + ".txt");
    }

    /** 故事帖连续被拒天数的记录文件，按账号区分。 */
    Path storyRejectStreakPath() {
        String username = environment == null ? null : environment.get(USERNAME_KEY);
        if (StrUtil.isBlank(username)) {
            return null;
        }
        return stateDir().resolve("siemens-story-streak-" + sha1Hex(username.trim()).substring(0, 12) + ".txt");
    }

    String currentUserId() {
        return currentUserId;
    }

    Map<String, String> supportHeaders(String referer) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Requested-With", "XMLHttpRequest");
        headers.put("Origin", origin(supportBaseUrl));
        headers.put("Referer", referer);
        return headers;
    }

    static String resolveUrl(String current, String location) {
        return URI.create(current).resolve(location).toString();
    }

    static String origin(String url) {
        URI uri = URI.create(url);
        if (uri.getPort() < 0) {
            return uri.getScheme() + "://" + uri.getHost();
        }
        return uri.getScheme() + "://" + uri.getHost() + ":" + uri.getPort();
    }

    static String encode(String value) {
        return TextUtil.encode(value);
    }

    static String cleanTitle(String value) {
        if (value == null) {
            return "";
        }
        String cleaned = value.replace("标题：", "").replace("标题:", "").trim();
        return cleaned.length() > 40 ? cleaned.substring(0, 40) : cleaned;
    }

    static String inputValue(String html, String name) {
        if (html == null) {
            return "";
        }
        Matcher matcher = Pattern.compile("name=\"" + name + "\"[^>]*value=\"([^\"]*)\"", Pattern.CASE_INSENSITIVE)
                .matcher(html);
        return matcher.find() ? matcher.group(1) : "";
    }

    static String attributeValue(String html, String name) {
        if (html == null) {
            return null;
        }
        Matcher matcher = Pattern.compile(name + "=\"([^\"]*)\"").matcher(html);
        return matcher.find() ? matcher.group(1) : null;
    }

    static String readableText(String text) {
        if (StrUtil.isBlank(text) || text.contains("@")) {
            return null;
        }
        return StrUtil.trim(text);
    }

    static String abbreviate(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.replaceAll("\\s+", " ").trim();
        return trimmed.length() <= 180 ? trimmed : trimmed.substring(0, 180);
    }

    static JSONObject parseObject(String body) {
        if (StrUtil.isBlank(body) || !JSONUtil.isTypeJSONObject(body)) {
            return null;
        }
        return JSONUtil.parseObj(body);
    }

    private static String group(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text == null ? "" : text);
        return matcher.find() ? matcher.group(1) : null;
    }

    static boolean containsHan(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) >= 0x4E00) {
                return true;
            }
        }
        return false;
    }

    static Integer parseIntOrNull(String value) {
        try {
            return StrUtil.isBlank(value) ? null : Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String trimTrailingSlash(String url) {
        return TextUtil.trimTrailingSlash(url);
    }

    /**
     * 兼容壳：真正的实现在 {@link SiemensHttp.Page}。
     * <p>
     * 动作类里有 40 处写的是 {@code SiemensCheckInTask.Page}，用一个空壳继承过去比
     * 全局改 40 处引用更省，也保留了「这个类型属于西门子站点」的语义。
     */
    static final class Page extends SiemensHttp.Page {
        Page(String url, String body) {
            super(url, body);
        }
    }

    /** 兼容壳：真正的实现在 {@link SiemensHttp.HttpResult}。 */
    static final class HttpResult extends SiemensHttp.HttpResult {
        HttpResult(int status, String body, String location) {
            super(status, body, location);
        }
    }

    static final class Profile {
        final String userId;
        final String name;
        final String coin;

        Profile(String userId, String name, String coin) {
            this.userId = userId;
            this.name = name;
            this.coin = coin;
        }

        static Profile empty() {
            return new Profile("", null, null);
        }
    }
}
