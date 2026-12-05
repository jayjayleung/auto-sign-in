# 观猹自动化的日常运维

## 每天看什么

```bash
docker logs --tail 60 auto-sign-in | grep 观猹
```

四行足够判断状态：

| 日志 | 含义 |
|---|---|
| `用 refresh_token 换了新令牌，不重新登录` | 会话层正常（正常情况下 30 天才登录一次） |
| `浏览器通道自检：通过（昵称）` | 浏览器层正常 |
| `猹评计划：约 xxx 字/x 段/...` | 当天要发，形状已定 |
| `今日猹评跳过（节奏模型休息日：本周静默周，只排了 N 个活跃日）` | 静默日，正常现象（约三成日子），推送里同时给出「下次猹评」日期 |

推送里的 `今日猹评：` 只有这几种收尾含义不同，别看串：

| 推送文案 | 含义 |
|---|---|
| `已发布 X（约 N 字/...）` | 当天真的发出去了 |
| `今天不写（…，非故障）` | 节奏模型的空档，后面一行给出下次日期 |
| `今天没有推荐产品` | 任务中心当天没给推荐位，不是已经评过 |
| `推荐产品都已评过` | 推荐位确实评过了，**这才是「都评过」** |
| `今日猹评：已自动停写` | **我们自己的**熔断：回查发现猹评被删，满 7 天自动恢复，同时给出恢复日期 |
| `今日猹评：已被监猹委禁言至 yyyy-MM-dd HH:mm` | **站点给的**限期禁言，到期自动解除，不用管 |
| `今日猹评：已被监猹委禁言（站点未给解封时间…）` | 站点处罚但没写期限，停 24 小时后自动重试 |
| `今日猹评：已按禁言处理（处罚记录读取失败…）` | 状态文件坏了，需要人工看一眼 |
| `本周帖子：今天不写（…非故障）` | 帖子的周节奏空档，不是故障 |
| `本周帖子：已跳过 / 原因：今日推荐产品最近已经发过帖` | 同一产品在冷却期内不重复发，正常跳过 |

出现下面任一行才需要处理：

- `会话已失效，需要重新登录` —— refresh 到期或失效，程序自己会重登；连着几天出现说明密码变了
- `浏览器通道不可用，回退 HTTP` —— Chrome 起不来，签到不受影响，但指纹会退化。若连续多天出现，看下一行是不是又打了「已下载浏览器」：说明它在重新下载，见下方「浏览器每天重下」
- `任务失败：...需要完成验证码` —— 触发 449，停一天再看
- `今日猹评：已自动停写` —— 连续两条猹评消失，**先去人工看账号**。停写期从第一次达到阈值那天起算，满 7 天自动恢复，推送里会写「恢复时间」。确认账号没问题时想立刻恢复，删台账即可。
- `今日猹评：已按禁言处理（处罚记录读取失败…）` —— `watcha-restriction.json` 坏了。程序不会覆盖坏文件，确认账号没问题后删掉它即可。

## 站点禁言和本地熔断不是一回事

两种「不发猹评」长得像，处理方式完全相反，别混：

| | 已自动停写 | 已被监猹委禁言 |
|---|---|---|
| 谁判定的 | 我们自己回查推断，可能误判 | 站点直接返回，带解封时间 |
| 存在哪 | `watcha-review-ledger.json` 的 `strikes` / `paused_since` | `watcha-restriction.json` |
| 怎么恢复 | 满 7 天自动清零，或人工删台账 | 到期自动失效，什么都不用做 |
| 期间做什么 | 不发猹评 | 不发猹评/回评/帖子，**签到和领奖照常** |
| 看板级别 | 红（需要处理） | 黄（有提示） |

禁言期内的判断排在台账熔断之前：站点已经说停手了，就不再去挑产品、调 AI、等随机延迟——
反复撞门只会加重处罚，而且白花 AI 调用。

## 出问题怎么停

```bash
# 只停猹评，其它照常
sed -i 's/^WATCHA_PUBLISH_REVIEW=.*/WATCHA_PUBLISH_REVIEW=false/' .env && docker compose up -d
```

## 怎么恢复停写

停写期满 7 天会自己恢复，不用管。想提前恢复：确认账号没问题后，清空台账即可（下一次运行重建）：

