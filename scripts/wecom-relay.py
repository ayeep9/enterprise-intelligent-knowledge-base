#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""【P4-06 / P4-07】企业微信告警转发器（零依赖，仅标准库）。

为什么需要它
------------
Alertmanager 的 webhook 只会 POST 自己的 JSON（``{version,status,alerts:[...]}``），
而企业微信群机器人只接受 ``{"msgtype":"markdown","markdown":{"content":...}}``。
两者格式不通用，因此用本脚本做一次"格式翻译"：

    Prometheus(规则) → Alertmanager(路由/抑制) → 本转发器 → 企业微信群机器人

P4-07 新增能力
--------------
* **恢复通知**：``status=resolved`` 时渲染【已恢复】标识、恢复时间与持续时长；
* **限流保护**：内存滑动窗口（默认 20 条/分钟，``RELAY_RATE_LIMIT_PER_MIN`` 可调），
  超限只丢弃本条并打点，**不阻塞 Alertmanager 回调**（仍返回 200）；
* **指标出口**：``GET /metrics`` 暴露 Prometheus 文本格式计数
  （``app_rag_alert_total`` / ``app_rag_alert_resolved_total`` /
  ``app_rag_wecom_rate_limit_drop_total``），供隔离栈 Prometheus 抓取；
* **健康检查**：``GET /health`` 与 ``/healthz``（compose healthcheck 用）。

用法
----
    # 1) 本地跑转发器（默认监听 127.0.0.1:19099）
    python scripts/wecom-relay.py --mock

    # 2) 接真实机器人：URL 只从环境变量读，禁止写进仓库
    WECOM_ROBOT_URL="https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=xxx" \\
        python scripts/wecom-relay.py

    # 3) 让 Alertmanager 指向它（compose 默认解析到 wecom-relay 服务名）
    RAG_ALERT_WECOM_WEBHOOK_URL=http://wecom-relay:19099/alerts

``--mock`` 模式不发真实请求，只把渲染后的 markdown 打到 stdout 与
``--mock-file`` 指定的 JSONL 文件，用于隔离环境端到端验证。

安全
----
* 机器人 URL 属敏感信息：只从 ``WECOM_ROBOT_URL`` 读取，不落仓库、不进日志。
* 日志里只打印 URL 的主机名，``key`` 参数一律脱敏。
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import threading
import urllib.error
import urllib.request
from collections import defaultdict, deque
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

CN_TZ = timezone(timedelta(hours=8))
SEVERITY_TEXT = {"critical": "严重", "warning": "警告", "info": "提示"}
DEFAULT_TEMPLATE = Path(__file__).resolve().parent.parent / \
    "deploy/observability/alertmanager/templates/rag-wecom.md.tmpl"
MAX_CONTENT = 4000  # 企业微信 markdown 上限 4096 字节，留余量
DEFAULT_RATE_LIMIT_PER_MIN = 20
LOG_TAG = "[P4-07 RELAY]"

# Prometheus 指标名（与后端 MetricsRegistry 的 app. 前缀规约保持一致，
# 但本进程是独立 exporter，由 Prometheus 直接抓 /metrics）
METRIC_ALERT = "app_rag_alert_total"
METRIC_RESOLVED = "app_rag_alert_resolved_total"
METRIC_RATE_LIMIT_DROP = "app_rag_wecom_rate_limit_drop_total"


def mask_url(url: str) -> str:
    """只保留 scheme+host，``key`` 之类查询串一律吃掉。"""
    if not url:
        return "<empty>"
    return re.sub(r"(\?|&)(key|access_token|token)=[^&]+", r"\1\2=***", url)


def parse_time(value: str) -> datetime | None:
    """解析 Alertmanager 的 RFC3339 时间（``2026-11-19T10:00:00.123Z``）。"""
    if not value or value.startswith("0001-01-01"):
        return None
    text = value.strip().replace("Z", "+00:00")
    # 毫秒位数不定时 ``fromisoformat`` 会挑长度，截到微秒再解析
    m = re.match(r"^(.*?\.\d{6})\d*([+-]\d{2}:\d{2})$", text)
    if m:
        text = m.group(1) + m.group(2)
    try:
        return datetime.fromisoformat(text)
    except ValueError:
        return None


def human_duration(start: datetime | None, end: datetime | None) -> str:
    """恢复时长：``1h 02m 03s`` / ``42s``；无法计算时返回 ``-``。"""
    if start is None or end is None:
        return "-"
    total = int((end - start).total_seconds())
    if total < 0:
        return "-"
    hours, rest = divmod(total, 3600)
    minutes, seconds = divmod(rest, 60)
    if hours:
        return f"{hours}h {minutes:02d}m {seconds:02d}s"
    if minutes:
        return f"{minutes}m {seconds:02d}s"
    return f"{seconds}s"


