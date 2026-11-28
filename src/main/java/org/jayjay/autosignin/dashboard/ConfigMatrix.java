package org.jayjay.autosignin.dashboard;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import org.jayjay.autosignin.config.OptionSpec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 配置矩阵：把各实例的 env 文件解析成「哪些项配了、开关是开还是关」。
 * <p>
 * 硬约束：任何配置值都不进入返回值。{@code .env} 里是账号密码、
 * 会话令牌等价于 Cookie，看板只回答「配没配」这个问题。
 * <p>
 * 配置键与默认值由站点自己声明的 {@link OptionSpec} 提供，这里只做聚合与计数。
 * 以前这里有一份手抄的键名表与默认值表，注释写着「必须和任务里的判断一致」——
 * 那是靠人工同步的语义副本，现在没有了。
 */
final class ConfigMatrix {

    private final Path configDir;
    private final List<OptionSpec> specs;

    ConfigMatrix(Path configDir) {
        this(configDir, Collections.<OptionSpec>emptyList());
    }

    /** 由调用方传入站点声明的配置项；为空时配置页只有「未配置」的实例列。 */
    ConfigMatrix(Path configDir, List<OptionSpec> specs) {
        this.configDir = configDir;
        this.specs = specs == null ? Collections.<OptionSpec>emptyList() : specs;
    }

    /** 单个实例的配置概况。 */
    JSONObject of(String instance) {
        JSONObject json = new JSONObject();
        Path envFile = envFile(instance);
        Map<String, String> values = envFile == null
                ? Collections.<String, String>emptyMap() : parseEnv(envFile);
        json.set("found", envFile != null && Files.isRegularFile(envFile));

        JSONArray groups = new JSONArray();
        JSONArray switches = new JSONArray();
        for (Map.Entry<String, List<OptionSpec>> entry : byGroup().entrySet()) {
            int present = 0;
            for (OptionSpec spec : entry.getValue()) {
                if (StrUtil.isNotBlank(values.get(spec.key()))) {
                    present++;
                }
            }
            groups.add(new JSONObject().set("name", entry.getKey())
                    .set("present", present).set("total", entry.getValue().size()));
        }
        for (OptionSpec spec : specs) {
            if (spec.isSwitch()) {
                switches.add(new JSONObject().set("key", spec.key())
                        .set("value", spec.switchText(values.get(spec.key()))));
            }
        }
        json.set("groups", groups);
        json.set("switches", switches);
        return json;
    }

    /**
     * 多实例并排对比：页面「配置」页只需要这一份数据就能看出哪台缺了哪项。
     * 每行是一个配置组或开关，每列是一个实例。
     */
    JSONObject compare(List<String> instances) {
        JSONObject json = new JSONObject();
        List<String> names = instances == null ? new ArrayList<String>() : instances;
        JSONArray columns = new JSONArray();
        Map<String, JSONObject> byInstance = new LinkedHashMap<String, JSONObject>();
        for (String instance : names) {
            JSONObject config = of(instance);
            byInstance.put(instance, config);
            columns.add(new JSONObject().set("name", instance).set("found", config.getBool("found")));
        }
        json.set("instances", columns);

        JSONArray groupRows = new JSONArray();
        for (Map.Entry<String, List<OptionSpec>> entry : byGroup().entrySet()) {
            JSONObject row = new JSONObject().set("name", entry.getKey());
            JSONArray cells = new JSONArray();
            for (String instance : names) {
                JSONObject match = findByName(byInstance.get(instance).getJSONArray("groups"), entry.getKey());
                cells.add(new JSONObject()
                        .set("present", match == null ? 0 : match.getInt("present", 0))
                        .set("total", entry.getValue().size()));
            }
            row.set("cells", cells);
            groupRows.add(row);
        }
        json.set("groups", groupRows);

        JSONArray switchRows = new JSONArray();
        for (OptionSpec spec : specs) {
            if (!spec.isSwitch()) {
                continue;
            }
            JSONObject row = new JSONObject().set("key", spec.key());
            JSONArray cells = new JSONArray();
            for (String instance : names) {
                JSONObject match = findByKey(byInstance.get(instance).getJSONArray("switches"), spec.key());
                cells.add(new JSONObject().set("value", match == null ? "" : match.getStr("value")));
            }
            row.set("cells", cells);
            switchRows.add(row);
        }
        json.set("switches", switchRows);
        return json;
    }

    /** 按声明顺序分组，保持页面顺序稳定。 */
    private Map<String, List<OptionSpec>> byGroup() {
        Map<String, List<OptionSpec>> groups = new LinkedHashMap<String, List<OptionSpec>>();
        for (OptionSpec spec : specs) {
            String group = StrUtil.blankToDefault(spec.group(), "其他");
            List<OptionSpec> items = groups.get(group);
            if (items == null) {
                items = new ArrayList<OptionSpec>();
                groups.put(group, items);
            }
            items.add(spec);
        }
        return groups;
    }

    private Path envFile(String instance) {
        if (configDir == null) {
            return null;
        }
        // 主实例用 .env，其余实例用 .env.<后缀>，和工作区的挂载一一对应。
        // 这是目录命名约定，程序无法从文件内容推导，是看板里唯一保留的部署知识。
        if ("auto-sign-in".equals(instance)) {
            return configDir.resolve(".env");
        }
        return configDir.resolve(".env." + instance.replace("auto-sign-in-", ""));
    }

    private static JSONObject findByName(JSONArray array, String name) {
        if (array == null) {
            return null;
        }
        for (int index = 0; index < array.size(); index++) {
            JSONObject item = array.getJSONObject(index);
            if (name.equals(item.getStr("name"))) {
                return item;
            }
        }
        return null;
    }

    private static JSONObject findByKey(JSONArray array, String key) {
        if (array == null) {
            return null;
        }
        for (int index = 0; index < array.size(); index++) {
            JSONObject item = array.getJSONObject(index);
            if (key.equals(item.getStr("key"))) {
                return item;
            }
        }
        return null;
    }

    /**
     * 只解析 KEY=VALUE，跳过注释和空行，剥掉成对引号。
     * 只需要判断是否为空，所以不做变量展开。
     */
    static Map<String, String> parseEnv(Path file) {
        Map<String, String> values = new LinkedHashMap<String, String>();
        for (String line : StateFiles.lines(file)) {
            String text = line.trim();
            if (text.isEmpty() || text.startsWith("#") || !text.contains("=")) {
                continue;
            }
            if (text.startsWith("export ")) {
                text = text.substring("export ".length()).trim();
            }
            int index = text.indexOf('=');
            String key = text.substring(0, index).trim();
            String value = text.substring(index + 1).trim();
            if (value.length() >= 2 && ((value.startsWith("'") && value.endsWith("'"))
                    || (value.startsWith("\"") && value.endsWith("\"")))) {
                value = value.substring(1, value.length() - 1);
            }
            values.put(key, value);
        }
        return values;
    }
}
