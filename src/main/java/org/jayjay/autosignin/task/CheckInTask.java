package org.jayjay.autosignin.task;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.Data;
import org.jayjay.autosignin.entity.MessageBlock;
import org.jayjay.autosignin.entity.MessageLine;
import org.jayjay.autosignin.entity.NotificationSection;
import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.state.StateStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Data
public abstract class CheckInTask {

    static final String userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.0.0 Safari/537.36 Edg/114.0.1823.82";


    /** 当前签到任务产生的渠道无关消息块。 */
    final List<MessageBlock> messageBlocks = new ArrayList<>();


    /** 当前任务是否启用；缺少必要配置时会关闭该任务的通知分组。 */
    boolean enabled = true;

    /**
     * 本次运行的结果状态，由任务在 {@code run()} 里显式声明。
     * <p>
     * 默认 {@link SiteResult#OK}，所以尚未改造的站点行为不变。
     * 统计异常数只看这个字段，不再从中文文案里猜——文案可以随便改。
     */
    SiteResult result = SiteResult.OK;
    /** 由主流程传入，同一个单调时钟截止时间覆盖整个站点。0 表示不限。 */
    private long deadlineNanos;

    protected long remainingMillis() {
        return deadlineNanos == 0 ? Long.MAX_VALUE : Math.max(0, (deadlineNanos - System.nanoTime()) / 1_000_000L);
    }

    protected void requireRunning() {
        if (Thread.currentThread().isInterrupted() || remainingMillis() == 0) {
            throw new IllegalStateException("任务已取消或超过时间上限");
        }
    }


    public abstract CheckInTask run() throws IOException, InterruptedException;


    public static Map<String, String> commonHeaders() {
        Map<String, String> headers = new HashMap<>();
        // 填充 HTTP 头信息
        headers.put("Accept", "application/json, text/plain, */*");
        headers.put("Accept-Encoding", "gzip, deflate");
        headers.put("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8,en-GB;q=0.7,en-US;q=0.6");
        headers.put("Content-Type", "application/json;charset=UTF-8");
        headers.put("Sec-Fetch-Dest", "empty");
        headers.put("Sec-Fetch-Mode", "cors");
        headers.put("Sec-Fetch-Site", "same-origin");
        headers.put("User-Agent", userAgent);
        // 只给 Chrome 发 sec-ch-ua-platform 而不给 sec-ch-ua，本身就是一组对不上的指纹
        headers.put("sec-ch-ua", "\"Chromium\";v=\"114\", \"Microsoft Edge\";v=\"114\", \"Not)A;Brand\";v=\"99\"");
        headers.put("sec-ch-ua-mobile", "?0");
        headers.put("sec-ch-ua-platform", "\"Windows\"");
        return headers;
    }

    /**
     * 转换json
     *
     * @param str json字符串
     * @return Json对象
     */
    public static JSONObject toJSON(String str) {
        if (StrUtil.isBlank(str)) {
            return null;
        }
        if (!JSONUtil.isTypeJSON(str)) {
            return null;
        }
        return JSONUtil.parseObj(str);
    }


    /**
     * 添加一条简单的单行消息，适用于不需要局部加粗或多行布局的结果。
     */
    protected void addMessage(String... message) {
        addMessage(new MessageBlock().addLine(message));
    }

    /**
     * 添加完整消息块，适用于多行内容或包含加粗片段的复杂结果。
     */
    protected void addMessage(MessageBlock message) {
        if (message != null && !message.isBlank()) {
            messageBlocks.add(message);
        }
    }

    /**
     * 把消息块插到最前面。
     * 有的结果（比如签到汇总行）要等任务跑完才知道完整数据，但阅读顺序应该在最前面，
     * 这种情况下用这个方法补插，避免为了凑顺序把中间结果缓存起来。
     */
    protected void addMessageFirst(String... message) {
        MessageBlock block = new MessageBlock().addLine(message);
        if (!block.isBlank()) {
            messageBlocks.add(0, block);
        }
    }