def apply_conditionals(text: str, flags: dict[str, bool]) -> str:
    """支持 ``{{#name}}…{{/name}}`` / ``{{^name}}…{{/name}}`` 极简条件块。

    <p>为什么不用 jinja2：本项目要求 relay 零第三方依赖（``python:alpine`` 镜像
    不带 pip 包），条件块只要"恢复通知多两行"这一种需求，正则足够。</p>
    """
    for name, value in flags.items():
        for marker, keep in (("#", bool(value)), ("^", not value)):
            pattern = re.compile(r"\{\{" + marker + re.escape(name) + r"\}\}(.*?)\{\{/"
                                 + re.escape(name) + r"\}\}", re.S)
            text = pattern.sub(lambda m, keep=keep: m.group(1) if keep else "", text)
    return text


def render(template: str, alert: dict, status: str) -> str:
    labels = alert.get("labels") or {}
    annotations = alert.get("annotations") or {}
    severity = (labels.get("severity") or "warning").lower()
    resolved = (status or alert.get("status") or "firing") == "resolved"
    end_dt = parse_time(alert.get("endsAt", ""))
    start_dt = parse_time(alert.get("startsAt", ""))
    label_text = " ".join(f"{k}={v}" for k, v in sorted(labels.items())
                          if k not in ("alertname", "severity", "component")) or "-"
    values = {
        "alertname": labels.get("alertname", "未知告警"),
        "severity": severity,
        "severity_text": SEVERITY_TEXT.get(severity, severity),
        # 恢复通知用【已恢复】占住标题前缀，扫一眼就能区分，不必读正文
        "status_prefix": "【已恢复】" if resolved else "",
        "component": labels.get("component", "-"),
        "summary": annotations.get("summary", "-"),
        "description": annotations.get("description", "-"),
        "runbook": annotations.get("runbook", "-"),
        "promql": annotations.get("promql", "-"),
        "threshold": annotations.get("threshold", "-"),
        "labels": label_text,
        "status": "已恢复" if resolved else "已触发",
        "starts_at": alert.get("startsAt", "-"),
        "ends_at": alert.get("endsAt", "-") if resolved and end_dt else "-",
        # 恢复时长只在恢复通知里算得出来；触发中给 "-" 避免"已经持续 X"的误导
        "duration": human_duration(start_dt, end_dt) if resolved else "-",
        "resolved_at": end_dt.astimezone(CN_TZ).strftime("%Y-%m-%d %H:%M:%S")
        if resolved and end_dt else "-",
    }
    text = apply_conditionals(template, {"resolved": resolved, "firing": not resolved})
    for key, value in values.items():
        text = text.replace("{{" + key + "}}", str(value))
    return text.strip()


