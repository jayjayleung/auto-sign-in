package org.jayjay.autosignin.task;

import org.jayjay.autosignin.util.Clock;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.jayjay.autosignin.state.StateStore;
import org.jayjay.autosignin.util.AiClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 西门子的文案生成：两条链路、熔断、去重、内置兜底。
 * <p>
 * 从 {@link SiemensCheckInTask} 抽出来，因为它是站点里唯一有「自身运行状态」的部分：
 * <ul>
 *   <li>{@code mallUnavailable}：商城 AI 这次不可用，别再试；</li>
 *   <li>{@code aiFailures} / {@code aiGaveUp}：连续失败就熔断本轮，不再白等超时；</li>
 *   <li>{@code cachedMallToken}：商城 token 本轮缓存；</li>
 *   <li>{@code fallbackUses}：兜底文案按类型轮换，避免同一天重复取同一条。</li>
 * </ul>
 * 这些状态只有文案生成自己关心，放在主类里既让它显得复杂，也容易被别的逻辑误改。
 * <p>
 * 主类的登录流程通过 {@code mallTokenSupplier} 注入：文案生成只需要「拿到 token」，
 * 不需要知道密码登录怎么走，因此这里不依赖登录细节。
 */
final class SiemensCopywriter {

    /** 连续失败几次就熔断本轮。 */
    private static final int AI_FAILURE_LIMIT = 2;
    /** 单条文案生成的超时。 */
    static final int AI_TIMEOUT_MILLIS = 100_000;
    /**
     * 外部文案接口的输出上限：0 表示交给 {@code AiClient} 用统一预算
     * （AI_MAX_TOKENS，默认 8000）。
     * <p>
     * 原来这里写死 2000，注释还说「给足预算」，但推理模型的思维链也计入该额度：
     * 实测 200 字正文要 1300 到 2500 个 reasoning token，2000 会让正文被挤成空串，
     * 而 {@code completeOrNull} 只会静默返回 null 去降级，看不出是被截断。
     */
    private static final int MAX_TOKENS = 0;
    /** 商城西游 AI 的问答接口。 */
    private static final String AI_CHAT_URL = "https://dida-server.siemens.com.cn/v1/external_chat/qa";
    private static final String MALL_REFERER = "https://mall.siemens.com.cn/pcweb/xiyouAi?platform=3";

    /**
     * 生成结果：内容 + 是否该把本次任务判为失败。
     * <p>
     * 用结果对象而不是直接改任务状态，是为了让这个类不依赖任务对象——
     * 「要不要记一次任务失败」属于编排层，不属于文案生成层。
     */
    static final class Result {
        private final String content;
        private final boolean failed;

        private Result(String content, boolean failed) {
            this.content = content;
            this.failed = failed;
        }

        static Result ok(String content) {
            return new Result(content, false);
        }

        static Result empty() {
            return new Result(null, true);
        }

        String content() {
            return content;
        }

        boolean ok() {
            return StrUtil.isNotBlank(content);
        }

        boolean failed() {
            return failed;
        }
    }

    private final AiClient aiClient;
    private final SiemensHttp http;
    private final Path stateDir;
    private final Map<String, String> environment;
    private final Supplier<String> mallTokenSupplier;

    /** 外部接口连续失败次数。 */
    private int aiFailures;
    /** 本轮是否已确认拿不到文案。 */
    private boolean aiGaveUp;
    /** 商城 AI 侧是否已放弃。只描述商城侧，不能反过来挡住仍可用的外部接口。 */
    private boolean mallUnavailable;
    /** 商城 token，本轮内复用。 */
    private String cachedMallToken;
    /** 兜底文案每种类型已取用几次。 */
    private final Map<String, Integer> fallbackUses = new LinkedHashMap<String, Integer>();

    SiemensCopywriter(AiClient aiClient, SiemensHttp http, Path stateDir,
                      Map<String, String> environment, Supplier<String> mallTokenSupplier) {
        this.aiClient = aiClient;
        this.http = http;
        this.stateDir = stateDir;
        this.environment = environment;
        this.mallTokenSupplier = mallTokenSupplier;
    }

