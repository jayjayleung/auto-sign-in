// 概览页：整体健康度、各实例状态、需要处理的问题。
//
// 不认识任何具体站点：所有站点信息都来自各实例的快照汇总。

import { api } from './api.js';
import { card, duration, esc, pageHeader, pill, table } from './util.js';
import { link } from './router.js';
import { levelKind, levelText, problemPills, runStatePill, siteSummary } from './views.js';

export async function renderOverview(container) {
    const data = await api.overview();
    const totals = data.totals || {};
    const instances = data.instances || [];

    const exceptionPill = totals.withTodayRecord === 0
        ? pill('暂无今日记录', 'mute')
        : totals.exceptions > 0
            ? pill(`${totals.exceptions} 个异常`, 'bad')
            : pill('无异常', 'ok');

    // 所有实例上报的问题去重后摊平，首屏就能看到「哪里需要动手」。
    const problems = [];
    instances.forEach((item) => {
        (item.problems || []).forEach((text) => {
            if (!problems.includes(text)) {
                problems.push(text);
            }
        });
    });
    const problemCard = card('需要处理',
        problems.length === 0
            ? `<div class="stat">无</div><div class="sub">${pill('所有实例正常', 'ok')}</div>`
            : problems.map((text) => pill(text, 'warn')).join(' '));

    const statCards = `<div class="grid cols-3">
        ${card('今日运行', `<div class="stat">${totals.withTodayRecord || 0} / ${totals.instances || 0}</div>
            <div class="sub">${exceptionPill}${runExtras(instances)}</div>`)}
        ${card('健康度', `<div class="stat">${(totals.bad || 0) > 0 ? '需处理' : (totals.warn || 0) > 0 ? '有提示' : '正常'}</div>
            <div class="sub">${(totals.bad || 0) > 0
                ? pill(`${totals.bad} 个实例有问题`, 'bad')
                : (totals.warn || 0) > 0
                    ? pill(`${totals.warn} 个实例有提示`, 'warn')
                    : pill('全部正常', 'ok')}</div>`)}
        ${problemCard}
    </div>`;

    const rows = instances.map((item) => {
        const lastRun = item.lastRun || {};
        const sites = item.sites || [];
        return [
            link(`/instances/${encodeURIComponent(item.name)}`, esc(item.name)),
            runStatePill(item.runState),
            item.enabled === false
                ? pill('已关闭', 'mute')
                : pill(levelText(item.level), levelKind(item.level)),
            sites.map((site) => siteSummary(site)).join(' ') || '—',
            lastRun.hasRecord
                ? `${esc(lastRun.finishedAt)}<div class="sub">耗时 ${duration(lastRun.durationSeconds)}</div>`
                : pill('等待下一次运行', 'mute'),
            { num: true, html: lastRun.exceptionCount > 0 ? pill(`${lastRun.exceptionCount}`, 'bad') : esc(lastRun.exceptionCount || 0) },
            siteProblems(sites)
        ];
    });

    container.innerHTML = pageHeader('概览', `上海时间 ${esc(data.today)} · 刷新于 ${esc(data.generatedAt)}`)
        + statCards
        + `<div class="section-title">实例</div>`
        + card('', table([
            { label: '实例' },
            { label: '今日' },
            { label: '健康度' },
            { label: '各站点' },
            { label: '最近运行' },
            { label: '异常', num: true },
            { label: '问题' }
        ], rows));
}

/** 每个站点上报的问题，没有就显示正常。 */
function siteProblems(sites) {
    const problems = [];
    sites.forEach((site) => {
        (site.problems || []).forEach((text) => problems.push(text));
    });
    return problemPills(problems);
}

/**
 * 「今日运行」卡片的补充说明：正在跑、还没到点、真漏了要分开说。
 * 以前这三者都显示成「今日未跑」，于是每天凌晨到跑完都在误报。
 */
function runExtras(instances) {
    const running = instances.filter((item) => item.runState === 'running').length;
    const notDue = instances.filter((item) => item.runState === 'notDue').length;
    const missed = instances.filter((item) => item.runState === 'missed').length;
    const interrupted = instances.filter((item) => item.runState === 'interrupted').length;
    return (running > 0 ? ` ${pill(`${running} 个正在运行`, 'mute')}` : '')
        + (notDue > 0 ? ` ${pill(`${notDue} 个未到点`, 'mute')}` : '')
        + (missed > 0 ? ` ${pill(`${missed} 个今日未跑`, 'warn')}` : '')
        + (interrupted > 0 ? ` ${pill(`${interrupted} 个上次未正常结束`, 'warn')}` : '');
}
