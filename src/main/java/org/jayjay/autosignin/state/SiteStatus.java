package org.jayjay.autosignin.state;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 站点健康快照：站点主动声明的公共契约，看板唯一的数据来源。
 * <p>
 * 设计上有三条硬约束，都是为了「看板不认识站点实现」这个目标：
 * <ol>
 *   <li>只有三种原语——字段、表格、问题列表。够表达现有全部卡片，又不会退化成任意 HTML。</li>
 *   <li>阈值判断归站点：{@link Level} 由站点算完给出，看板只负责上色。</li>
 *   <li>不带任何秘密：只允许白名单字段，配置值与会话令牌一律不进快照。</li>
 * </ol>
 * {@code schema} 是版本号，看板遇到不认识的版本会显示「版本不兼容」而不是乱解析成空。
 */
public final class SiteStatus {

    /** 当前快照格式版本。新增字段不改版本；删改已有语义时必须加一。 */
    public static final int SCHEMA = 1;

    /**
     * 严重程度。必须是枚举而不是裸字符串：站点拼错会在编译期被拦住，
     * 反序列化遇到未知值时降级为 {@link #MUTE} 并打日志，不静默。
     */
    public enum Level {
        OK, WARN, BAD, MUTE;

        /** 宽松解析：大小写不敏感；无法识别返回 null，由调用方决定是否告警。 */
        public static Level parse(String text) {
            String value = StrUtil.trimToEmpty(text);
            if (value.isEmpty()) {
                return null;
            }
            for (Level level : values()) {
                if (level.name().equalsIgnoreCase(value)) {
                    return level;
                }
            }
            return null;
        }
    }

    /** 一个键值字段；{@code level} 为 null 表示纯文本，不需要上色。 */
    public static final class Field {
        private final String label;
        private final String value;
        private final Level level;

        public Field(String label, String value, Level level) {
            this.label = StrUtil.nullToEmpty(label);
            this.value = StrUtil.nullToEmpty(value);
            this.level = level;
        }

        public static Field of(String label, String value) {
            return new Field(label, value, null);
        }

        public static Field of(String label, String value, Level level) {
            return new Field(label, value, level);
        }

        public String label() {
            return label;
        }

        public String value() {
            return value;
        }

        public Level level() {
            return level;
        }
    }

    /** 一张多列表格，单元格只放纯文本。 */
    public static final class Table {
        private final List<String> columns;
        private final List<List<String>> rows;

        public Table(List<String> columns, List<List<String>> rows) {
            this.columns = columns == null ? new ArrayList<String>() : new ArrayList<String>(columns);
            this.rows = rows == null ? new ArrayList<List<String>>() : new ArrayList<List<String>>(rows);
        }

        public List<String> columns() {
            return Collections.unmodifiableList(columns);
        }

        public List<List<String>> rows() {
            return Collections.unmodifiableList(rows);
        }
    }

    /** 一张卡片：标题 + 若干字段 + 可选表格。 */
    public static final class Card {
        private final String title;
        private final List<Field> fields;
        private final Table table;

        private Card(String title, List<Field> fields, Table table) {
            this.title = StrUtil.nullToEmpty(title);
            this.fields = fields == null ? new ArrayList<Field>() : new ArrayList<Field>(fields);
            this.table = table;
        }

        public static Card of(String title, List<Field> fields) {
            return new Card(title, fields, null);
        }

        public static Card of(String title, List<Field> fields, Table table) {
            return new Card(title, fields, table);
        }

        public String title() {
            return title;
        }

        public List<Field> fields() {
            return Collections.unmodifiableList(fields);
        }

        public Table table() {
            return table;
        }
    }

    private final String site;
    private final String title;
    private final String updatedAt;
    private final Level level;
    private final String headline;
    private final boolean applied;
    private final List<String> problems;
    private final List<Card> cards;

    private SiteStatus(Builder builder) {
        this.site = StrUtil.trimToEmpty(builder.site);
        this.title = StrUtil.nullToEmpty(builder.title);
        this.updatedAt = StrUtil.nullToEmpty(builder.updatedAt);
        this.level = builder.level == null ? Level.MUTE : builder.level;
        this.headline = StrUtil.nullToEmpty(builder.headline);
        this.applied = builder.applied;
        this.problems = new ArrayList<String>(builder.problems);
        this.cards = new ArrayList<Card>(builder.cards);
    }

