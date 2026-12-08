#!/usr/bin/env python3
"""Build Markdown and CSV from the local gateway scenario logs."""

import argparse
import csv
import gzip
import json
import math
import statistics
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path

BUCKETS = ("allow", "rate_limited", "risk_blocked", "challenge", "downstream_error", "gateway_error")
CART = "PUT /api/v1/cart/items/{skuId}"
LOGIN = {"POST /api/auth/login", "POST /api/v1/auth/sessions"}
AGENTS = {"python-requests", "go-http-client", "curl", "wget", "python-urllib", "httpx", "aiohttp"}
FIELDS = set(("ts received_ts trace_id attempt_id api method status code ip ip_source user_id device_id "
              "user_agent referer decision outcome_bucket rule_id risk_rule risk_score challenge_result "
              "limit_dimension limit_threshold limit_remaining service limiter_latency_ms gateway_latency_ms "
              "downstream_latency_ms downstream_responded limiter_result fallback fallback_type sampled test_tag").split())


def jsonl(path):
    opener = gzip.open if path.suffix == ".gz" else open
    with opener(path, "rt", encoding="utf-8") as stream:
        for line_number, line in enumerate(stream, 1):
            if line.strip():
                try:
                    yield json.loads(line)
                except ValueError as error:
                    raise ValueError(f"{path}:{line_number}: {error}") from error


def time(value):
    return datetime.fromisoformat(value.replace("Z", "+00:00")).astimezone(timezone.utc)


def pctl(values, p):
    """Nearest rank uses the one-based position ceil(n × p) among n sorted samples."""
    ordered = sorted(v for v in values if v is not None)
    return ordered[math.ceil(len(ordered) * p) - 1] if ordered else None


def latency(rows, field):
    values = [row[field] for row in rows]
    return "/".join(f"{v:.3f}" if v is not None else "—" for v in (pctl(values, p) for p in (.5, .95, .99)))


def ratio(n, d):
    return n / d if d else None


def pct(n, d):
    return f"{100 * n / d:.2f}%" if d else "不适用"


def group(rows, key):
    result = defaultdict(list)
    for row in rows:
        result[key(row)].append(row)
    return result


def show_counts(counts):
    return "、".join(f"{key}={value}" for key, value in sorted(counts.items())) or "无"


def validate(event):
    missing = sorted(FIELDS - event.keys())
    if missing:
        raise ValueError(f"access {event.get('trace_id')} missing {missing}")
    decision, bucket, status = event["decision"], event["outcome_bucket"], event["status"]
    valid = {
        "allow": decision == "ALLOW", "rate_limited": status == 429 and decision == "RATE_LIMITED",
        "risk_blocked": status == 403 and decision == "RISK_BLOCKED", "challenge": decision == "CHALLENGE",
        "downstream_error": decision == "ERROR", "gateway_error": decision == "ERROR",
    }
    if not valid.get(bucket) or event["sampled"]:
        raise ValueError(f"access {event['trace_id']} has invalid decision or sampling")
    if status == 429 and event["code"] in {"RATE_LIMITED", "ABUSE_LIMITED", "CART_RATE_LIMITED"} and decision != "RATE_LIMITED":
        raise ValueError(f"gateway limiter 429 lacks RATE_LIMITED decision for {event['trace_id']}")


def load_events(paths, run_id):
    logs = defaultdict(dict)
    duplicates = Counter()
    for path in paths:
        for row in jsonl(path):
            kind, trace = row["log_type"], row.get("trace_id") or ""
            traced = trace.startswith(run_id + "-") and not trace.startswith(run_id + "-fixture-")
            if kind == "gateway_access" and traced:
                validate(row)
                key = (trace, row["attempt_id"])
            elif kind == "gateway_access" and trace.startswith(run_id + "-fixture--"):
                kind = "recovery_probe"
                key = (trace, row["attempt_id"])
            elif kind == "rate_limit_decision" and traced:
                key = (trace, row["attempt_id"], row["rule_id"], row["ts"])
            elif kind == "gateway_component" and (traced or not trace):
                key = (trace, row.get("attempt_id"), row["event"], row["rule_id"], row["ts"])
            else:
                continue
            # Re-reading the same physical event is harmless. Different HTTP attempts
            # sharing an incoming trace remain separate and fail reconciliation.
            if key in logs[kind]:
                if row != logs[kind][key]:
                    raise ValueError(f"conflicting {kind} records for {key}")
                duplicates[kind] += 1
            logs[kind][key] = row
    types = ("gateway_access", "rate_limit_decision", "gateway_component", "recovery_probe")
    return [list(logs[kind].values()) for kind in types], duplicates


