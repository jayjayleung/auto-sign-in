// 实例列表页与实例详情页。
//
// 不认识任何具体站点：站点状态来自快照的 cards/fields/table，
// 页面只负责把它们摆出来。

import { api } from './api.js';
import { bytes, card, details, duration, esc, kv, logBlock, pageHeader, pill, table } from './util.js';
import { link } from './router.js';
import { configTable, levelKind, levelText, problemPills, runStatePill, siteCards, siteSummary, switchTable } from './views.js';

/** 实例列表：只有摘要，点进去看详情。 */
export async function renderInstances(container) {
    const data = await api.instances();
    const rows = (data.instances || []).map((item) => {
        const lastRun = item.lastRun || {};
        const sites = item.sites || [];
        return [
            link(`/instances/${encodeURIComponent(item.name)}`, esc(item.name)),
            item.available ? pill('可读', 'ok') : pill('不可读', 'warn'),
            runStatePill(item.runState),
            item.enabled === false
                ? pill('已关闭', 'mute')
                : pill(levelText(item.level), levelKind(item.level)),
            sites.map((site) => siteSummary(site)).join(' ') || '—',
            lastRun.hasRecord ? esc(lastRun.finishedAt) : pill('无', 'mute'),
            { num: true, html: lastRun.durationSeconds ? esc(duration(lastRun.durationSeconds)) : '—' },
            { num: true, html: lastRun.exceptionCount > 0 ? pill(`${lastRun.exceptionCount}`, 'bad') : '0' }
        ];
    });
    container.innerHTML = pageHeader('实例', `共 ${data.total || 0} 个`)
        + card('', table([
            { label: '实例' },
            { label: '状态' },
            { label: '今日' },
            { label: '健康度' },
            { label: '各站点' },
            { label: '最近运行' },
            { label: '耗时', num: true },
            { label: '异常', num: true }
        ], rows, '还没有实例'));
}

/** 实例详情：概要 + 各站点快照 + 历史 + 日志 + 配置。 */
export async function renderInstanceDetail(container, params) {
    const name = params.name;
    let data;
    try {
        data = await api.instance(name, { history: 10, logs: 3, tail: 150 });
    } catch (e) {
        container.innerHTML = card('读取失败',
            `<div class="sub">${esc(e.message)}</div><p>${link('/', '返回概览')}</p>`);
        return;
    }
    if (!data.available) {
        container.innerHTML = card(esc(name),
            `<div class="sub">${esc(data.reason || '状态目录不可访问')}</div>
             <p>${link('/instances', '返回实例列表')}</p>`);
        return;
    }

    const lastRun = data.lastRun || {};
    const sites = data.sites || [];

    const overview = card('', kv([
        ['健康度', data.enabled === false
            ? pill('已关闭', 'mute')
            : pill(levelText(data.level), levelKind(data.level))],
        ['今日', runStatePill(data.runState)],
        ['问题', problemPills(data.problems)],
        ['最近运行', lastRun.hasRecord
            ? `${esc(lastRun.finishedAt)} · ${duration(lastRun.durationSeconds)} ${lastRun.exceptionCount > 0 ? pill(`${lastRun.exceptionCount} 异常`, 'bad') : pill('正常', 'ok')}`
            : pill('等下一次运行', 'mute')]
    ]));

    const staleHours = data.staleHours || 26;
    const sitesHtml = sites.length === 0
        ? card('站点状态', `<div class="empty">还没有任何站点快照。跑一次签到后会出现。</div>`)
        : `<div class="grid cols-2">${sites.map((site) => siteCards(site, staleHours)).join('')}</div>`;

    const historyRows = (data.history || []).map((record) => [
        link(`/runs/${encodeURIComponent(record.instance || name)}/${encodeURIComponent(record.file)}`,
            esc(record.finishedAt || record.file)),
        { num: true, html: esc(duration(record.durationSeconds)) },
        { num: true, html: record.exceptionCount > 0 ? pill(`${record.exceptionCount}`, 'bad') : '0' },
        esc((record.sectionTitles || []).join('、') || '—')
    ]);

    const historyCard = card('运行历史',
        table([
            { label: '结束时间' },
            { label: '耗时', num: true },
            { label: '异常', num: true },
            { label: '站点' }
        ], historyRows, '还没有运行记录，跑一次后这里会出现')
        + `<div style="margin-top:12px">${link(`/runs?instance=${encodeURIComponent(name)}`, '查看全部历史 →')}</div>`);

    const logs = data.logs || [];
    const logCard = card('运行日志', logs.length === 0
        ? `<div class="empty">还没有日志文件。下一次定时运行后会出现，容器重建也不会丢。</div>`
        : logs.map((item, index) => details(
            `${item.file} · ${bytes(item.sizeBytes)} · ${item.updatedAt}`,
            `<div style="margin-top:8px">${logBlock(item.tail, '（空）')}</div>`,
            index === 0
        )).join(''));

    const configCard = card('配置与开关', details('配置项（只显示是否已填）',
        `<div style="margin-top:8px">${configTable(data.config && data.config.groups)}</div>`)
        + details('开关',
        `<div style="margin-top:8px">${switchTable(data.config && data.config.switches)}</div>`));

    container.innerHTML = pageHeader(name,
        lastRun.hasRecord ? `最近运行 ${esc(lastRun.finishedAt)}` : '还没有运行记录',
        `${link('/runs?instance=' + encodeURIComponent(name), '历史记录', 'btn')}
         ${link('/instances', '返回列表', 'btn')}`)
        + overview
        + `<div class="section-title">站点状态</div>`
        + sitesHtml
        + `<div class="section-title">记录</div>`
        + `<div class="grid cols-2">${historyCard}</div>`
        + `<div class="section-title">日志</div>`
        + logCard
        + `<div class="section-title">配置</div>`
        + configCard;
}
