#!/bin/bash
set -e

# Compose 会把 env 文件里的 $ 当成变量替换。挂载的原始文件按字面值覆盖，保留 Cookie 中的 $。
# 值可用单引号包裹（.env 里 TIDB_COOKIE 就是这样，避免 Compose 插值告警），这里统一剥掉成对引号。
if [ -f /app/config.env ]; then
  while IFS= read -r line || [ -n "$line" ]; do
    if [[ -z "$line" || "$line" =~ ^[[:space:]]*# ]]; then
      continue
    fi
    line="${line#export }"
    key="${line%%=*}"
    value="${line#*=}"
    if [[ ${#value} -ge 2 && "${value:0:1}" == "'" && "${value: -1}" == "'" ]]; then
      value="${value:1:${#value}-2}"
    elif [[ ${#value} -ge 2 && "${value:0:1}" == '"' && "${value: -1}" == '"' ]]; then
      value="${value:1:${#value}-2}"
    fi
    export "$key=$value"
  done < /app/config.env
fi

# === 1. 将当前所有环境变量导出到文件，供 cron 任务加载 ===
# cron 执行时不会继承容器的环境变量，所以需要先持久化到文件
ENV_FILE=/app/env.sh
echo "#!/bin/bash" > "$ENV_FILE"
env | while IFS='=' read -r key value; do
  printf 'export %s=%q\n' "$key" "$value" >> "$ENV_FILE"
done

# === 2. 注册 cron 定时任务 ===
# 默认北京时间每天 9:11 执行，可通过 CRON_SCHEDULE 环境变量自定义
CRON_SCHEDULE="${CRON_SCHEDULE:-11 9 * * *}"

# 「没跑」检查：每天看一次运行记录，太久没有完成的运行就单独推送提醒；设为 off 关闭。
# 放在签到之后足够久的时间点，运行偶尔变慢或卡住也能被这一次检查覆盖到。
STALE_CHECK_SCHEDULE="${STALE_CHECK_SCHEDULE:-0 20 * * *}"

# 西门子锁定探测：站点锁定不写期限，每天只读访问一次兑换页，攒出「第一次锁定」到「恢复」的间隔。
# 只发一个 GET、用已保存的会话，不登录也不提交任何东西，所以可以放心放在任意时间点。
SIEMENS_LOCK_PROBE_SCHEDULE="${SIEMENS_LOCK_PROBE_SCHEDULE:-0 12 * * *}"


# 运行日志同时写两份：容器主进程 stdout（docker logs 能看）和 state 目录下按天分的文件。
# 容器重建会把 stdout 的历史清空，宿主机上挂载的 state 文件才不会丢，看板也读它。
LOG_DIR=/app/state/logs

# 写入 cron 配置：先加载环境变量，再执行 JAR，日志输出到容器主进程的 stdout；
# 任务结束后打印与启动行同格式的 [$(date)] 行（\$(date) 在 cron 运行时展开）
# cron 不会继承容器的 TZ，这里显式声明，保证结束行的时区与启动行一致
# 注意：/etc/cron.d 下的文件会被 cron 直接读取，不要再 `crontab` 安装一次，
# 否则会生成一份缺少用户名段的用户 crontab，导致 `root` 被当成命令执行失败并多打一条假的结束行
# cron 里的 % 必须写成 \%，否则会被当成换行
{
  echo "SHELL=/bin/bash"
  echo "TZ=${TZ:-Asia/Shanghai}"
  # cd /app 不能省：jvppeteer 按 user.dir 找浏览器目录（/.local-browser 或 $PWD/.local-browser），
  # 而 cron 的默认工作目录是 /root，那里没有挂载的浏览器。
  # 少了这一步会导致每天重新下载 176MB 到容器临时层，下载期间启动超时 → 一直回退 HTTP。
  echo "$CRON_SCHEDULE root cd /app && mkdir -p $LOG_DIR && . $ENV_FILE && java -jar /app/app.jar 2>&1 | tee -a $LOG_DIR/\$(date +\\%F).log >> /proc/1/fd/1; echo \"[\$(date)] running finished...\" >> /proc/1/fd/1"
  if [ "$STALE_CHECK_SCHEDULE" != "off" ]; then
    echo "$STALE_CHECK_SCHEDULE root cd /app && mkdir -p $LOG_DIR && . $ENV_FILE && java -cp /app/app.jar org.jayjay.autosignin.StaleRunCheck 2>&1 | tee -a $LOG_DIR/\$(date +\\%F).log >> /proc/1/fd/1"
  fi
  if [ "$SIEMENS_LOCK_PROBE_SCHEDULE" != "off" ]; then
    echo "$SIEMENS_LOCK_PROBE_SCHEDULE root cd /app && mkdir -p $LOG_DIR && . $ENV_FILE && java -cp /app/app.jar org.jayjay.autosignin.task.SiemensLockProbe 2>&1 | tee -a $LOG_DIR/\$(date +\\%F).log >> /proc/1/fd/1"
  fi
} > /etc/cron.d/auto-sign-in
chmod 0644 /etc/cron.d/auto-sign-in
mkdir -p "$LOG_DIR"

echo "[$(date)] cron scheduled: $CRON_SCHEDULE"
echo "[$(date)] stale check scheduled: $STALE_CHECK_SCHEDULE"
echo "[$(date)] siemens lock probe scheduled: $SIEMENS_LOCK_PROBE_SCHEDULE"


# === 3. 可选：启动时立即执行一次 ===
if [ "${RUN_ON_STARTUP:-false}" = "true" ]; then
  echo "[$(date)] running on startup..."
  java -jar /app/app.jar
  echo "[$(date)] running finished..."
fi

# === 4. 前台运行 cron 守护进程，保持容器存活 ===
echo "[$(date)] starting cron daemon..."
exec cron -f