    public static Builder builder(String site) {
        return new Builder(site);
    }

    public String site() {
        return site;
    }

    public String title() {
        return title;
    }

    public String updatedAt() {
        return updatedAt;
    }

    public Level level() {
        return level;
    }

    public String headline() {
        return headline;
    }

    /**
     * 这个站点本次是否真的执行了。
     * <p>
     * 与 {@link #level()} 正交：按配置关闭时 level 是 {@link Level#MUTE}（不该算作异常），
     * applied 是 false（不该参与实例级健康度）。两者混在一个枚举里会让
     * 「关了两个站点、其余正常」的实例被拉成灰色「未知」。
     * <p>
     * 缺省为 true：旧快照没有这个字段，说明写它的版本还没有关闭语义，
     * 一律按「参与」处理，与升级前行为一致。
     */
    public boolean applied() {
        return applied;
    }

    public List<String> problems() {
        return Collections.unmodifiableList(problems);
    }

    public List<Card> cards() {
        return Collections.unmodifiableList(cards);
    }

    /** 组装器：字段多，用 builder 比十参数构造器可读。 */
    public static final class Builder {
        private final String site;
        private String title = "";
        private String updatedAt = "";
        private Level level = Level.MUTE;
        private String headline = "";
        private boolean applied = true;
        private final List<String> problems = new ArrayList<String>();
        private final List<Card> cards = new ArrayList<Card>();

        private Builder(String site) {
            this.site = site;
        }

        public Builder title(String value) {
            this.title = value;
            return this;
        }

        public Builder updatedAt(String value) {
            this.updatedAt = value;
            return this;
        }

        public Builder level(Level value) {
            this.level = value;
            return this;
        }

        public Builder headline(String value) {
            this.headline = value;
            return this;
        }

        /**
         * 本次是否真的执行了这个站点。按配置关闭时传 false：
         * level 仍是 MUTE（不算异常），但不参与实例级健康度聚合。
         */
        public Builder applied(boolean value) {
            this.applied = value;
            return this;
        }

        public Builder problem(String value) {
            if (StrUtil.isNotBlank(value)) {
                problems.add(value.trim());
            }
            return this;
        }

        public Builder card(Card value) {
            if (value != null) {
                cards.add(value);
            }
            return this;
        }

        public SiteStatus build() {
            return new SiteStatus(this);
        }
    }

    // ==================== 序列化 ====================

    /** 转成落盘用的 JSON。字段名即契约，改动要同步升 {@link #SCHEMA}。 */
    public JSONObject toJson() {
        JSONObject json = new JSONObject();
        json.set("schema", SCHEMA);
        json.set("site", site);
        json.set("title", title);
        json.set("updatedAt", updatedAt);
        json.set("level", level.name());
        json.set("headline", headline);
        // 只在关闭时输出：旧快照没有这个键，读回缺省即为 true，语义与升级前一致。
        if (!applied) {
            json.set("applied", false);
        }
        json.set("problems", new JSONArray(problems));
        JSONArray cardArray = new JSONArray();
        for (Card card : cards) {
            cardArray.add(cardToJson(card));
        }
        json.set("cards", cardArray);
        return json;
    }

    private static JSONObject cardToJson(Card card) {
        JSONObject json = new JSONObject();
        json.set("title", card.title());
        JSONArray fields = new JSONArray();
        for (Field field : card.fields()) {
            JSONObject item = new JSONObject().set("label", field.label()).set("value", field.value());
            if (field.level() != null) {
                item.set("level", field.level().name());
            }
            fields.add(item);
        }
        json.set("fields", fields);
        Table table = card.table();
        if (table != null) {
            JSONObject tableJson = new JSONObject();
            tableJson.set("columns", new JSONArray(table.columns()));
            JSONArray rows = new JSONArray();
            for (List<String> row : table.rows()) {
                rows.add(new JSONArray(row));
            }
            tableJson.set("rows", rows);
            json.set("table", tableJson);
        }
        return json;
    }

    /**
     * 解析结果：成功时带快照，失败时带原因。
     * <p>
     * 用结果对象而不是抛异常或返回 null，是为了让看板能把「哪个站点、为什么读不出来」
     * 直接显示在页面上，而不是笼统地当空处理。
     */
    public static final class Parsed {
        private final SiteStatus status;
        private final String error;