    /** 本轮是否已经确定再也拿不到 AI 文案。调用方据此中止「逐个候选重试」的循环。 */
    boolean exhausted() {
        return aiGaveUp;
    }

    /**
     * 生成「自己发起」的内容（发帖、故事帖、提问），AI 不可用时用内置文案兜底。
     * <p>
     * 兜底只覆盖这几类：它们没有原帖可参照，通用文案最多是平淡，不会答非所问。
     */
    Result unique(String prompt, String kind) {
        String previous = loadLastContent(kind);
        String content = null;
        try {
            content = generateWithAi(prompt, previous);
        } catch (RuntimeException e) {
            System.out.println("[西门子] AI 生成异常：" + e.getMessage() + "，改用内置文案");
            mallUnavailable = true;
            noteFailure();
        }
        if (StrUtil.isBlank(content)) {
            content = fallbackContent(kind);
            if (StrUtil.isBlank(content)) {
                return Result.empty();
            }
            System.out.println("[西门子] " + kind + " 使用内置文案");
            rememberContent(kind, content);
            return Result.ok(content);
        }
        if (SiemensContentMatch.tooSimilar(content, previous) && !exhausted()) {
            System.out.println("[西门子] " + kind + "内容与上次过于接近，重写一次");
            String retry = generateWithAi(prompt + "\n（务必换一个完全不同的开头和例子。）", previous);
            if (StrUtil.isNotBlank(retry)) {
                content = retry;
            }
        }
        rememberContent(kind, content);
        return Result.ok(content);
    }

    /**
     * 生成必须贴合原帖的内容（回帖、评论、回答）。
     * <p>
     * 与 {@link #unique} 的区别是<b>没有兜底</b>：拿不到内容、AI 不可用、
     * 或结果和原文对不上时返回失败，由调用方跳过本次任务。
     * 之前这类动作在 AI 失败时会退回通用文案，顶着「回复：xxx」的标题发一段
     * 和原帖毫无关系的话，比少做一项任务糟糕得多。
     */
    Result related(String prompt, String kind, String source) {
        if (StrUtil.isBlank(source)) {
            System.out.println("[西门子] " + kind + " 缺少原文，跳过本次任务");
            return Result.empty();
        }
        String previous = loadLastContent(kind);
        String content = null;
        try {
            content = generateWithAi(prompt, previous);
        } catch (RuntimeException e) {
            System.out.println("[西门子] AI 生成异常：" + e.getMessage() + "，跳过本次 " + kind);
            mallUnavailable = true;
            noteFailure();
        }
        if (StrUtil.isBlank(content)) {
            // 这里刻意不取兜底：通用文案和原帖无关，不能发出去。
            System.out.println("[西门子] " + kind + " 没有可用内容，跳过本次任务");
            return Result.empty();
        }
        if (!SiemensContentMatch.mentionsSource(content, source)) {
            // 重写也要先看熔断状态：接口已放弃时再要一次只会白等一轮超时。
            if (exhausted()) {
                System.out.println("[西门子] 文案接口不可用，" + kind + " 不再重写，跳过本次任务");
                return Result.empty();
            }
            System.out.println("[西门子] " + kind + " 内容与原帖关联太弱，重写一次");
            String retry = generateWithAi(prompt + "\n（必须紧扣原文里提到的具体对象、现象或步骤，"
                    + "不要写成泛泛而谈的通用建议。）", previous);
            if (StrUtil.isNotBlank(retry) && SiemensContentMatch.mentionsSource(retry, source)) {
                content = retry;
            } else {
                System.out.println("[西门子] " + kind + " 重写后仍与原帖脱节，跳过本次任务");
                return Result.empty();
            }
        }
        if (SiemensContentMatch.tooSimilar(content, previous) && !exhausted()) {
            System.out.println("[西门子] " + kind + "内容与上次过于接近，重写一次");
            String retry = generateWithAi(prompt + "\n（务必换一个完全不同的开头和例子。）", previous);
            // 重写后必须再过一次相关性校验：去重那次可能改出一个跑题的内容。
            if (StrUtil.isNotBlank(retry) && SiemensContentMatch.mentionsSource(retry, source)) {
                content = retry;
            } else if (StrUtil.isNotBlank(retry)) {
                System.out.println("[西门子] " + kind + " 去重重写后与原帖脱节，保留原内容");
            }
        }
        rememberContent(kind, content);
        return Result.ok(content);
    }

