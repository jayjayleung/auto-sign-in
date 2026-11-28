package org.jayjay.autosignin.util;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 业务时区与时间格式。
 * <p>
 * 容器与 GitHub Actions 的 TZ 各不相同，「今天是哪天」必须显式指定时区，
 * 不能依赖进程默认值。这个常量此前在 11 个类里各定义一次：
 * 只要有一处写成别的时区，跨零点判断、连签天数、每日任务去重就会互相对不上，
 * 而这种错位往往只在某一天的某个时刻暴露，很难复现。集中到一处就不会有这个问题。
 */
public final class Clock {

    /** 业务时区：所有「今天」「当日」都以它为准。 */
    public static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    /**
     * 展示用时间格式。
     * <p>
     * 都带 {@code withZone(SHANGHAI)}：调用方常直接格式化 {@link java.time.Instant}，
     * 而 Instant 没有年月日字段，不带时区会抛 {@code Unsupported field: YearOfEra}。
     */
    public static final DateTimeFormatter TIME_TEXT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(SHANGHAI);

    /** 分钟级展示格式（「没跑」提醒用）。 */
    public static final DateTimeFormatter MINUTE_TEXT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(SHANGHAI);

    /** 运行记录文件名：冒号在部分文件系统上非法，用连字符代替。 */
    public static final DateTimeFormatter FILE_NAME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss").withZone(SHANGHAI);

    private Clock() {
    }
}
