// 共享的小视图片段：站点快照卡片、配置开关列表等，多个页面复用。
//
// 这里不认识任何具体站点：站点状态一律来自 state/status/<site>.json 的
// SiteStatus 契约（cards[].fields[] / cards[].table / problems），
// 所以新增站点不需要改前端一行。

import { card, esc, kv, pill, table } from './util.js';

/** level 词汇表，必须与后端 SiteStatus.Level 一致；未知值降级为 mute 并告警。 */
const LEVEL_KINDS = { OK: 'ok', WARN: 'warn', BAD: 'bad', MUTE: 'mute' };
const warnedLevels = new Set();

/** 后端 level → 药丸样式；未知值只告警一次，避免刷屏。 */
export function levelKind(level) {
    const kind = LEVEL_KINDS[level];
    if (kind) {
        return kind;
    }
    if (level && !warnedLevels.has(level)) {
        warnedLevels.add(level);
        console.warn(`未知的站点状态等级：${level}，已按 mute 显示`);
    }
    return 'mute';
}

/** 把站点上报的问题渲染成一排药丸。 */
export function problemPills(problems) {
    const items = (problems || []).map((text) => pill(text, 'warn'));
    return items.length === 0 ? pill('正常', 'ok') : items.join(' ');
}

/** 一张站点卡片：标题 + 字段 + 可选表格。aside 用于挂快照时间之类的提示。 */
export function statusCard(item) {
    const fields = (item.fields || []).map((field) => [
        esc(field.label),
        field.level
            ? pill(field.value, levelKind(field.level))
            : esc(field.value)
    ]);
    const body = fields.length === 0 ? '<div class="empty">（无字段）</div>' : kv(fields);
    const data = item.table;
    const tableHtml = data && (data.columns || []).length > 0
        ? `<div style="margin-top:12px">${table(
            (data.columns || []).map((label) => ({ label })),
            (data.rows || []).map((row) => row.map((cell) => esc(cell)))
        )}</div>`
        : '';
    return card(item.title, body + tableHtml, { aside: item.aside });
}

/** 一个站点的全部卡片；读不出来时明确说原因，不显示成「正常」。 */
/**
 * 一个站点的全部卡片。
 * <p>
 * 快照时间要显式标出来：站点是「上次运行那一刻」的状态，
 * 配置改了但没跑过时，快照仍会显示旧结论。不标时间的话，
 * 用户看到「今日未执行」会以为今天真没跑，而实际只是快照停在几小时前。
 * <p>
 * 时间只挂在第一张卡片上：每张都标一遍反而变成噪音。
 */
export function siteCards(site) {
    if (!site.available) {
        return card(site.title || site.site,
            `<div class="empty">${esc(site.reason || '状态快照读取失败')}</div>
             <div class="sub">下一次运行后会重新生成。若持续出现，检查该站点的运行日志。</div>`,
            { aside: pill('不可读', 'warn') });
    }
    const list = site.cards || [];
    if (list.length === 0) {
        return card(site.title || site.site,
            '<div class="empty">这个站点还没有上报任何状态</div>',
            { aside: snapshotAside(site) });
    }
    const aside = snapshotAside(site);
    return list.map((item, index) => statusCard(index === 0 ? { ...item, aside } : item)).join('');
}

/** 快照时间提示；超过 12 小时标成「可能已过期」。 */
function snapshotAside(site) {
    if (!site.updatedAt) {
        return '';
    }
    const at = String(site.updatedAt);
    const text = `快照 ${esc(at)}`;
    return isStale(at)
        ? pill(text + '（可能已过期）', 'warn')
        : `<span class="sub">${text}</span>`;
}

/** 快照是否太旧。解析失败时按「不过期」处理，避免误报。 */
function isStale(text) {
    const parsed = Date.parse(String(text).replace(' ', 'T') + '+08:00');
    if (Number.isNaN(parsed)) {
        return false;
    }
    return Date.now() - parsed > 12 * 60 * 60 * 1000;
}

/** 一个站点的摘要行，供概览与列表页使用。 */
export function siteSummary(site) {
    if (!site.available) {
        return pill('不可读', 'warn');
    }
    return pill(site.headline || site.title || site.site, levelKind(site.level));
}

/** 开关列表：值只有开/关/默认，不含任何配置值。 */
export function switchTable(switches) {
    const rows = (switches || []).map((item) => {
        const on = String(item.value).includes('开');
        return [esc(item.key), pill(item.value, on ? 'ok' : 'mute')];
    });
    return table([{ label: '开关' }, { label: '状态' }], rows);
}

/** 配置组：只显示「配了几项/共几项」。 */
export function configTable(groups) {
    const rows = (groups || []).map((group) => {
        const full = group.present >= group.total;
        const kind = full ? 'ok' : group.present === 0 ? 'mute' : 'warn';
        return [
            esc(group.name),
            { num: true, html: `${group.present}/${group.total}` },
            pill(full ? '已配置' : group.present === 0 ? '未配置' : '缺项', kind)
        ];
    });
    return table([
        { label: '配置项' },
        { label: '已填', num: true },
        { label: '状态' }
    ], rows);
}
