package org.jayjay.autosignin.util;

import cn.hutool.json.JSONObject;
import org.jayjay.autosignin.entity.MessageBlock;
import org.jayjay.autosignin.entity.MessageLine;
import org.jayjay.autosignin.entity.NotificationSection;
import org.jayjay.autosignin.entity.SiteResult;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class NotificationSenderTest {

    @Test
    public void pushPlusUsesMarkdownTemplate() {
        MessageBlock block = new MessageBlock()
                .addLine(new MessageLine().appendBold("账号").append("（one@example.com）"))
                .addLine("签到结果：今日已签到");
        NotificationSection section = new NotificationSection("云桥签到", Collections.singletonList(block));
        // 构造注入取代「设 public 字段」：字段已改为私有终态，测试不再依赖可变状态。
        NotificationSender sender = new NotificationSender(
                org.jayjay.autosignin.config.Options.of(
                        java.util.Collections.singletonMap("PUSH_PLUS_TOKEN", "test-token")));

        JSONObject body = sender.createPushPlusBody(Collections.singletonList(section));

        assertEquals("test-token", body.getStr("token"));
        assertEquals("签到结果", body.getStr("title"));
        assertEquals("markdown", body.getStr("template"));
        assertEquals(
                "## 云桥签到\n\n**账号**（one@example.com）  \n签到结果：今日已签到\n\n",
                body.getStr("content")
        );
    }

    @Test
    public void titleAppendsFailureCount() {
        NotificationSender sender = new NotificationSender();
        MessageBlock ok = MessageBlock.text("签到结果：今日已签到");
        MessageBlock failed = MessageBlock.text("签到失败：用户名或密码错误");

        assertEquals("签到结果", sender.buildTitle(Collections.singletonList(
                new NotificationSection("云桥签到", Collections.singletonList(ok), SiteResult.OK))));
        assertEquals("签到结果（1 个异常）", sender.buildTitle(java.util.Arrays.asList(
                new NotificationSection("云桥签到", Collections.singletonList(ok), SiteResult.OK),
                new NotificationSection("西门子签到", Collections.singletonList(failed), SiteResult.FAILED))));
        assertEquals("签到结果（2 个异常）", sender.buildTitle(java.util.Arrays.asList(
                new NotificationSection("云桥签到", Collections.singletonList(failed), SiteResult.FAILED),
                new NotificationSection("西门子签到", Collections.singletonList(failed), SiteResult.FAILED))));
    }

    /**
     * 判定的依据是状态而不是文案：改了措辞也必须还是「无异常」。
     * 这条是改造前做不到的——那时只要正文里出现「失败」两个字就会被计入。
     */
    @Test
    public void 文案出现失败字样但状态正常时不计入异常() {
        NotificationSender sender = new NotificationSender();
        NotificationSection section = new NotificationSection("永洪签到",
                Collections.singletonList(MessageBlock.text("未能确认今日是否已发帖，继续发布")),
                SiteResult.OK);

        assertEquals("签到结果", sender.buildTitle(Collections.singletonList(section)));
    }

    /** 反过来：状态是 FAILED 时，正文完全不含「失败」也要计入。 */
    @Test
    public void 状态失败但文案不含失败字样时仍然计入异常() {
        NotificationSender sender = new NotificationSender();
        NotificationSection section = new NotificationSection("永洪签到",
                Collections.singletonList(MessageBlock.text("Cookie 已过期")),
                SiteResult.FAILED);

        assertEquals("签到结果（1 个异常）", sender.buildTitle(Collections.singletonList(section)));
    }

    /** 主动跳过既不算成功也不算失败，不能计入异常数。 */
    @Test
    public void 跳过状态不计入异常() {
        NotificationSender sender = new NotificationSender();
        NotificationSection section = new NotificationSection("西门子签到",
                Collections.singletonList(MessageBlock.text("受站点每日主贴上限限制")),
                SiteResult.SKIPPED);

        assertEquals("签到结果", sender.buildTitle(Collections.singletonList(section)));
    }

    @Test
    public void oneFailingChannelDoesNotBlockOthers() {
        List<String> delivered = new ArrayList<String>();
        NotificationSender sender = new NotificationSender() {
            @Override
            public void sendEmail(List<NotificationSection> sections, String title) {
                throw new IllegalStateException("smtp down");
            }

            @Override
            public void sendPushPlus(List<NotificationSection> sections, String title) {
                delivered.add("PushPlus:" + title);
            }

            @Override
            public void sendServerChan(List<NotificationSection> sections, String title) {
                delivered.add("Server酱:" + title);
            }
        };

        sender.send(Collections.singletonList(
                new NotificationSection("运行检查", Collections.singletonList(MessageBlock.text("26 小时没有运行")))),
                "签到可能没有运行");

        assertEquals(java.util.Arrays.asList("PushPlus:签到可能没有运行", "Server酱:签到可能没有运行"), delivered);
    }

    @Test
    public void failureLogMasksTokens() {
        // 匿名子类同时完成两件事：注入凭据（构造注入）与拦掉真实发送。
        NotificationSender sender = new NotificationSender(
                org.jayjay.autosignin.config.Options.of(new java.util.HashMap<String, String>() {{
                    put("SERVER_CHAN_TOKEN", "SCT-secret-123");
                    put("EMAIL_PASSWORD", "x");
                }})) {
            @Override
            public void sendEmail(List<NotificationSection> sections, String title) {
            }

            @Override
            public void sendPushPlus(List<NotificationSection> sections, String title) {
            }

            @Override
            public void sendServerChan(List<NotificationSection> sections, String title) {
                throw new IllegalStateException("ConnectException: https://sctapi.ftqq.com/SCT-secret-123.send");
            }
        };

        PrintStream original = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true));
        try {
            sender.send(Collections.singletonList(
                    new NotificationSection("运行检查", Collections.singletonList(MessageBlock.text("提醒")))));
        } finally {
            System.setOut(original);
        }

        String log = new String(captured.toByteArray(), StandardCharsets.UTF_8);
        assertTrue(log.contains("Server酱 通知发送失败"));
        assertFalse("令牌不能出现在日志里", log.contains("SCT-secret-123"));
        assertTrue("过短的值不参与打码，报错原文要能看懂", log.contains("ConnectException"));
    }

    @Test(timeout = 3000)
    public void stalledMailStillAllowsHttpsPush() {
        assertEquals("https://www.pushplus.plus/send", NotificationSender.PUSH_PLUS_URL);
        List<String> delivered = new ArrayList<>();
        NotificationSender sender = new NotificationSender(org.jayjay.autosignin.config.Options.empty(), 150) {
            @Override
            public void sendEmail(List<NotificationSection> sections, String title) {
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void sendPushPlus(List<NotificationSection> sections, String title) {
                delivered.add("push");
            }

            @Override
            public void sendServerChan(List<NotificationSection> sections, String title) {
                delivered.add("server");
            }
        };
        sender.send(List.of(new NotificationSection("签到", List.of(MessageBlock.text("成功")))));
        assertEquals(List.of("push", "server"), delivered);
    }
}
