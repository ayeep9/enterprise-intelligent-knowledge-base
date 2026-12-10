#!/usr/bin/env python3
"""企业微信告警转发器自测（P4-07）。

不联网、不起容器，直接 import `scripts/wecom-relay.py` 断言四件事：

1. 触发 / 恢复渲染差异：firing 不带恢复时间，resolved 带【已恢复】+ 恢复时间 + 持续时长；
2. 滑动窗口限流：窗口内超过 N 条只丢超出的部分，并把丢弃计入指标；
3. 指标出口：`/metrics` 文本里能查到 `app_rag_alert_resolved_total` 与
   `app_rag_wecom_rate_limit_drop_total`，标签做转义；
4. 坏地址 / key 错误不崩：真实投递失败只累加 failed，不抛异常给 Alertmanager。

用法::

    python scripts/relay-selftest.py            # 退出码 0 = 全通过
    python scripts/relay-selftest.py --verbose  # 打印渲染结果

为什么单独写脚本而不是 pytest：仓库里没有 Python 测试框架（也不该为了一个转发器引入），
而这个文件只依赖标准库，任何装了 python3 的机器直接能跑。
"""

from __future__ import annotations

import argparse
import importlib.util
import io
import json
import os
import sys
import tempfile
from datetime import datetime, timedelta, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RELAY_PATH = ROOT / "scripts" / "wecom-relay.py"
TEMPLATE = ROOT / "deploy" / "observability" / "alertmanager" / "templates" / "rag-wecom.md.tmpl"

PASSED: list[str] = []
FAILED: list[str] = []
CASES: list = []