        private Parsed(SiteStatus status, String error) {
            this.status = status;
            this.error = error;
        }

        static Parsed ok(SiteStatus status) {
            return new Parsed(status, null);
        }

        static Parsed failed(String error) {
            return new Parsed(null, error);
        }

        public boolean ok() {
            return status != null;
        }

        public SiteStatus status() {
            return status;
        }

        public String error() {
            return StrUtil.nullToEmpty(error);
        }
    }

    /**
     * 从 JSON 解析。未知 {@code level} 降级为 {@link Level#MUTE} 并打印告警；
     * 未知 {@code schema} 直接判为不兼容，不尝试猜。
     */
    public static Parsed fromJson(JSONObject json) {
        if (json == null) {
            return Parsed.failed("快照为空");
        }
        int schema = json.getInt("schema", 0);
        if (schema != SCHEMA) {
            return Parsed.failed("快照版本不兼容（文件 " + schema + "，程序 " + SCHEMA + "）");
        }
        String site = StrUtil.trimToEmpty(json.getStr("site"));
        if (site.isEmpty()) {
            return Parsed.failed("快照缺少站点标识");
        }
        Builder builder = builder(site)
                .title(json.getStr("title"))
                .updatedAt(json.getStr("updatedAt"))
                .headline(json.getStr("headline"))
                .applied(json.getBool("applied", true))
                .level(readLevel(json.getStr("level"), site));
        JSONArray problems = json.getJSONArray("problems");
        if (problems != null) {
            for (int index = 0; index < problems.size(); index++) {
                builder.problem(problems.getStr(index));
            }
        }
        JSONArray cards = json.getJSONArray("cards");
        if (cards != null) {
            for (int index = 0; index < cards.size(); index++) {
                JSONObject item = cards.getJSONObject(index);
                if (item != null) {
                    builder.card(readCard(item, site));
                }
            }
        }
        return Parsed.ok(builder.build());
    }

    /** 供测试与排查使用：从文本解析。 */
    public static Parsed parse(String text) {
        if (StrUtil.isBlank(text)) {
            return Parsed.failed("快照内容为空");
        }
        try {
            return fromJson(JSONUtil.parseObj(text));
        } catch (Exception e) {
            return Parsed.failed("快照不是合法 JSON");
        }
    }

    private static Level readLevel(String text, String site) {
        Level level = Level.parse(text);
        if (level != null) {
            return level;
        }
        // 不静默：站点写错枚举值时，页面会退化成灰色，日志必须留下线索。
        System.out.println("[快照] 未知 level：" + text + "（站点 " + site + "），按 MUTE 显示");
        return Level.MUTE;
    }

    private static Card readCard(JSONObject json, String site) {
        List<Field> fields = new ArrayList<Field>();
        JSONArray fieldArray = json.getJSONArray("fields");
        if (fieldArray != null) {
            for (int index = 0; index < fieldArray.size(); index++) {
                JSONObject item = fieldArray.getJSONObject(index);
                if (item == null) {
                    continue;
                }
                String rawLevel = item.getStr("level");
                Level level = StrUtil.isBlank(rawLevel) ? null : readLevel(rawLevel, site);
                fields.add(new Field(item.getStr("label"), item.getStr("value"), level));
            }
        }
        JSONObject tableJson = json.getJSONObject("table");
        Table table = null;
        if (tableJson != null) {
            List<String> columns = new ArrayList<String>();
            JSONArray columnArray = tableJson.getJSONArray("columns");
            if (columnArray != null) {
                for (int index = 0; index < columnArray.size(); index++) {
                    columns.add(StrUtil.nullToEmpty(columnArray.getStr(index)));
                }
            }
            List<List<String>> rows = new ArrayList<List<String>>();
            JSONArray rowArray = tableJson.getJSONArray("rows");
            if (rowArray != null) {
                for (int index = 0; index < rowArray.size(); index++) {
                    JSONArray raw = rowArray.getJSONArray(index);
                    List<String> row = new ArrayList<String>();
                    if (raw != null) {
                        for (int cell = 0; cell < raw.size(); cell++) {
                            row.add(StrUtil.nullToEmpty(raw.getStr(cell)));
                        }
                    }
                    rows.add(row);
                }
            }
            table = new Table(columns, rows);
        }
        return Card.of(json.getStr("title"), fields, table);
    }
}
