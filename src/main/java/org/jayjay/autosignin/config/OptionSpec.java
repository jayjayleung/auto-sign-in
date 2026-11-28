package org.jayjay.autosignin.config;

import cn.hutool.core.util.StrUtil;

/**
 * 一个配置项的元数据声明。
 * <p>
 * 站点自己声明「我用哪些键、属于哪一组、是不是秘密、默认开还是关」，
 * 看板的配置矩阵只做聚合与计数，不再维护一份手抄的键名与默认值副本。
 * <p>
 * 硬约束：{@link #secret()} 为真的项只允许判断「配没配」，任何情况下都不回显值。
 */
public final class OptionSpec {

    private final String key;
    private final String group;
    private final String label;
    private final boolean secret;
    private final boolean switchSpec;
    private final Boolean switchDefault;

    private OptionSpec(Builder builder) {
        this.key = StrUtil.trimToEmpty(builder.key);
        this.group = StrUtil.nullToEmpty(builder.group);
        this.label = StrUtil.isBlank(builder.label) ? this.key : builder.label;
        this.secret = builder.secret;
        this.switchSpec = builder.switchSpec;
        this.switchDefault = builder.switchDefault;
    }

    /** 普通配置项：只关心配没配。 */
    public static OptionSpec of(String key, String group) {
        return builder(key, group).build();
    }

    /** 秘密配置项：值等价于密码或 Cookie，只能判断是否已填写。 */
    public static OptionSpec secret(String key, String group, String label) {
        return builder(key, group).label(label).secret(true).build();
    }

    /** 开关项：{@code defaultValue} 是留空时的实际行为，必须与代码里的判断一致。 */
    public static OptionSpec switchSpec(String key, String group, boolean defaultValue) {
        return builder(key, group).switchSpec(true).switchDefault(defaultValue).build();
    }

    public static Builder builder(String key, String group) {
        return new Builder(key, group);
    }

    public String key() {
        return key;
    }

    /** 配置分组，如站点名 / 「文案接口」/「通知」。 */
    public String group() {
        return group;
    }

    /** 展示用名称，缺省同 {@link #key()}。 */
    public String label() {
        return label;
    }

    public boolean secret() {
        return secret;
    }

    /** 是否是「开/关」型配置，页面单独用开关样式展示。 */
    public boolean isSwitch() {
        return switchSpec;
    }

    /** 开关留空时的实际行为；非开关项为 null。 */
    public Boolean switchDefault() {
        return switchDefault;
    }

    /**
     * 开关的实际状态文本：「开」「关」或「默认(开)」。
     * <p>
     * 空值不能显示成「关」——那会把「默认开启」误报成关闭，用户据此排查会走错方向。
     */
    public String switchText(String raw) {
        String value = StrUtil.trimToEmpty(raw);
        if (value.isEmpty()) {
            return "默认(" + (Boolean.TRUE.equals(switchDefault) ? "开" : "关") + ")";
        }
        boolean on = !"false".equalsIgnoreCase(value) && !"0".equals(value);
        return on ? "开" : "关";
    }

    public static final class Builder {
        private final String key;
        private final String group;
        private String label = "";
        private boolean secret;
        private boolean switchSpec;
        private Boolean switchDefault;

        private Builder(String key, String group) {
            this.key = key;
            this.group = group;
        }

        public Builder label(String value) {
            this.label = value;
            return this;
        }

        public Builder secret(boolean value) {
            this.secret = value;
            return this;
        }

        public Builder switchSpec(boolean value) {
            this.switchSpec = value;
            return this;
        }

        public Builder switchDefault(Boolean value) {
            this.switchDefault = value;
            return this;
        }

        public OptionSpec build() {
            return new OptionSpec(this);
        }
    }
}