def counts(rows):
    return Counter(row["outcome_bucket"] for row in rows)


def reconcile(clients, access, declared):
    client_ids = Counter(row["trace_id"] for row in clients)
    access_ids = Counter(row["trace_id"] for row in access)
    missing = sum((client_ids - access_ids).values())
    extra = sum((access_ids - client_ids).values())
    indexed = {row["trace_id"]: row for row in clients}
    inconsistent = 0
    for row in access:
        client = indexed.get(row["trace_id"])
        if client:
            inconsistent += (row["test_tag"] != client["test_tag"] or row["ip"] != client["fixture_ip"]
                             or (client["status"] is not None and row["status"] != client["status"]))
    response_traces = sum(row["status"] is not None and row["trace_id"] != row["response_trace"] for row in clients)
    diff = len(clients) - len(access)
    passing = declared == len(clients) == len(client_ids) and not (diff or missing or extra or inconsistent or response_traces)
    return diff, missing, extra, inconsistent, response_traces, passing


def write_csv(path, columns, rows):
    with path.open("w", newline="", encoding="utf-8") as stream:
        writer = csv.DictWriter(stream, fieldnames=columns)
        writer.writeheader()
        writer.writerows(rows)


def api_windows(access, client_by_trace):
    groups = group(access, lambda r: (r["api"], time(r["received_ts"]).replace(second=0, microsecond=0)))
    status_codes = sorted({0, 200, 400, 401, 403, 404, 429, 500, 502, 503, 504} | {r["status"] for r in access})
    for (api, window), rows in sorted(groups.items()):
        statuses = Counter(r["status"] for r in rows)
        rules = Counter(r["rule_id"] for r in rows if r["decision"] == "RATE_LIMITED")
        seconds = Counter(time(r["received_ts"]).replace(microsecond=0) for r in rows)
        client_count = sum(trace in client_by_trace for trace in {row["trace_id"] for row in rows})
        yield {
            "api": api, "method": rows[0]["method"], "window_start_utc": window.isoformat(),
            "a1_requests": len(rows), "a2_avg_qps": round(len(rows) / 60, 6), "a2_peak_1s_qps": max(seconds.values()),
            "window_sent_matched": client_count, "window_diff": client_count - len(rows),
            **{f"a3_http_{n}": statuses[n] for n in status_codes},
            **{f"a3_http_{n}_ratio": round(statuses[n] / len(rows), 6) for n in status_codes},
            "b1_rate_limited": sum(rules.values()), "b2_rate_limited_ratio": round(sum(rules.values()) / len(rows), 6),
            "b1_rule_counts": json.dumps(dict(rules), sort_keys=True),
            "b2_rule_ratios": json.dumps({k: round(n / len(rows), 6) for k, n in rules.items()}, sort_keys=True),
            **{f"c1_{k.lower()}": sum(r["decision"] == k for r in rows) for k in ("ALLOW", "CHALLENGE", "RISK_BLOCKED")},
            **{f"e2_{k.lower()}": sum(r["limiter_result"] == k for r in rows) for k in ("ERROR", "TIMEOUT")},
            "e3_fallback": sum(r["fallback"] for r in rows),
        }


def top_limited(rows, scope):
    for dimension, field in (("IP", "ip"), ("USER", "user_id")):
        subjects = group((r for r in rows if r[field]), lambda r: r[field])
        top = sorted(((key, len(events), counts(events)["rate_limited"]) for key, events in subjects.items()),
                     key=lambda item: (-item[2], item[0]))
        for key, total, limited in [item for item in top if item[2]][:20]:
            yield {"scope": scope, "dimension": dimension, "object": key, "total_requests": total,
                   "limited_requests": limited, "limited_ratio": round(limited / total, 6)}


def by_tag(client, access, scenario):
    for tag, sent in sorted(Counter(row["test_tag"] for row in client).items()):
        tally = counts([r for r in access if r["test_tag"] == tag])
        yield {"scenario": scenario, "test_tag": tag, "sent": sent, **{key: tally[key] for key in BUCKETS},
               "diff": sent - sum(tally.values()),
               "d1_false_limit_ratio": ratio(tally["rate_limited"], sent) if tag == "normal" else None,
               "d2_block_ratio": ratio(sum(tally[k] for k in ("rate_limited", "risk_blocked", "challenge")), sent)
               if tag.startswith("brush_") else None}