    /**
     * 将一条已包含样式语义的消息行包装为独立消息块后添加。
     */
    protected void addMessage(MessageLine message) {
        addMessage(new MessageBlock().addLine(message));
    }

    /**
     * 清空当前任务已收集的消息，供需要重试并替换中间结果的任务使用。
     */
    protected void clearMessages() {
        messageBlocks.clear();
    }


    public static void sleep(long time) {
        try {
            Thread.sleep(time);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("任务已中断", e);
        }
    }

    /**
     * 返回当前任务可发送的通知分组；未启用的任务不参与通知，但标题与结果状态仍保留。
     * <p>
     * 保留标题与状态是有意的：它们会被入口层拿去写站点快照，
     * 如果这里丢掉，「按配置关闭」就会在页面上显示成「正常完成」或空白。
     * 通知侧只看 {@link NotificationSection#hasContent()}，空消息块不会发出去。
     */
    public NotificationSection getNotificationSection() {
        NotificationSection section = buildNotificationSection();
        if (section == null) {
            return new NotificationSection();
        }
        // 结果状态以任务声明的为准：子类可能重写标题，但不该忘记带上状态。
        section.setResult(result);
        if (!enabled) {
            // 未启用时清空消息块：页面要看标题与状态，通知不该发内容。
            section.setBlocks(new ArrayList<MessageBlock>());
        }
        return section;
    }

    /**
     * 将当前任务标题和消息块组装为通知结果，子类可覆盖标题。
     */
    public NotificationSection buildNotificationSection() {
        return new NotificationSection("签到", messageBlocks, result);
    }

    /**
     * 标记本次运行失败。文案照旧由调用方给，状态在这里显式声明。
     */
    protected void markFailed() {
        result = SiteResult.FAILED;
    }

    /**
     * 标记「签到成功，但有一项动作真的失败了」（如签到拿到瓜子、猹评提交失败）。
     * <p>
     * 与 {@link #markFailed()} 的区别：主流程没坏，说成「签到失败」是错的；
     * 与 {@link #markRestricted()} 的区别：这不是站点明确判定，是我们要人看一眼的异常。
     * 计入异常数，但看板 headline 说「部分未完成」而不是「需要处理」。
     * <p>
     * 已经有 FAILED 就不降级：一轮里既有整站失败又有局部失败时，报最坏的那个。
     */
    protected void markPartial() {
        if (result != SiteResult.FAILED) {
            result = SiteResult.PARTIAL;
        }
    }

    /**
     * 标记本次被站点限制：签到成功，但有一项动作被站点明确挡住（限期禁言等）。
     * <p>
     * 与 {@link #markFailed()} 的区别是「账号还能用，只是某个动作暂停」，
     * 不计入异常数；与 {@link #markSkipped()} 的区别是这不是我们主动放弃的。
     */
    protected void markRestricted() {
        if (result != SiteResult.FAILED && result != SiteResult.PARTIAL) {
            result = SiteResult.RESTRICTED;
        }
    }

    /**
     * 标记本次被主动跳过：额度受限、没有合适目标、按配置关闭。
     * <p>
     * 与失败的区别是不计入异常数、也不该触发连续失败熔断。
     */
    protected void markSkipped() {
        if (result == SiteResult.OK) {
            result = SiteResult.SKIPPED;
        }
    }

    /**
     * 状态文件目录。
     * <p>
     * 委托给 {@link StateStore#defaults()}，路径判断只在那一处实现。
     * 保留这个方法是为了不打断已有调用点（各站点与两个入口都在用）。
     */
    public static Path stateDir() {
        return StateStore.defaults().root();
    }

    /**
     * 账号维度的文件名后缀。多账号在同一容器里共用状态目录，
     * 用账号哈希区分可以避免不同账号的凭证互相覆盖，也不会把账号明文写进文件名。
     * <p>
     * 实现委托给 {@link StateStore#accountKey}，签名保持不变以免打断调用方。
     */
    static String accountKey(String account) {
        return StateStore.accountKey(account);
    }

    static String sha1Hex(String value) {
        return StateStore.sha1Hex(value);
    }

}
