package org.jayjay.autosignin.util;

import cn.hutool.core.util.StrUtil;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 站点任务共用的字符串与 URL 小工具。
 * <p>
 * 这几个函数此前在每个站点里各写一份，实现还不完全一样：
 * {@code safeMessage} 是逐字相同的三份副本，{@code encode} 一份处理 null 一份不处理，
 * {@code trimTrailingSlash} 一个只去一个斜杠、一个去全部。收敛到一处之后，
 * 同样的输入在各站点得到同样的结果。
 */
public final class TextUtil {

    /** 错误信息展示上限。太长会把通知撑爆，也会在日志里刷屏。 */
    private static final int MESSAGE_LIMIT = 160;

    private TextUtil() {
    }

    /**
     * 把异常信息压成一行可展示文本：去掉换行、限制长度、空值给占位。
     * <p>
     * 通知与日志里都直接用这个结果，所以必须保证不含换行——
     * 换行会破坏「一行一个账号」的排版。
     */
    public static String safeMessage(String message) {
        String value = StrUtil.blankToDefault(message, "未知错误").replaceAll("[\\r\\n]+", " ");
        return value.length() > MESSAGE_LIMIT ? value.substring(0, MESSAGE_LIMIT) + "..." : value;
    }

    /**
     * URL 查询参数编码。null 按空串处理，编码失败时返回原值——编码失败极罕见，
     * 与其抛异常打断整轮运行，不如让请求带着未编码的值发出去，由服务端拒绝。
     */
    public static String encode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return value == null ? "" : value;
        }
    }

    /**
     * 去掉末尾所有斜杠，用来把 baseUrl 与路径拼起来时不出现双斜杠。
     * <p>
     * 空值返回空串，调用方据此判断「没配」；不会像某些旧实现那样回落到默认站点。
     */
    public static String trimTrailingSlash(String url) {
        if (url == null) {
            return "";
        }
        String trimmed = url.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