```bash
rm -f state/auto-sign-in/watcha-review-ledger.json
```

台账里的 `paused_since` 记着停写从哪天开始，`strikes` 是累计的消失条数。到期时两者一起清零，下一次再触发会重新计时。

## 状态文件在哪

| 路径 | 内容 |
|---|---|
| `state/auto-sign-in/watcha-session.json` | access/refresh 令牌（等价于 cookie，别外传） |
| `state/auto-sign-in/watcha-review-ledger.json` | 发过的猹评、累计违规次数、停写开始日（熔断依据） |
| `state/auto-sign-in/watcha-restriction.json` | 站点给的限期禁言：解封时间与站点原文（到期自动失效） |
| `state/auto-sign-in/watcha-browser/` | 浏览器资料目录（cookie、localStorage） |
| `state/auto-sign-in/trials/` | 试用截图（上传成功后即删） |
| `state/auto-sign-in/siemens-*` | 西门子那边的状态，和观猹无关 |

## 参数在哪调

`s .env` 里只有两个开关（`WATCHA_PUBLISH_REVIEW`、`WATCHA_BROWSER`），其余都有实测默认值，需要时再加：

| 键 | 默认 | 作用 |
|---|---|---|
| `WATCHA_REVIEW_PERSONA` | medium | 账号风格：short / medium / long |
| `WATCHA_REVIEW_QUIET_WEEK_RATE` | 0.3 | 整周几乎不写的概率，决定空档频率 |
| `WATCHA_REVIEW_OFF_QUEST_RATE` | 0.15 | 写普通产品而不是推荐位的概率 |
| `WATCHA_REVIEW_DELAY_MINUTES` | 25 | 提交前随机等待上限 |
| `WATCHA_POST_QUIET_WEEK_RATE` | 0.4 | 整周不排帖子的概率（其余周排 2-3 篇） |
| `WATCHA_POST_REPEAT_DAYS` | 7 | 同一产品多少天内不再发第二篇帖子 |
| `WATCHA_POST_FORCE` | false | 忽略帖子节奏强制发一篇（调试用） |
| `WATCHA_REVIEW_DRY_RUN` | false | 只出草稿不提交 |
| `WATCHA_REVIEW_SHOT` | true | 配图用试用截图（直传站内） |
| `WATCHA_REVIEW_FORCE` | false | 忽略节奏强制发一条（调试用） |

## 已知边界

- 读请求仍走纯 HTTP，TLS 指纹和浏览器不一致（写入已经走 Chrome）
- 登录被 449 拦时不会自动过验证码，当天就放弃，第二天恢复
- 一条猹评从采集到提交大约 1-2 分钟（含 7 秒页面采集 + 文案生成）

## 浏览器每天重下（已修）

症状是每天日志都有 `已下载浏览器：RevisionInfo{...}` 紧跟 `浏览器启动失败，回退 HTTP`，176MB 下完还是起不来。

原因是 jvppeteer 按**进程工作目录**（`user.dir`）找浏览器，而 cron 的默认工作目录是 `/root`：

1. cron 跑在 `/root` → 找 `/root/.local-browser` → 没有 → 触发下载
2. 下载也落在 `/root/.local-browser`，但那是容器的临时层，**重建就丢**
3. 下载耗时 3 分钟以上，观猹的启动超时抢不过它 → 当天回退 HTTP

compose 挂载的 `./state/auto-sign-in/browser:/app/.local-browser` 因此一直没被用上。

修法两层，缺一不可：

- `WatchaBrowserTransport.browserRoot()` 把目录钉在挂载点 `/app/.local-browser`（存在时），不再依赖工作目录；找到 `linux64-*/chrome-linux64/chrome` 就用 `executablePath` 显式传给 jvppeteer
- `entrypoint.sh` 的 cron 命令加 `cd /app`，兜住其它按工作目录取文件的代码

验证过的正常表现：启动耗时从「下载 3 分钟 + 失败」变成 **2 秒内成功**，且日志里不再出现「已下载浏览器」。挂载点上只该有 `linux64-*/` 目录，如果发现有版本目录但没有 `chrome` 可执行文件，那就是下载中断留下的残缺目录，删掉即可（代码会跳过它去找下一个）。
