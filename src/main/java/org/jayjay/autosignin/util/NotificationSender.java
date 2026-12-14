package org.jayjay.autosignin.util;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.extra.mail.MailAccount;
import cn.hutool.extra.mail.MailUtil;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.json.JSONObject;
import org.jayjay.autosignin.config.Options;
import org.jayjay.autosignin.entity.NotificationSection;

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * 根据各通知渠道的配置发送签到结果，消息格式统一由 MessageRenderer 生成。
 * <p>
 * 渠道凭据通过构造函数注入：以前是 public 字段在初始化时直接读 {@code System.getenv}，
 * 单元测试只能靠改环境变量或反射才能替换，也容易在日志里误打印。
 */
public class NotificationSender {

    static final String PUSH_PLUS_URL = "https://www.pushplus.plus/send";
    private static final int IO_TIMEOUT_MS = 10_000;
    private final long deliveryTimeoutMs;
    private final String emailUsername;
    private final String emailPassword;
    private final String emailTo;
    private final String pushPlusToken;
    private final String serverChanToken;

    /** 生产入口：从进程环境变量读凭据。 */
    public NotificationSender() {
        this(Options.fromEnvironment());
    }

    /** 显式注入配置，测试与多实例场景用。 */
    public NotificationSender(Options options) {
        this(options, 30_000);
    }

    NotificationSender(Options options, long deliveryTimeoutMs) {
        this.deliveryTimeoutMs = deliveryTimeoutMs;
        Options source = options == null ? Options.empty() : options;
        this.emailUsername = source.text(EMAIL_USERNAME_KEY, "");
        this.emailPassword = source.text(EMAIL_PASSWORD_KEY, "");
        this.emailTo = source.text(EMAIL_TO_KEY, "");
        this.pushPlusToken = source.text(PUSH_PLUS_TOKEN_KEY, "");
        this.serverChanToken = source.text(SERVER_CHAN_TOKEN_KEY, "");
    }

    static final String EMAIL_USERNAME_KEY = "EMAIL_USERNAME";
    static final String EMAIL_PASSWORD_KEY = "EMAIL_PASSWORD";
    static final String EMAIL_TO_KEY = "EMAIL_TO";
    static final String PUSH_PLUS_TOKEN_KEY = "PUSH_PLUS_TOKEN";
    static final String SERVER_CHAN_TOKEN_KEY = "SERVER_CHAN_TOKEN";

    /**
     * 通知标题。默认固定为「签到结果」，有站点失败时追加异常数，
     * 这样锁屏上也能看出今天要不要点开排查。
     * <p>
     * 判定只看 {@link NotificationSection#failed()}，与文案无关。
     */
    String buildTitle(List<NotificationSection> sections) {
        int failed = 0;
        if (sections != null) {
            for (NotificationSection section : sections) {
                if (section != null && section.hasContent() && section.failed()) {
                    failed++;
                }
            }
        }
        return failed > 0 ? "签到结果（" + failed + " 个异常）" : "签到结果";
    }


    /**
     * 过滤无有效内容的任务结果，并依次调用已配置的通知渠道。
     */
    public void send(List<NotificationSection> sections) {
        send(sections, null);
    }

    /**
     * 指定标题发送；标题留空时按结果自动生成。
     * 各渠道互不影响：某个渠道抛异常只记日志，其余渠道照发。
     */
    public void send(List<NotificationSection> sections, String title) {
        List<NotificationSection> sendableSections = sections.stream()
                .filter(NotificationSection::hasContent)
                .collect(Collectors.toList());
        if (CollUtil.isEmpty(sendableSections)) {
            System.out.println("[通知] 没有需要发送的签到结果，跳过通知");
            return;
        }
        String subject = StrUtil.isBlank(title) ? buildTitle(sendableSections) : title;
        deliver("邮件", () -> sendEmail(sendableSections, subject));
        deliver("PushPlus", () -> sendPushPlus(sendableSections, subject));
        deliver("Server酱", () -> sendServerChan(sendableSections, subject));
    }

