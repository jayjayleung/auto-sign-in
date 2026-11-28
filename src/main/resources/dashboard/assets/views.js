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

/** 一张站点卡片：标题 + 字段 + 可选表格。 */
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
    return card(item.title, body + tableHtml);
}

/** 一个站点的全部卡片；读不出来时明确说原因，不显示成「正常」。 */
export function siteCards(site) {
    if (!site.available) {
        return card(site.title || site.site,
            `<div class="empty">${esc(site.reason || '状态快照读取失败')}</div>
             <div class="sub">下一次运行后会重新生成。若持续出现，检查该站点的运行日志。</div>`,
            { aside: pill('不可读', 'warn') });
    }
    const cards = (site.cards || []).map(statusCard).join('');
    return cards || card(site.title || site.site, '<div class="empty">这个站点还没有上报任何状态</div>');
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
