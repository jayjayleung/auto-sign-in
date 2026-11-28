package org.jayjay.autosignin.entity;

/**
 * 站点本次运行的结果状态。
 * <p>
 * 引入这个枚举是为了让「统计异常数」不再依赖中文文案。此前
 * {@code RunHistory.exceptionCount} 和 {@code NotificationSender.buildTitle} 都靠
 * {@code text.contains("失败")} 判断，改一个字的措辞就会改变统计结果——
 * 例如「未能确认今日是否已发帖」不计入异常，而「签到帖发布失败」计入，
 * 这种差异没人能长期记住。
 * <p>
 * 文案可以随便改，判定只看这里。
 */
public enum SiteResult {

    /** 正常完成。含「今日已签到」这类无需动作的成功。 */
    OK,

    /** 确实失败了，需要人看一眼。计入异常数。 */
    FAILED,

    /**
     * 主动没做：额度受限、没有合适目标、按配置关闭。
     * <p>
     * 既不算成功也不算失败——不计入异常数，也不该触发连续失败熔断。
     */
    SKIPPED
}