    private void deliver(String channel, Runnable action) {
        if (Thread.currentThread().isInterrupted()) {
            return;
        }
        FutureTask<Void> delivery = new FutureTask<>(action, null);
        Thread worker = new Thread(delivery, "notify-" + channel);
        worker.setDaemon(true);
        worker.start();
        try {
            delivery.get(deliveryTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            delivery.cancel(true);
            System.out.println("[通知] " + channel + " 超时，投递状态未知");
        } catch (InterruptedException e) {
            delivery.cancel(true);
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            System.out.println("[通知] " + channel + " 通知发送失败：" + redact(String.valueOf(e.getCause().getMessage())));
        }
    }

    /**
     * 异常信息里可能带请求地址，Server酱的令牌就在地址里。
     * 过短的值不替换，否则会把报错里的普通字母一起打码。
     */
    private String redact(String message) {
        String text = message;
        for (String secret : new String[]{serverChanToken, pushPlusToken, emailPassword}) {
            if (StrUtil.isNotBlank(secret) && secret.trim().length() >= 6) {
                text = text.replace(secret, "***");
            }
        }
        return StrUtil.maxLength(text, 200);
    }

    /**
     * 使用 HTML 格式发送邮件通知；邮箱配置不完整时跳过。
     */
    public void sendEmail(List<NotificationSection> sections, String title) {
        System.out.println("[通知] 开始发送邮件通知");
        if (StrUtil.isBlank(emailUsername) || StrUtil.isBlank(emailPassword) || StrUtil.isBlank(emailTo)) {
            System.out.println("[通知] 邮件通知未配置，跳过发送");
            return;
        }

        MailAccount account = new MailAccount();
        account.setHost("smtp."+extractDomain());
        //端口25是不加密的，465是SSL/TLS加密的 587是STARTTLS加密的
        //如果使用465端口，需要在邮箱设置中开启SSL/TLS加密，否则会报错
        //如果使用587端口，需要在邮箱设置中开启STARTTLS加密，否则会报错
        //如果使用25端口，不需要在邮箱设置中开启加密，但是会有安全风险，不建议使用
//        account.setPort(25);
        account.setConnectionTimeout(IO_TIMEOUT_MS).setTimeout(IO_TIMEOUT_MS).setWriteTimeout(IO_TIMEOUT_MS);
        account.setPort(465);
        account.setSslEnable(true);
//        account.setStarttlsEnable(true);
        account.setAuth(true);
        account.setFrom(emailUsername);
        account.setUser(emailUsername);
        account.setPass(emailPassword);
        String message = MessageRenderer.toHtml(sections);
        MailUtil.send(account, CollUtil.toList(emailTo.split(",")),
                title, message, true);
        System.out.println("[通知] 邮件通知发送成功");
    }


    /**
     * 使用 Markdown 模板发送 PushPlus 通知；Token 未配置时跳过。
     */
    public void sendPushPlus(List<NotificationSection> sections, String title) {
        System.out.println("[通知] 开始发送 PushPlus 通知");
        if (StrUtil.isBlank(pushPlusToken)) {
            System.out.println("[通知] PushPlus 通知未配置，跳过发送");
            return;
        }
        JSONObject body = createPushPlusBody(sections, title);
        // try-with-resources：响应持有底层连接，读完即关，避免每发一次通知泄漏一个 socket。
        try (HttpResponse response = HttpRequest.post(PUSH_PLUS_URL)
                .header("Content-Type", "application/json")
                .timeout(IO_TIMEOUT_MS).body(body.toString()).execute()) {
            checkResponse(response, 200);
        }
    }

    /**
     * 构造 PushPlus Markdown 请求体，独立出来以便验证渠道格式映射。
     */
    JSONObject createPushPlusBody(List<NotificationSection> sections) {
        return createPushPlusBody(sections, buildTitle(sections));
    }

    JSONObject createPushPlusBody(List<NotificationSection> sections, String title) {
        JSONObject body = new JSONObject();
        body.set("token", pushPlusToken);
        body.set("title", title);
        body.set("content", MessageRenderer.toMarkdown(sections));
        body.set("template", "markdown");
        return body;
    }

    /**
     * 使用 Markdown 格式发送 Server酱通知；Token 未配置时跳过。
     */
    public void sendServerChan(List<NotificationSection> sections, String title) {
        System.out.println("[通知] 开始发送 Server酱通知");
        if (StrUtil.isBlank(serverChanToken)) {
            System.out.println("[通知] Server酱通知未配置，跳过发送");
            return;
        }
        String url = "https://sctapi.ftqq.com/" + serverChanToken + ".send";
        JSONObject body = new JSONObject();
//        body.set("token", serverChanToken);
        body.set("title", title);
        String message = MessageRenderer.toMarkdown(sections);
//        System.out.println(message);
        body.set("desp", message);
        try (HttpResponse response = HttpRequest.post(url)
                .header("Content-Type", "application/json")
                .timeout(IO_TIMEOUT_MS).body(body.toString()).execute()) {
            checkResponse(response, 0);
        }
    }

    private static void checkResponse(HttpResponse response, int expectedCode) {
        if (!response.isOk()) {
            throw new IllegalStateException("HTTP " + response.getStatus());
        }
        Integer code;
        try {
            code = cn.hutool.json.JSONUtil.parseObj(response.body()).getInt("code");
        } catch (RuntimeException e) {
            throw new IllegalStateException("无效通知响应");
        }
        if (code == null || code != expectedCode) {
            throw new IllegalStateException("通知服务返回异常码 " + code);
        }
        System.out.println("[通知] 服务已接收");
    }

    /** 从发件邮箱地址中提取 SMTP 域名。 */
    public String extractDomain() {
        if (emailUsername == null) {
            return null;
        }
        return ReUtil.getGroup1("@([^@]+)$", emailUsername);
    }

}