    /**
     * 两条链路依次尝试：外部 OpenAI 兼容接口优先，商城 AI 兜底。
     * 任一条拿到内容就把失败计数清零。
     */
    String generateWithAi(String prompt, String avoid) {
        String varied = prompt + "\n（今天是 " + LocalDate.now(Clock.SHANGHAI) + "，请换一个与以往不同的角度和说法"
                + (StrUtil.isBlank(avoid) ? "。" : "，不要与下面这段雷同：" + avoid + "。");
        // 熔断后跳过外部接口，直接走商城 AI 兜底，不再为死掉的网关反复等超时。
        String external = aiGaveUp ? null : askExternalWithRetry(varied);
        if (StrUtil.isNotBlank(external)) {
            aiFailures = 0;
            return external;
        }
        if (mallUnavailable) {
            noteFailure();
            return null;
        }
        String token = mallToken();
        if (StrUtil.isBlank(token)) {
            mallUnavailable = true;
            noteFailure();
            return null;
        }
        String answer = askMallAi(token, varied);
        if (StrUtil.isBlank(answer) && StrUtil.isNotBlank(avoid)) {
            answer = askMallAi(token, prompt + "\n（今天是 " + LocalDate.now(Clock.SHANGHAI) + "，换个说法重新写一遍。）");
        }
        if (StrUtil.isBlank(answer)) {
            mallUnavailable = true;
            noteFailure();
        } else {
            aiFailures = 0;
        }
        return answer;
    }

    /** 记一次「两条链路都没拿到内容」，连续到上限就熔断本轮。 */
    private void noteFailure() {
        aiFailures++;
        if (aiFailures >= AI_FAILURE_LIMIT && !aiGaveUp) {
            aiGaveUp = true;
            System.out.println("[西门子] 文案接口连续 " + aiFailures + " 次失败，本轮不再生成文案");
        }
    }

    /** 外部接口：主模型失败后换备用模型重试一次。 */
    private String askExternalWithRetry(String prompt) {
        if (!externalConfigured()) {
            return null;
        }
        String primary = aiClient.completeOrNull(null, prompt, false, MAX_TOKENS, AI_TIMEOUT_MILLIS, "西门子");
        if (StrUtil.isNotBlank(primary)) {
            return primary;
        }
        String retry = aiClient.completeOrNull(null, prompt, true, MAX_TOKENS, AI_TIMEOUT_MILLIS, "西门子");
        if (StrUtil.isNotBlank(retry)) {
            System.out.println("[西门子] 主模型失败，备用模型生成成功");
        }
        return retry;
    }

    /** 外部文案接口是否配置齐全；没配时不必按失败计数。 */
    private boolean externalConfigured() {
        return environment != null
                && StrUtil.isNotBlank(environment.get("AI_BASE_URL"))
                && StrUtil.isNotBlank(environment.get("AI_API_KEY"))
                && StrUtil.isNotBlank(environment.get("AI_MODEL"));
    }

    /** 商城 token：由主类提供，本类不关心登录细节。 */
    private String mallToken() {
        if (StrUtil.isNotBlank(cachedMallToken)) {
            return cachedMallToken;
        }
        String token = mallTokenSupplier == null ? null : mallTokenSupplier.get();
        if (StrUtil.isNotBlank(token)) {
            cachedMallToken = token;
        }
        return token;
    }

