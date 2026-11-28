package org.jayjay.autosignin.config;

import cn.hutool.core.util.StrUtil;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 配置读取的唯一入口，把 {@code System.getenv()} 收在一处。
 * <p>
 * 好处有三点：
 * <ul>
 *   <li>单元测试可以直接传 Map，不必改环境变量或反射。</li>
 *   <li>「留空取默认」「非法值回落默认」这类语义只实现一次，
 *       各站点不必各写一套 {@code flag()}。</li>
 *   <li>为看板的配置矩阵提供同一套判断，避免它手抄一份默认值表。</li>
 * </ul>
 */
public final class Options {

    private final Map<String, String> values;

    private Options(Map<String, String> values) {
        this.values = values == null ? new LinkedHashMap<String, String>() : values;
    }

    /** 生产入口：读进程环境变量。全项目只有这里出现 {@code System.getenv}。 */
    public static Options fromEnvironment() {
        return new Options(System.getenv());
    }

    /** 测试与注入入口。传入的 Map 不会被复制，调用方保持只读即可。 */
    public static Options of(Map<String, String> values) {
        return new Options(values);
    }

    /** 空配置，所有键都视为未设置。 */
    public static Options empty() {
        return new Options(Collections.<String, String>emptyMap());
    }

    /**
     * 原始值，已 trim；未设置返回空串。
     * <p>
     * 这里做 trim 是有意的：容器里 {@code KEY=} 与 {@code KEY="  "} 都是「没配」，
     * 让所有调用方看到同一个结论。
     */
    public String text(String key, String fallback) {
        String value = StrUtil.trimToEmpty(values.get(key));
        return value.isEmpty() ? fallback : value;
    }

    /** 未设置或全是空白即视为「没配」。 */
    public boolean has(String key) {
        return StrUtil.isNotBlank(values.get(key));
    }

    /**
     * 开关语义，与现有任务里的判断保持一致：只有显式写 false 或 0 才算关。
     * <p>
     * 留空返回 {@code defaultValue}，这样「默认开启」和「默认关闭」的键共用一份实现。
     */
    public boolean flag(String key, boolean defaultValue) {
        String value = StrUtil.trimToEmpty(values.get(key));
        if (value.isEmpty()) {
            return defaultValue;
        }
        return !"false".equalsIgnoreCase(value) && !"0".equals(value);
    }

    /**
     * 严格开关：只接受 true/false/1/0，其它值返回 {@code null}。
     * <p>
     * 与 {@link #flag} 的区别是「拒绝猜测」——需要给用户提示配置写错时用这个，
     * 不需要提示的内部开关用 {@link #flag}。
     */
    public Boolean strictFlag(String key) {
        String value = StrUtil.trimToEmpty(values.get(key));
        if (value.isEmpty()) {
            return null;
        }
        if ("true".equalsIgnoreCase(value) || "1".equals(value)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(value) || "0".equals(value)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /** 整数，非法或未设置返回 {@code fallback}。 */
    public int integer(String key, int fallback) {
        String value = StrUtil.trimToEmpty(values.get(key));
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** 浮点，非法或未设置返回 {@code fallback}。 */
    public double decimal(String key, double fallback) {
        String value = StrUtil.trimToEmpty(values.get(key));
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** 以逗号分隔的列表，自动去空白与空项。 */
    public java.util.List<String> list(String key) {
        java.util.List<String> items = new java.util.ArrayList<String>();
        String value = StrUtil.trimToEmpty(values.get(key));
        if (value.isEmpty()) {
            return items;
        }
        for (String part : value.split(",")) {
            String item = part.trim();
            if (!item.isEmpty()) {
                items.add(item);
            }
        }
        return items;
    }

    /** 底层视图，只读；少数需要遍历全部键的场景（如配置矩阵）才用。 */
    public Map<String, String> asMap() {
        return Collections.unmodifiableMap(values);
    }
}