def first_limit(access, clients):
    sequences = {row["trace_id"]: row["sequence"] for row in clients}
    order = sorted(access, key=lambda r: (time(r["received_ts"]), sequences[r["trace_id"]]))
    first, seen, arrivals = {}, set(), Counter()
    for row in order:
        subjects = {"IP": row["ip"], "USER": row["user_id"], "API": row["api"], "GLOBAL": "gateway"}
        current = time(row["received_ts"])
        for dimension, subject in subjects.items():
            if subject:
                key = (dimension, subject)
                first.setdefault(key, current)
                arrivals[key] += 1
        if row["outcome_bucket"] == "rate_limited":
            key = (row["limit_dimension"], subjects.get(row["limit_dimension"], ""))
            mark = (row["rule_id"], *key)
            if key in first and mark not in seen:
                seen.add(mark)
                yield *mark, arrivals[key], (current - first[key]).total_seconds(), row["limit_threshold"]


def concentration(rows, subject, fields):
    subjects = group((r for r in rows if r[subject]), lambda r: r[subject])
    values = [(key, *(len({r[f] for r in events if r[f]}) for f in fields)) for key, events in subjects.items()]
    return sorted(values, key=lambda row: (*(-n for n in row[1:]), row[0]))[:20]


def intervals(rows):
    for field in ("ip", "user_id"):
        for subject, events in sorted(group((r for r in rows if r[field]), lambda r: r[field]).items()):
            times = sorted(time(r["received_ts"]) for r in events)
            gaps = [(later - earlier).total_seconds() * 1000 for earlier, later in zip(times, times[1:])]
            if len(gaps) >= 9:
                mean, sd = statistics.mean(gaps), statistics.pstdev(gaps)
                yield field, subject, len(gaps), mean, sd, mean > 0 and sd <= 10


def conclusion(name, rows, clients, hits, gaps, received_span, reconciled, checks=()):
    if not reconciled:
        return "**对账不通过。** 该场景暂停指标结论。"
    if name == "T6":
        return "**未执行，不满足验收。** 当前没有验证码挑战、回验接口或挑战标识。"
    tally = counts(rows)
    limited = Counter(r["limit_dimension"] for r in rows if r["decision"] == "RATE_LIMITED")
    gateway_errors = tally["gateway_error"] + tally["downstream_error"]
    if name == "T1":
        passed = not (tally["rate_limited"] or gateway_errors)
        detail = f"D1 为 {pct(tally['rate_limited'], len(clients))}。网关 P99 作为本机对照，附件无延迟门槛。"
    elif name == "T2":
        ordinal = next((r[3] for r in hits if r[1] == "USER"), "未触发")
        passed = ordinal == 101
        detail = (f"USER 首次触发序号为 {ordinal}，IP 拒绝 {limited['IP']} 次。"
                  "现有用户规则为 5 次/秒、桶容量 10。附件示例为 100 次/分钟。")
    elif name == "T3":
        passed = bool(limited["IP"]) and not gateway_errors
        detail = f"同一 IP 下的 50 个账号合计触发 IP 拒绝 {limited['IP']} 次。"
    elif name == "T4":
        passed = not (limited["IP"] or limited["USER"] or gateway_errors)
        detail = (f"IP/USER/GLOBAL 拒绝 {limited['IP']}/{limited['USER']}/{limited['GLOBAL']} 次，"
                  f"放行 {tally['allow']}/{len(clients)}。该批低于单维度阈值的分布式流量实际拦截率为 "
                  f"{pct(tally['rate_limited'] + tally['risk_blocked'] + tally['challenge'], len(clients))}。")
    elif name == "T5":
        script_agents = sum(r["user_agent"] in AGENTS for r in rows)
        passed = script_agents == len(rows) and any(r[-1] for r in gaps)
        detail = (f"脚本 UA {script_agents}/{len(rows)}，收到 {tally['challenge']} 次挑战和 "
                  f"{tally['risk_blocked']} 次风控拒绝。")
    elif name == "T7":
        failures = sum(r["limiter_result"] in {"ERROR", "TIMEOUT"} for r in rows)
        fallback = sum(r["fallback"] for r in rows)
        unavailable = sum(r["status"] == 503 for r in rows)
        responses = sum(r["downstream_responded"] for r in rows)
        passed = bool(failures and fallback)
        detail = (f"Redis 异常/超时 {failures} 次，降级 {fallback} 次，503 响应 {unavailable} 次，"
                  f"下游响应 {responses} 次。Redis 故障时的 fail-closed 策略"
                  f"{'通过' if unavailable == failures == len(clients) and not responses else '不通过'}。")
    elif name == "T8":
        retry = [r["retry_after"] for r in clients if r["status"] == 429]
        cart_checks = [r for r in checks if r["rule_id"] == "cart_write"]
        capacities = {r["limit_threshold"] for r in cart_checks}
        if len(capacities) != 1:
            return "**无法验证。** 决策日志没有提供唯一的购物车写入桶容量。"
        capacity = capacities.pop()
        cart_timeouts = sum(r["limiter_result"] == "TIMEOUT" for r in cart_checks)
        difference = tally["allow"] - capacity
        passed = abs(difference) <= 1 and received_span <= 1 and bool(retry) and all(retry) and not gateway_errors
        detail = (f"B8 放行 {tally['allow']} 次，容量 {capacity}，差值 {difference:+d}，"
                  f"网关入口跨度 {received_span:.3f} 秒。B7 为 {sum(retry)}/{len(retry)}。"
                  f"购物车令牌桶发生 {cart_timeouts}/{len(cart_checks)} 次判定超时。")
    else:
        normal = [r for r in rows if r["test_tag"] == "normal"]
        brush = [r for r in rows if r["test_tag"] == "brush_user_limit"]
        brush_blocked = sum(counts(brush)[k] for k in ("rate_limited", "risk_blocked", "challenge"))
        passed = bool(normal and brush_blocked) and not (counts(normal)["rate_limited"] or gateway_errors)
        detail = (f"D1 为 {counts(normal)['rate_limited']}/{len(normal)}，"
                  f"D2 为 {brush_blocked}/{len(brush)}（{pct(brush_blocked, len(brush))}）。下游容量门槛待验证。")
    return f"**{'通过' if passed else '不通过'}。** " + detail