def post_wecom(url: str, content: str, timeout: float = 5.0) -> dict:
    body = json.dumps({"msgtype": "markdown", "markdown": {"content": content}},
                      ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=body, method="POST",
                                headers={"Content-Type": "application/json; charset=utf-8"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:  # noqa: S310 - 目标由运维注入
        raw = resp.read().decode("utf-8", "replace")
    try:
        return json.loads(raw or "{}")
    except json.JSONDecodeError:
        return {"raw": raw}


class SlidingWindowLimiter:
    """按"最近 60 秒窗口内已发送条数"限流。

    <p><b>为什么用滑动窗口而不是固定桶</b>：企业微信是"每分钟 20 条"的滚动配额，
    固定桶在窗口边界会放过 2 倍流量（59 秒发 20 条 + 61 秒再发 20 条）。</p>

    <p><b>为什么超限只丢弃、不排队</b>：排队会让恢复通知滞后于故障恢复，
    而且 relay 无持久化，重启即丢；宁可丢一条告警，也要保证"不阻塞 Alertmanager"。</p>
    """

    def __init__(self, limit_per_min: int) -> None:
        self.limit = max(0, int(limit_per_min))
        self.sent: deque[float] = deque()
        self.lock = threading.Lock()
        self.dropped = 0

    def try_acquire(self, now: float) -> bool:
        if self.limit <= 0:  # 0 表示关闭限流
            return True
        with self.lock:
            while self.sent and now - self.sent[0] >= 60.0:
                self.sent.popleft()
            if len(self.sent) >= self.limit:
                self.dropped += 1
                return False
            self.sent.append(now)
            return True


class Relay:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.template = Path(args.template).read_text(encoding="utf-8") if \
            Path(args.template).exists() else DEFAULT_TEMPLATE.read_text(encoding="utf-8")
        self.lock = threading.Lock()
        self.limiter = SlidingWindowLimiter(args.rate_limit)
        self.stats = {"received": 0, "sent": 0, "failed": 0, "dropped": 0,
                      "firing": 0, "resolved": 0, "lastError": ""}
        # (status, severity, alertname) -> count
        self.alert_counts: dict[tuple[str, str, str], int] = defaultdict(int)
        # (severity, alertname) -> count，仅恢复
        self.resolved_counts: dict[tuple[str, str], int] = defaultdict(int)

    # ---------------------------------------------------------------- 投递
    def handle(self, payload: dict) -> dict:
        status = (payload.get("status") or "firing").lower()
        alerts = payload.get("alerts") or []
        contents = [render(self.template, a, status) for a in alerts]
        if not contents:
            return {"errcode": 0, "skipped": "no-alerts"}

        robot = os.environ.get("WECOM_ROBOT_URL", "")
        results = []
        for alert, content in zip(alerts, contents):
            labels = alert.get("labels") or {}
            severity = (labels.get("severity") or "warning").lower()
            alertname = labels.get("alertname", "未知告警")
            alert_status = (alert.get("status") or status).lower()
            self._count_alert(alert_status, severity, alertname)

            if not self.limiter.try_acquire(_now_epoch()):
                with self.lock:
                    self.stats["dropped"] += 1
                print(f"{LOG_TAG} 限流丢弃 | alertname={alertname} | severity={severity} | "
                      f"窗口上限={self.limiter.limit}/min | 累计丢弃={self.stats['dropped']}",
                      flush=True)
                results.append({"errcode": 0, "dropped": True, "reason": "rate-limit"})
                continue

            content = content[:MAX_CONTENT]
            if self.args.mock or not robot:
                # mock：不发真实请求，只落盘/打日志，供隔离环境端到端取证
                self._record(content, alert_status, alertname, severity)
                results.append({"errcode": 0, "mock": True, "status": alert_status})
                continue
            try:
                resp = post_wecom(robot, content)
                ok = int(resp.get("errcode", 0)) == 0
                with self.lock:
                    self.stats["sent" if ok else "failed"] += 1
                    if not ok:
                        self.stats["lastError"] = json.dumps(resp, ensure_ascii=False)
                results.append(resp if ok else {"errcode": resp.get("errcode", -1),
                                                "errmsg": resp.get("errmsg", "")})
            except (urllib.error.URLError, TimeoutError, OSError) as ex:
                with self.lock:
                    self.stats["failed"] += 1
                    self.stats["lastError"] = f"{type(ex).__name__}: {ex}"
                results.append({"errcode": -1, "errmsg": str(ex)})
        return {"errcode": 0, "delivered": len(results), "results": results}

    def _count_alert(self, status: str, severity: str, alertname: str) -> None:
        with self.lock:
            if status == "resolved":
                self.stats["resolved"] += 1
                self.resolved_counts[(severity, alertname)] += 1
            else:
                self.stats["firing"] += 1
            self.alert_counts[(status, severity, alertname)] += 1

    def _record(self, content: str, status: str, alertname: str, severity: str) -> None:
        line = json.dumps({"ts": now_text(), "status": status, "alertname": alertname,
                           "severity": severity, "markdown": {"content": content}},
                          ensure_ascii=False)
        print(f"{LOG_TAG} 企业微信 markdown 已渲染 | " + line, flush=True)
        if self.args.mock_file:
            with self.lock, open(self.args.mock_file, "a", encoding="utf-8", newline="\n") as fh:
                fh.write(line + "\n")

    # ---------------------------------------------------------------- 指标
    def metrics_text(self) -> str:
        """Prometheus 文本格式；label 值做最小转义（反斜杠/引号/换行）。"""
        with self.lock:
            alert_counts = dict(self.alert_counts)
            resolved_counts = dict(self.resolved_counts)
            dropped = self.stats["dropped"]

        def esc(value: str) -> str:
            return str(value).replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n")

        lines = [
            f"# HELP {METRIC_ALERT} 转发器按告警状态统计的接收条数（含限流前接收）",
            f"# TYPE {METRIC_ALERT} counter",
        ]
        for (status, severity, alertname), count in sorted(alert_counts.items()):
            lines.append(f'{METRIC_ALERT}{{status="{esc(status)}",severity="{esc(severity)}",'
                         f'alertname="{esc(alertname)}"}} {count}')
        lines += [
            f"# HELP {METRIC_RESOLVED} 告警恢复通知条数（SLO 看板用于算恢复率）",
            f"# TYPE {METRIC_RESOLVED} counter",
        ]
        for (severity, alertname), count in sorted(resolved_counts.items()):
            lines.append(f'{METRIC_RESOLVED}{{severity="{esc(severity)}",'
                         f'alertname="{esc(alertname)}"}} {count}')
        lines += [
            f"# HELP {METRIC_RATE_LIMIT_DROP} 企业微信机器人限流丢弃条数",
            f"# TYPE {METRIC_RATE_LIMIT_DROP} counter",
            f'{METRIC_RATE_LIMIT_DROP}{{reason="window_exceeded"}} {dropped}',
        ]
        return "\n".join(lines) + "\n"


def _now_epoch() -> float:
    return datetime.now(timezone.utc).timestamp()


def now_text() -> str:
    return datetime.now(CN_TZ).strftime("%Y-%m-%d %H:%M:%S%z")


def make_handler(relay: Relay):
    class Handler(BaseHTTPRequestHandler):
        server_version = "rag-wecom-relay/1.1"

        def _send(self, code: int, body: dict) -> None:
            raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _send_text(self, code: int, text: str, content_type: str) -> None:
            raw = text.encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self):  # noqa: N802 - BaseHTTPRequestHandler 约定
            if self.path.startswith("/health"):
                # /health 与 /healthz 都指向同一份快照：compose healthcheck 与人工排查都用得上
                self._send(200, {"status": "ok", "rateLimitPerMin": relay.limiter.limit,
                                 "stats": relay.stats})
            elif self.path.startswith("/stats"):
                self._send(200, relay.stats)
            elif self.path.startswith("/metrics"):
                self._send_text(200, relay.metrics_text(),
                                "text/plain; version=0.0.4; charset=utf-8")
            else:
                self._send(404, {"status": "error",
                                 "message": "仅支持 /health、/healthz、/stats、/metrics"})

        def do_POST(self):  # noqa: N802
            if not self.path.startswith("/alerts"):
                self._send(404, {"status": "error", "message": "仅支持 POST /alerts"})
                return
            length = int(self.headers.get("Content-Length") or 0)
            raw = self.rfile.read(length) if length else b"{}"
            try:
                payload = json.loads(raw.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError) as ex:
                self._send(400, {"status": "error", "message": f"非法 JSON: {ex}"})
                return
            with relay.lock:
                relay.stats["received"] += 1
            try:
                result = relay.handle(payload)
                self._send(200, result)
            except Exception as ex:  # noqa: BLE001 - 转发器不能把异常抛给 Alertmanager
                with relay.lock:
                    relay.stats["failed"] += 1
                    relay.stats["lastError"] = f"{type(ex).__name__}: {ex}"
                print(f"{LOG_TAG} 处理失败 | {type(ex).__name__}: {ex}", flush=True)
                self._send(200, {"errcode": 0, "failed": 1, "errmsg": str(ex)})

        def log_message(self, fmt: str, *args) -> None:  # 静默默认 access log
            return

    return Handler


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="企业微信告警转发器")
    parser.add_argument("--listen", default="127.0.0.1:19099", help="监听地址，默认 127.0.0.1:19099")
    parser.add_argument("--template", default=str(DEFAULT_TEMPLATE), help="markdown 模板路径")
    parser.add_argument("--mock", action="store_true", help="不发真实请求，只渲染并落盘")
    parser.add_argument("--mock-file", default="", help="mock 模式下把渲染结果写入该 JSONL")
    parser.add_argument("--rate-limit", type=int,
                        default=int(os.environ.get("RELAY_RATE_LIMIT_PER_MIN",
                                                   DEFAULT_RATE_LIMIT_PER_MIN)),
                        help="每分钟最多投递条数，默认取 RELAY_RATE_LIMIT_PER_MIN 或 20；0 表示关闭")
    parser.add_argument("--once", default="",
                        help="渲染一次就退出：可传 Alertmanager JSON 文件路径，也可直接传 JSON 字符串")
    args = parser.parse_args(argv)

    relay = Relay(args)
    if args.once:
        # 允许直接贴 JSON（自测时最省事），也允许给文件路径（CI 里常见）
        raw = args.once.strip()
        if raw.startswith("{"):
            payload = json.loads(raw)
        else:
            payload = json.loads(Path(raw).read_text(encoding="utf-8"))
        print(json.dumps(relay.handle(payload), ensure_ascii=False))
        return 0

    host, _, port = args.listen.rpartition(":")
    server = ThreadingHTTPServer((host or "127.0.0.1", int(port)), make_handler(relay))
    robot = os.environ.get("WECOM_ROBOT_URL", "")
    mode = "mock" if args.mock or not robot else "live"
    print(f"{LOG_TAG} 已启动 | listen={args.listen} | mode={mode} | "
          f"rateLimit={relay.limiter.limit}/min | "
          f"robot={mask_url(robot) if mode == 'live' else '-'} | template={args.template}",
          flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print(f"{LOG_TAG} 收到中断，退出", flush=True)
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
