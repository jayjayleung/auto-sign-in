package org.jayjay.autosignin.site;

import cn.hutool.core.util.StrUtil;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 站点注册表：按标识查找模块，供入口与配置矩阵使用。
 * <p>
 * 看板不经过这里——它只读快照文件。这样「新增站点」在程序里只需改
 * {@link SiteModules#all()} 一处。
 */
public final class Sites {

    private final Map<String, SiteModule> byId;

    private Sites(List<SiteModule> modules) {
        Map<String, SiteModule> map = new LinkedHashMap<String, SiteModule>();
        for (SiteModule module : modules) {
            String id = StrUtil.trimToEmpty(module.id());
            if (!id.isEmpty()) {
                map.put(id, module);
            }
        }
        this.byId = Collections.unmodifiableMap(map);
    }

    /** 生产入口：用 {@link SiteModules#all()} 构建。 */
    public static Sites defaults() {
        return new Sites(SiteModules.all());
    }

    /** 测试入口：传自定义模块。 */
    public static Sites of(List<SiteModule> modules) {
        return new Sites(modules);
    }

    public List<SiteModule> all() {
        return new java.util.ArrayList<SiteModule>(byId.values());
    }

    /** 按标识取模块；不存在返回 null。 */
    public SiteModule byId(String id) {
        return id == null ? null : byId.get(id.trim());
    }

    /** 全部站点标识，顺序即执行顺序。 */
    public List<String> ids() {
        return new java.util.ArrayList<String>(byId.keySet());
    }

    public int size() {
        return byId.size();
    }
}