def describe(scenario, access, client, decisions, components, baseline):
    name = scenario["name"]
    tally = counts(access)
    diff, missing, extra, inconsistent, trace_errors, passing = reconcile(client, access, scenario["sent"])
    sent = len(client)
    ledger = " + ".join(str(tally[k]) for k in BUCKETS)
    output = [f"## {name}", "", scenario["plan"] + "。", "",
              f"- 对账 {sent} = {ledger}，diff {diff}。access {len(access)}，缺失 {missing}，额外 {extra}，"
              f"标签/IP/状态不符 {inconsistent}，响应追踪不符 {trace_errors}。E5 完整率 {pct(len(access), sent)}。",
              f"- 客户端 HTTP 状态 {show_counts(Counter(r['status'] for r in client if r['status'] is not None))}，"
              f"发送异常 {show_counts(Counter(r['error'] for r in client if r['error']))}。"]
    if not passing or not sent:
        return output + ["", conclusion(name, access, client, [], [], 0, passing), ""], passing

    seconds = (time(scenario["end"]) - time(scenario["start"])).total_seconds()
    arrivals = [time(r["received_ts"]) for r in access]
    ingress_span = (max(arrivals) - min(arrivals)).total_seconds()
    hits = list(first_limit(access, client))
    gaps = list(intervals(access))
    output.extend(["", conclusion(name, access, client, hits, gaps, ingress_span, passing, decisions), ""])
    sent_times = [time(r["send_ts"]) for r in client]
    send_span = (max(sent_times) - min(sent_times)).total_seconds()
    peak = max(Counter(t.replace(microsecond=0) for t in arrivals).values())
    statuses = Counter(r["status"] for r in access)
    output.append(f"- A1–A3 共 {len(access)} 次，测量跨度 {seconds:.3f} 秒，发送跨度 {send_span:.3f} 秒，"
                  f"平均/峰值 QPS {len(access) / seconds:.2f}/{peak}。状态分布 " + "、".join(
                      f"{code} {n}（{pct(n, len(access))}）" for code, n in sorted(statuses.items())) + "。")
    for (api, decision), events in sorted(group(access, lambda r: (r["api"], r["decision"])).items()):
        output.append(f"- A4 {api} 的 {decision} 网关 P50/P95/P99 为 "
                      f"{latency(events, 'gateway_latency_ms')} ms（n={len(events)}）。")
    allowed = [r for r in access if r["outcome_bucket"] == "allow" and r["downstream_responded"]]
    output.append(f"- A5 放行请求下游 P50/P95/P99 {latency(allowed, 'downstream_latency_ms')} ms（n={len(allowed)}）。")
    identities = [Counter(r[f] for r in access if r[f]) for f in ("ip", "user_id", "device_id")]
    output.append(f"- A6–A7 独立 IP/已认证用户/设备 {len(identities[0])}/{len(identities[1])}/{len(identities[2])}，"
                  f"单 IP/单用户最大请求数 {max(identities[0].values(), default=0)}/"
                  f"{max(identities[1].values(), default=0)}。")
    limited = [r for r in access if r["decision"] == "RATE_LIMITED"]
    for (api, rule, dimension), events in sorted(group(limited, lambda r: (r["api"], r["rule_id"], r["limit_dimension"])).items()):
        total = sum(r["api"] == api for r in access)
        output.append(f"- B1–B2 {rule} / {dimension} 拒绝 {len(events)}/{total}（{pct(len(events), total)}）。")
    if not limited:
        output.append("- B1–B2 限流拒绝 0 次，拒绝率 0%。")
    dimensions = Counter(r["limit_dimension"] for r in limited)
    output.append("- B3 各维度拒绝数和占比 " + "、".join(
        f"{dim} {dimensions[dim]}（{pct(dimensions[dim], len(limited))}）" for dim in ("IP", "USER", "API", "GLOBAL")) + "。")
    for rule, dim, subject, ordinal, elapsed, threshold in hits:
        output.append(f"- B5 {rule} / {dim} {subject} 在第 {ordinal} 次到达时首次触发，"
                      f"距首次请求 {elapsed:.3f} 秒，规则阈值或桶容量 {threshold}。")
    if not hits:
        output.append("- B5 无首次限流事件。")
    index = {(r["trace_id"], r["attempt_id"]): r for r in access}
    for rule, checks in sorted(group(decisions, lambda r: r["rule_id"]).items()):
        denied = [r for r in checks if r["decision"] == "RATE_LIMITED"]
        known = [r["limit_remaining"] for r in denied if r["limit_remaining"] is not None]
        granted = [r["limit_remaining"] for r in checks if r["decision"] == "ALLOW" and r["limit_remaining"] is not None]
        if denied or granted:
            output.append(f"- B6 {rule} 拒绝样本已知余量 {len(known)}/{len(denied)}，已知余量中 0 占 "
                          f"{pct(known.count(0), len(known))}，放行最低余额 {min(granted) if granted else '无样本'}。")
    retry = [r["retry_after"] for r in client if r["status"] == 429]
    output.append(f"- B7 429 含 Retry-After {sum(retry)}/{len(retry)}（{pct(sum(retry), len(retry))}）。")
    for rule, events in sorted(group(access, lambda r: r["risk_rule"]).items()):
        access_decisions = Counter(r["decision"] for r in events)
        output.append(f"- C1 {rule or '访问决策'} " + "、".join(
            f"{kind} {access_decisions[kind]}（{pct(access_decisions[kind], len(events))}）"
            for kind in ("ALLOW", "CHALLENGE", "RISK_BLOCKED")) + "。")
    scores = [r["risk_score"] for r in access if r["risk_score"] is not None]
    if scores:
        bins = {(lo, hi): sum(lo <= score <= hi for score in scores) for lo, hi in ((0, 30), (31, 60), (61, 80), (81, 100))}
        output.append("- C2 各风险分数段 " + "、".join(f"{lo}–{hi} 分 {n} 次" for (lo, hi), n in bins.items()) + "。")
    else:
        output.append("- C2 无风险评分样本。")
    verifications = Counter(r["challenge_result"] for r in access if r["challenge_result"] in {"PASS", "FAIL"})
    output.append(f"- C3 挑战 {tally['challenge']} 次，收到回验 {sum(verifications.values())} 次，"
                  f"PASS/FAIL 为 {verifications['PASS']}/{verifications['FAIL']}，"
                  f"通过率 {pct(verifications['PASS'], sum(verifications.values()))}。")
    for metric, keys in (("C4", ("device_id", "user_id")), ("C5", ("ip", "user_id", "device_id"))):
        top = concentration(access, keys[0], keys[1:])
        output.append(f"- {metric} 前 20（{' / '.join(keys)}）"
                      + ("、".join("/".join(map(str, row)) for row in top) if top else "无") + "。")
    ua_empty = sum(not r["user_agent"] for r in access)
    ua_script = sum(r["user_agent"] in AGENTS for r in access)
    referer_empty = sum(not r["referer"] for r in access)
    output.append(f"- C6 空 UA/脚本 UA/无 Referer 为 {pct(ua_empty, len(access))}/"
                  f"{pct(ua_script, len(access))}/{pct(referer_empty, len(access))}。")
    logins = [r for r in access if r["api"] in LOGIN and r["downstream_responded"]]
    activities = group((r for r in access if r["user_id"]), lambda r: r["user_id"])
    cart_users = [events for events in activities.values() if any(r["api"] == CART for r in events)]
    cart_only = sum(all(r["api"] == CART for r in events) for events in cart_users)
    output.append(f"- C7 登录非 2xx {pct(sum(r['status'] // 100 != 2 for r in logins), len(logins))}（n={len(logins)}），"
                  f"仅观察到加购的已认证用户 {cart_only}/{len(cart_users)}。测试只发加购，无法推断真实浏览行为。")
    shown = [r for r in gaps if r[-1] or name == "T5"]
    if len(shown) > 10:
        output.extend(["", f"<details><summary>C8 规律流量明细（{len(shown)} 个对象）</summary>", ""])
    for dim, subject, n, mean, sd, flagged in shown:
        output.append(f"- C8 {dim} {subject} 有 {n} 个间隔，均值/标准差 {mean:.2f}/{sd:.2f} ms，"
                      f"规律流量标记 {'是' if flagged else '否'}。")
    if not shown:
        output.append("- C8 无达到规律流量标记条件的对象。")
    if len(shown) > 10:
        output.extend(["", "</details>", ""])
    for row in by_tag(client, access, name):
        if row["d1_false_limit_ratio"] is not None:
            output.append(f"- D1 正常组误限 {row['rate_limited']}/{row['sent']}。")
        if row["d2_block_ratio"] is not None:
            blocked = sum(row[k] for k in ("rate_limited", "risk_blocked", "challenge"))
            output.append(f"- D2 {row['test_tag']} 拦截 {blocked}/{row['sent']}（{pct(blocked, row['sent'])}）。")
    successes = sum(r["status"] // 100 == 2 for r in allowed)
    base_allowed = [r for r in baseline if r["outcome_bucket"] == "allow" and r["downstream_responded"]]
    base_success = ratio(sum(r["status"] // 100 == 2 for r in base_allowed), len(base_allowed))
    if allowed and base_success is not None:
        decline = 100 * (base_success - successes / len(allowed))
        output.append(f"- D4 放行后测试替身 2xx {successes}/{len(allowed)}，较 T1 下降 {decline:.2f} 个百分点"
                      f"{'（超过 1 个百分点）' if decline > 1 else ''}。")
    else:
        output.append("- D4 无足够放行样本与 T1 对比 2xx。")
    for rule, checks in sorted(group(decisions, lambda r: r["rule_id"]).items()):
        durations = [r["limiter_latency_ms"] for r in checks]
        p95, p99 = pctl(durations, .95), pctl(durations, .99)
        total = pctl([index[(r["trace_id"], r["attempt_id"])]["gateway_latency_ms"] for r in checks
                      if (r["trace_id"], r["attempt_id"]) in index], .99)
        results = Counter(r["limiter_result"] for r in checks)
        output.append(f"- E1–E2 {rule} 判定 P95/P99 {p95:.3f}/{p99:.3f} ms，占对应网关 P99 {pct(p99, total)}"
                      f"{'（超过 10%）' if total and p99 / total > .10 else ''}，ERROR/TIMEOUT "
                      f"{results['ERROR']}/{results['TIMEOUT']}（合计 {pct(results['ERROR'] + results['TIMEOUT'], len(checks))}）。")
    fallbacks = Counter(r["fallback_type"] for r in access if r["fallback"])
    output.append(f"- E3 降级 {sum(fallbacks.values())} 次，类型 {show_counts(fallbacks)}。组件日志中 Redis 故障 "
                  f"{sum(r['event'] == 'RATE_LIMIT_REDIS_FAILURE' for r in components)} 次。")
    downstream = [r for r in access if r["downstream_responded"]]
    for (api, service), events in sorted(group(downstream, lambda r: (r["api"], r["service"])).items()):
        base = [r for r in baseline if r["downstream_responded"] and r["service"] == service and r["api"] == api]
        errors = sum(r["status"] >= 500 for r in events)
        output.append(f"- F1–F3 {service} 下游响应 {len(events)} 次、{len(events) / seconds:.2f} QPS，"
                      f"5xx 为 {errors}/{len(events)}（{pct(errors, len(events))}），下游 P50/P95/P99 "
                      f"{latency(events, 'downstream_latency_ms')} ms，T1 为 {latency(base, 'downstream_latency_ms')} ms。")
    if not downstream:
        output.append("- F1–F3 下游响应 0 次、0 QPS，5xx 率和延迟无样本。")
    return output + [""], passing


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run_dir", type=Path, help="Scenario metadata, client JSONL, and gateway logs")
    parser.add_argument("output_dir", type=Path)
    args = parser.parse_args()
    metadata = json.loads((args.run_dir / "scenarios.json").read_text(encoding="utf-8"))
    scenarios = metadata["scenarios"]
    paths = sorted(args.run_dir.glob("gateway-access*.log*"))
    if not paths:
        parser.error("gateway JSONL logs not found")
    (access, decisions, components, recovery), duplicates = load_events(paths, metadata["run_id"])
    clients = {item["name"]: list(jsonl(args.run_dir / (item["name"] + "-client.jsonl"))) for item in scenarios}
    index = {r["trace_id"]: name for name, records in clients.items() for r in records}
    all_clients = [r for rows in clients.values() for r in rows]
    if len(index) != len(all_clients):
        raise ValueError("duplicate client trace")
    s_access = group(access, lambda r: index.get(r["trace_id"], "unknown"))
    s_decisions = group(decisions, lambda r: index.get(r["trace_id"], "unknown"))
    s_components = group(components, lambda r: index.get(r.get("trace_id"), "unknown"))
    attempt = {(r["trace_id"], r["attempt_id"]) for r in access}
    orphan = sum((r["trace_id"], r["attempt_id"]) not in attempt for r in decisions)
    checked = {(r["trace_id"], r["attempt_id"], r["rule_id"], r["limiter_result"]) for r in decisions}
    missing_checks = sum(
        bool(r["rule_id"]) and (r["trace_id"], r["attempt_id"], r["rule_id"], r["limiter_result"]) not in checked
        for r in access
    )
    failed_checks = {(r["trace_id"], r["attempt_id"], r["rule_id"]) for r in decisions if r["limiter_result"] != "OK"}
    redis_components = {(r["trace_id"], r["attempt_id"], r["rule_id"]) for r in components
                        if r["event"] == "RATE_LIMIT_REDIS_FAILURE"}
    component_diff = len(failed_checks ^ redis_components)
    unknown = len(s_access["unknown"])
    total = counts(access)
    errors = len(all_clients) - len(access)
    discrepancy = 100 * abs(errors) / len(all_clients) if all_clients else 0
    loads = Counter(r["rule_id"] for r in components if r["event"] == "RATE_LIMIT_RULE_LOAD_FAIL")
    versions = set()
    for path in sorted(args.run_dir.glob("redis-*.log")):
        for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
            if "Redis version=" in line:
                versions.add(line.split("Redis version=", 1)[1].split(",", 1)[0].strip())
    ledger = " + ".join(str(total[k]) for k in BUCKETS)
    lines = [
        "# 网关限流与防刷实测报告", "",
        f"运行标识 {metadata['run_id']}，已有 {len(scenarios)}/9 个场景记录，"
        f"实际发送覆盖 {sum(item['sent'] > 0 for item in scenarios)} 个场景。", "",
        f"客户端发送 **{len(all_clients)}** 次，网关 access **{len(access)}** 条。"
        f"总账 {len(all_clients)} = {ledger}，diff **{errors}**。"
        f"未匹配场景的 access {unknown} 条，缺少 access 的 decision {orphan} 条，"
        f"缺少末次 decision 的 access {missing_checks} 条，Redis 判定和组件记录不符 {component_diff} 条，"
        f"重复文件记录 {show_counts(duplicates)}。"
        + (f"发送与 access 差异 {discrepancy:.2f}%，超过附件的 0.1% 阈值。" if discrepancy > .1 else ""), "",
        "## 统计口径与验证边界", "",
        "- 运行真实 WebFlux 网关、Sentinel、JWT/RBAC 和两个本机 Redis。"
        f"本机 Redis 版本为 {', '.join(sorted(versions)) or '待确认'}。"
        "购物车为 HTTP 测试替身，2xx 代表测试请求成功转发，购物车持久化和真实下游容量未纳入本轮。",
        "- 等式右侧顺序为 allow、rate_limited、risk_blocked、challenge、downstream_error、gateway_error。"
        "为使终态互斥，已转发的 5xx 与下游连接或读取失败计入 downstream_error，网关本地 4xx 与 Redis 故障 503 "
        "计入 gateway_error。F 类用 downstream_responded 重新统计已收到的下游响应。",
        "- 使用 UTC 网关入口时间归属自然分钟，穿越分钟边界的响应归入口分钟。每分钟发送与网关日志通过 trace "
        "归属同一窗口，场景表同时检验实际客户端记录数和状态。CSV 平均 QPS 分母为 60 秒，场景分母为实际运行跨度。"
        "分位数用 nearest-rank，下游耗时截止响应头。C8 使用总体标准差，最少 9 个间隔且标准差 ≤10 ms 时标记规律性。",
        "- 用 trace_id 与 attempt_id 共同去重。同一 trace 的不同 HTTP 尝试保留为独立 access，重叠读取的同一事件去重。"
        "测试客户端为每次发送生成独立 trace，比对 IP、test_tag、响应状态和追踪。test_tag 仅在测试配置中采集。"
        "并发下入口时间相同的 B5 记录以客户端发送序号排序。",
        "- 网关现有购物车登录写入规则为 5 次/秒、桶容量 10、Redis Key TTL 15 秒。通用 IP 规则为 "
        "120 次/60 秒，连续 3 次超额封禁 5 分钟。Sentinel 单实例容量 200 QPS。测试将 RBAC 权限缓存 TTL 设为 5 分钟，"
        "并预置本次权限夹具。MySQL、RocketMQ 和业务事务未参与本轮。",
        "- risk_rule、risk_score、challenge_result 缺少数据来源，影响 C1 的风险规则维度、C2、C3、D3 与 T6。"
        "C1 列展示访问决策计数。IP 临时封禁返回 429，计入限流。短信手机号及领券事件没有数据来源，影响 C7。",
        "- Sentinel 不提供当前配额余量、IP 封禁命中时未读取实时窗口、购物车令牌桶无固定周期计数。"
        "这些缺失的 limit_remaining 或 current_count 不填数，B6 原样报告可测样本分母。IP 层拒绝早于鉴权，"
        "因此 user_id 为空，影响 A6/A7、B4 的用户分组、C4/C5/C8。",
        "- UA 记录脚本库特征或其他，Referer 记录有无，设备记录自报标识摘要。"
        "D4 用放行子集与 T1 比较测试替身的 2xx，F2 缺关闭限流的对照，F1 缺下游承载上限。",
        "- T4 将 100 个 IP 和 100 个用户一一对应。100×100 全组合时单 IP 会收到 5000 次/分钟，"
        "超过附件要求的单维度阈值，因此使用每 IP 每分钟 50 次的场景。",
        f"- E4 记录到规则加载异常 {sum(loads.values())} 次，规则分布 {show_counts(loads)}。"
        "本轮关闭 Nacos 动态规则，没有注入规则加载异常。", "",
    ]
    if metadata.get("resumed_after_t7"):
        lines.extend(["- T7 恢复探针结束后，T8–T9 在新启动的隔离网关和 Redis 上续跑。各场景使用独立配额对象。", ""])
    clean = not (unknown or orphan or missing_checks or component_diff)
    for scenario in scenarios:
        name = scenario["name"]
        section, passed = describe(scenario, s_access[name], clients[name], s_decisions[name], s_components[name], s_access["T1"])
        lines.extend(section)
        if name == "T7" and recovery:
            statuses = Counter(r["status"] for r in recovery)
            results = Counter(r["limiter_result"] for r in recovery)
            lines.extend([f"- 独立重连探针 HTTP 状态 {show_counts(statuses)}，限流结果 {show_counts(results)}。"
                          "探针不计入 T7 的 600 次故障流量。", ""])
        clean &= passed

    args.output_dir.mkdir(parents=True, exist_ok=True)
    (args.output_dir / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    api_rows = list(api_windows(access, index))
    if api_rows:
        write_csv(args.output_dir / "metrics_by_api.csv", list(api_rows[0]), api_rows)
    scopes = [("ALL", all_clients, access), *((item["name"], clients[item["name"]], s_access[item["name"]])
                                             for item in scenarios)]
    write_csv(args.output_dir / "top_limited.csv",
              ["scope", "dimension", "object", "total_requests", "limited_requests", "limited_ratio"],
              [row for scope, _, rows in scopes for row in top_limited(rows, scope)])
    write_csv(args.output_dir / "test_tag_summary.csv",
              ["scenario", "test_tag", "sent", *BUCKETS, "diff", "d1_false_limit_ratio", "d2_block_ratio"],
              [row for scope, requests, rows in scopes for row in by_tag(requests, rows, scope)])
    if not clean or {item["name"] for item in scenarios} != {f"T{i}" for i in range(1, 10)}:
        parser.exit(1, "Incomplete or unreconciled observations; see report.md\n")


if __name__ == "__main__":
    main()