    /** 调商城西游 AI 助手。 */
    private String askMallAi(String token, String prompt) {
        JSONObject payload = JSONUtil.createObj();
        payload.set("input", prompt);
        payload.set("channel_is", true);
        payload.set("internal", true);
        // chatId 传空串时服务端会新建会话；传随机值会被判为会话失效。
        payload.set("chatId", "");
        payload.set("are", "");
        payload.set("location", "");
        payload.set("organization", "");
        payload.set("username", "");
        payload.set("category", "");
        payload.set("no_rag", false);
        payload.set("stream", false);
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Accept", "application/json");
        headers.put("Authorization", "Bearer " + token);
        headers.put("Origin", "https://mall.siemens.com.cn");
        headers.put("Referer", MALL_REFERER);
        SiemensHttp.HttpResult result = http.post(AI_CHAT_URL, payload.toString(),
                "application/json;charset=UTF-8", headers, AI_TIMEOUT_MILLIS);
        JSONObject body = SiemensCheckInTask.parseObject(result.body);
        if (body == null) {
            System.out.println("[西门子] AI 助手 HTTP " + result.status + "，改用内置文案");
            mallUnavailable = true;
            return null;
        }
        String answer = body.getStr("Ans");
        if (StrUtil.isBlank(answer)) {
            System.out.println("[西门子] AI 助手没有返回内容：" + body.getStr("message"));
            return null;
        }
        // 商城 AI 的答案尾部会附「本回复知识来源：…」和一串引用角标，直接发到论坛
        // 会明显像机器生成，先清掉。
        String cleaned = SiemensCheckInTask.stripAiCitations(answer);
        return StrUtil.isBlank(cleaned) ? null : cleaned;
    }

    // ==================== 兜底与去重基准 ====================

    /**
     * 内置兜底文案，只在 AI 不可用时使用。
     * 用「当天序号 + 账号哈希 + 第几次取用」选条目，避免多个账号同一天发出同样的内容。
     */
    String fallbackContent(String kind) {
        if (kind == null) {
            return null;
        }
        if ("posttitle".equals(kind)) {
            return pick(SiemensCheckInTask.POST_TITLES, kind);
        }
        if ("postbody".equals(kind)) {
            return pick(SiemensCheckInTask.POST_BODIES, kind);
        }
        if ("storytitle".equals(kind)) {
            return pick(SiemensCheckInTask.STORY_TITLES, kind);
        }
        if ("storybody".equals(kind)) {
            return pick(SiemensCheckInTask.STORY_BODIES, kind);
        }
        if ("asktitle".equals(kind)) {
            return pick(SiemensCheckInTask.ASK_TITLES, kind);
        }
        if ("askbody".equals(kind)) {
            return pick(SiemensCheckInTask.ASK_BODIES, kind);
        }
        return null;
    }

    private String pick(String[] pool, String kind) {
        if (pool == null || pool.length == 0) {
            return null;
        }
        Integer used = fallbackUses.get(kind);
        int next = used == null ? 0 : used;
        fallbackUses.put(kind, next + 1);
        String username = environment == null ? null : environment.get(SiemensCheckInTask.USERNAME_KEY);
        // 用日期 + 账号哈希 + 取用次数共同定位，账号不同基本不会落到同一条。
        int seed = LocalDate.now(Clock.SHANGHAI).getDayOfYear();
        if (StrUtil.isNotBlank(username)) {
            seed += Math.abs(username.trim().hashCode());
        }
        return pool[Math.abs(seed + next) % pool.length];
    }

    private void rememberContent(String kind, String content) {
        if (stateDir == null) {
            return;
        }
        StateStore.of(stateDir).writeAtomic(stateDir.resolve("siemens-" + kind + ".txt"), content);
    }

    /** 取上次运行留下的内容，作为今天的对照。 */
    private String loadLastContent(String kind) {
        if (stateDir == null) {
            return null;
        }
        Path file = stateDir.resolve("siemens-" + kind + ".txt");
        if (!Files.exists(file)) {
            return null;
        }
        return StateStore.readText(file);
    }
}