def load_relay():
    """按文件路径加载带连字符的模块。"""
    spec = importlib.util.spec_from_file_location("wecom_relay", RELAY_PATH)
    if spec is None or spec.loader is None:
        raise SystemExit(f"无法加载 {RELAY_PATH}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def make_args(relay_mod, rate_limit: int = 20, mock: bool = True, mock_file: str = ""):
    """构造 Relay 需要的参数命名空间（与 CLI 解析结果同构）。"""
    return argparse.Namespace(
        template=str(TEMPLATE),
        mock=mock,
        mock_file=mock_file,
        rate_limit=rate_limit,
        listen="127.0.0.1:0",
        once="",
    )


def alert_payload(status: str, *, starts_minutes_ago: int = 12) -> dict:
    """合成一条死信堆积告警（firing 或 resolved）。"""
    now = datetime.now(timezone.utc).replace(microsecond=0)
    starts = now - timedelta(minutes=starts_minutes_ago)
    labels = {
        "alertname": "RagOutboxDeadLetterBacklog",
        "severity": "warning",
        "component": "rag-history-outbox",
    }
    annotations = {
        "summary": "死信堆积超过阈值",
        "description": "当前死信 11 条，阈值 10 条",
        "promql": "app_rag_outbox_dead_rows_value > 10",
        "threshold": "> 10 条，持续 2min",
        "runbook": "处理：GET /api/rag/outbox/dead 后按需 replay 或 discard",
    }
    return {
        "version": "4",
        "status": status,
        "receiver": "wecom",
        "alerts": [{
            "status": status,
            "labels": labels,
            "annotations": annotations,
            "startsAt": starts.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "endsAt": (now.strftime("%Y-%m-%dT%H:%M:%SZ") if status == "resolved"
                       else "0001-01-01T00:00:00Z"),
            "generatorURL": "http://prometheus:9090/graph",
            "fingerprint": "p407selftest",
        }],
    }


def case(name: str):
    """装饰器：把函数登记成用例，由 main 统一执行。"""
    def wrap(fn):
        def run():
            try:
                fn()
                PASSED.append(name)
                print(f"  [PASS] {name}")
            except AssertionError as ex:
                FAILED.append(f"{name}: {ex}")
                print(f"  [FAIL] {name} -> {ex}")
        run.case_name = name
        CASES.append(run)
        return run
    return wrap


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="企业微信告警转发器自测")
    parser.add_argument("--verbose", action="store_true", help="打印渲染后的 markdown")
    args = parser.parse_args(argv)

    if not RELAY_PATH.is_file():
        print(f"[FAIL] 找不到转发器：{RELAY_PATH}")
        return 2
    if not TEMPLATE.is_file():
        print(f"[FAIL] 找不到模板：{TEMPLATE}")
        return 2

    relay_mod = load_relay()
    print(f"[INFO] relay={RELAY_PATH.name} template={TEMPLATE.name}")

    # ---------------- 1. 渲染差异 ----------------
    @case("TC-RS01 触发通知含标题/级别/阈值，且无恢复段")
    def _firing():
        relay = relay_mod.Relay(make_args(relay_mod))
        relay.handle(alert_payload("firing"))
        text = relay_mod.render(relay.template, alert_payload("firing")["alerts"][0], "firing")
        if args.verbose:
            print(text)
        assert "【警告】RagOutboxDeadLetterBacklog" in text, "标题缺中文级别或告警名"
        assert "已恢复" not in text, "firing 不应出现【已恢复】"
        assert "恢复时间" not in text, "firing 不应出现恢复时间"
        assert "app_rag_outbox_dead_rows_value > 10" in text, "缺 PromQL"
        assert "> 10 条，持续 2min" in text, "缺阈值"

    @case("TC-RS02 恢复通知含【已恢复】/恢复时间/持续时长")
    def _resolved():
        relay = relay_mod.Relay(make_args(relay_mod))
        text = relay_mod.render(relay.template,
                                alert_payload("resolved", starts_minutes_ago=12)["alerts"][0],
                                "resolved")
        if args.verbose:
            print(text)
        assert "【已恢复】" in text, "恢复通知缺【已恢复】"
        assert "恢复时间" in text, "缺恢复时间"
        assert "持续时长" in text, "缺持续时长"
        assert "12m" in text, f"持续时长应为 12m 左右，实际整段：\n{text}"

    @case("TC-RS03 持续时长格式化为 时/分/秒")
    def _duration():
        base = datetime(2026, 11, 19, 10, 0, 0, tzinfo=timezone.utc)
        got = relay_mod.human_duration(base, base + timedelta(hours=1, minutes=2, seconds=3))
        assert got == "1h 02m 03s", f"期望 1h 02m 03s，实际 {got}"
        got2 = relay_mod.human_duration(base, base + timedelta(seconds=42))
        assert got2 == "42s", f"期望 42s，实际 {got2}"

    # ---------------- 2. 限流 ----------------
    @case("TC-RS04 滑动窗口超限丢弃并计数（limit=2 发 4 条 → 丢 2）")
    def _rate_limit():
        relay = relay_mod.Relay(make_args(relay_mod, rate_limit=2))
        payload = alert_payload("firing")
        for _ in range(4):
            relay.handle(payload)
        assert relay.stats["dropped"] == 2, f"期望丢弃 2，实际 {relay.stats['dropped']}"
        assert relay.stats["firing"] == 4, "计数应统计限流前接收（4 条）"
        text = relay.metrics_text()
        assert 'app_rag_wecom_rate_limit_drop_total{reason="window_exceeded"} 2' in text, \
            "限流指标未体现 2 次丢弃"

    @case("TC-RS05 限流关闭（limit=0）时不丢任何消息")
    def _rate_limit_off():
        relay = relay_mod.Relay(make_args(relay_mod, rate_limit=0))
        for _ in range(30):
            relay.handle(alert_payload("firing"))
        assert relay.stats["dropped"] == 0, f"limit=0 不应丢，实际 {relay.stats['dropped']}"

    # ---------------- 3. 指标出口 ----------------
    @case("TC-RS06 /metrics 暴露触发/恢复/限流三组指标且标签正确")
    def _metrics():
        relay = relay_mod.Relay(make_args(relay_mod, rate_limit=1))
        relay.handle(alert_payload("firing"))
        relay.handle(alert_payload("resolved"))  # 第 2 条被限流丢弃
        text = relay.metrics_text()
        assert "# TYPE app_rag_alert_total counter" in text
        assert ('app_rag_alert_total{status="firing",severity="warning",'
                'alertname="RagOutboxDeadLetterBacklog"} 1') in text, "触发计数缺失"
        assert ('app_rag_alert_resolved_total{severity="warning",'
                'alertname="RagOutboxDeadLetterBacklog"} 1') in text, "恢复计数缺失"
        assert 'app_rag_wecom_rate_limit_drop_total{reason="window_exceeded"} 1' in text

    @case("TC-RS07 指标标签值做反斜杠/引号转义")
    def _escape():
        relay = relay_mod.Relay(make_args(relay_mod))
        # 只断言转发器真正输出的标签（status/severity/alertname）；component 不在指标里
        relay.handle({"status": "firing", "alerts": [{
            "status": "firing",
            "labels": {"alertname": 'weird"name\\path', "severity": "warning"},
            "annotations": {"summary": "s"},
            "startsAt": "2026-11-19T00:00:00Z", "endsAt": "0001-01-01T00:00:00Z",
        }]})
        text = relay.metrics_text()
        assert 'weird\\"name\\\\path' in text, f"引号/反斜杠未转义：\n{text}"

    # ---------------- 4. 投递失败不崩 ----------------
    @case("TC-RS08 机器人地址不可达只累加 failed，不抛异常")
    def _bad_url():
        old = os.environ.get("WECOM_ROBOT_URL")
        # 127.0.0.1:1 必定拒连，避免误打到真实机器人
        os.environ["WECOM_ROBOT_URL"] = "http://127.0.0.1:1/cgi-bin/webhook/send?key=deadbeef"
        try:
            relay = relay_mod.Relay(make_args(relay_mod, mock=False))
            result = relay.handle(alert_payload("firing"))
            assert result["errcode"] == 0, "handle 对外必须恒 0（Alertmanager 不接受异常）"
            assert relay.stats["failed"] == 1, f"期望 failed=1，实际 {relay.stats['failed']}"
            assert relay.stats["lastError"], "lastError 应记录原因"
        finally:
            if old is None:
                os.environ.pop("WECOM_ROBOT_URL", None)
            else:
                os.environ["WECOM_ROBOT_URL"] = old

    @case("TC-RS09 key 错误回包（errcode!=0）计入 failed")
    def _bad_key():
        # 必须给 WECOM_ROBOT_URL，否则 handle 会走 mock 分支、根本不调 post_wecom
        old = os.environ.get("WECOM_ROBOT_URL")
        os.environ["WECOM_ROBOT_URL"] = "http://127.0.0.1:1/cgi-bin/webhook/send?key=deadbeef"
        relay = relay_mod.Relay(make_args(relay_mod, mock=False))
        original = relay_mod.post_wecom
        relay_mod.post_wecom = lambda url, content, timeout=5.0: {
            "errcode": 93000, "errmsg": "invalid webhook url"}
        try:
            result = relay.handle(alert_payload("firing"))
            assert result["results"][0].get("errcode") == 93000, f"未透出 errcode：{result}"
            assert relay.stats["failed"] == 1, f"期望 failed=1，实际 {relay.stats['failed']}"
            assert "93000" in relay.stats["lastError"], "lastError 应含错误码"
        finally:
            relay_mod.post_wecom = original
            if old is None:
                os.environ.pop("WECOM_ROBOT_URL", None)
            else:
                os.environ["WECOM_ROBOT_URL"] = old

    @case("TC-RS10 mock 模式写入 JSONL 且带 status/markdown")
    def _mock_file():
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "alerts.jsonl"
            relay = relay_mod.Relay(make_args(relay_mod, mock_file=str(path)))
            relay.handle(alert_payload("resolved"))
            raw = io.open(path, encoding="utf-8").read()
            lines = [json.loads(x) for x in raw.splitlines() if x.strip()]
            assert len(lines) == 1, f"期望 1 行，实际 {len(lines)}"
            assert lines[0]["status"] == "resolved"
            assert "【已恢复】" in lines[0]["markdown"]["content"]

    for fn in CASES:
        fn()

    print()
    print(f"[SUMMARY] passed={len(PASSED)} failed={len(FAILED)}")
    if FAILED:
        for item in FAILED:
            print(f"  - {item}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
