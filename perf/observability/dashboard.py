#!/usr/bin/env python3
"""Generates perf/observability/grafana/dashboards/triprush.json (PROJECT_PLAN 9.4 metric table, Phase 5).

Every panel maps to a 9.4 row: load, detail/price-check latency, partial and offer-state rates, price re-check
results, supplier attempts/rejections/circuit/bulkhead/pool, DB pool and cache, runtime (CPU, heap, GC, Tomcat) and
the optional-area executors. Only finite labels are used (route, operation, result, area, state).

Usage: python3 perf/observability/dashboard.py   (rewrites the JSON; commit both)
"""
import json
from pathlib import Path

OUT = Path(__file__).resolve().parent / "grafana" / "dashboards" / "triprush.json"
DS = {"type": "prometheus", "uid": "triprush-prometheus"}
DETAIL = 'uri="/stays/{stayId}/detail"'
RECHECK = 'uri="/stays/{stayId}/price-check"'
W = "$__rate_interval"

panels = []
_y = 0


def row(title):
    global _y
    panels.append({"type": "row", "title": title, "collapsed": False, "gridPos": {"h": 1, "w": 24, "x": 0, "y": _y},
                   "id": len(panels) + 1, "panels": []})
    _y += 1


def ts(title, targets, unit="short", x=0, w=12, h=8, description="", max_=None, stack=False):
    """targets: list of (expr, legend)."""
    global _y
    defaults = {"unit": unit, "custom": {"lineWidth": 1, "fillOpacity": 10 if stack else 0,
                                         "stacking": {"mode": "normal" if stack else "none"}}}
    if max_ is not None:
        defaults["max"] = max_
        defaults["min"] = 0
    panels.append({
        "type": "timeseries", "title": title, "description": description, "datasource": DS,
        "id": len(panels) + 1, "gridPos": {"h": h, "w": w, "x": x, "y": _y},
        "fieldConfig": {"defaults": defaults, "overrides": []},
        "options": {"legend": {"displayMode": "table", "placement": "bottom", "calcs": ["lastNotNull", "max"]},
                    "tooltip": {"mode": "multi", "sort": "desc"}},
        "targets": [{"datasource": DS, "expr": e, "legendFormat": l, "refId": chr(65 + i)}
                    for i, (e, l) in enumerate(targets)],
    })
    if x + w >= 24:
        _y += h


def quantiles(match):
    return [(f'histogram_quantile({q}, sum by (le) (rate(http_server_requests_seconds_bucket{{{match}}}[{W}])))',
             f"p{int(q * 100)}") for q in (0.5, 0.95, 0.99)]


row("부하와 응답 (9.4 부하 생성·상세 지연·HTTP 성공률)")
ts("요청 처리율 (route, status)",
   [(f'sum by (uri, status) (rate(http_server_requests_seconds_count{{uri=~"/stays/.*"}}[{W}]))', "{{uri}} {{status}}")],
   unit="reqps", description="서버가 완료한 요청. k6의 시작 iterations와 드롭은 k6 요약에서 따로 본다.")
ts("상세 서버 지연 p50/p95/p99", quantiles(DETAIL), unit="s", x=12,
   description="서버 처리 지연(히스토그램). 클라이언트 왕복 p95는 k6 요약이 기준이다.")
ts("상세 응답 상태 (offers × reviews)",
   [(f'sum by (offers, reviews) (rate(triprush_detail_responses_total{{result="FOUND"}}[{W}]))', "{{offers}} / {{reviews}}"),
    (f'sum by (result) (rate(triprush_detail_responses_total{{result!="FOUND"}}[{W}]))', "{{result}}")],
   unit="reqps", stack=True)
ts("부분 응답률 · 요금 상태 확인율",
   [(f'(sum(rate(triprush_detail_responses_total{{result="FOUND",offers="UNKNOWN"}}[{W}])) + '
     f'(sum(rate(triprush_detail_responses_total{{result="FOUND",offers!="UNKNOWN",reviews="UNAVAILABLE"}}[{W}])) or vector(0))) / '
     f'sum(rate(triprush_detail_responses_total{{result="FOUND"}}[{W}]))', "partial / 상세 200"),
    (f'sum(rate(triprush_detail_responses_total{{result="FOUND",offers=~"AVAILABLE|SOLD_OUT"}}[{W}])) / '
     f'sum(rate(triprush_detail_responses_total[{W}]))', "AVAILABLE+SOLD_OUT / 상세 결과")],
   unit="percentunit", x=12, max_=1,
   description="부분 응답 = offers UNKNOWN 또는 reviews UNAVAILABLE. 요금 확인율의 서버 분모는 서비스까지 온 상세 요청이고, "
               "9.4의 기준 분모(시작한 요청)는 k6 요약에서 계산한다.")

row("가격 재확인 (9.4 가격 재확인)")
ts("재확인 결과", [(f'sum by (result) (rate(triprush_price_check_results_total[{W}]))', "{{result}}")],
   unit="reqps", stack=True)
ts("재확인 서버 지연 p50/p95/p99", quantiles(RECHECK), unit="s", x=12)

row("제휴사와 복원력 (9.4 제휴사)")
ts("물리 HTTP 시도 (operation, result)",
   [(f'sum by (operation, result) (rate(triprush_supplier_http_attempts_total[{W}]))', "{{operation}} {{result}}")],
   unit="reqps", stack=True)
ts("차단·거부 (operation, reason)",
   [(f'sum by (operation, reason) (rate(triprush_supplier_resilience_rejections_total[{W}]))', "{{operation}} {{reason}}")],
   unit="reqps", x=12, stack=True)
ts("서킷 상태 (0 CLOSED, 1 OPEN, 2 HALF_OPEN)",
   [("triprush_supplier_circuit_state", "{{operation}}")], w=8, max_=2)
ts("Bulkhead 허용권", [("triprush_supplier_bulkhead_available", "available"), ("triprush_supplier_bulkhead_max", "max")],
   x=8, w=8)
ts("제휴사 HTTP 풀", [("triprush_supplier_http_pool", "{{state}}")], x=16, w=8)

row("DB와 캐시 (9.4 DB·캐시)")
ts("HikariCP 연결", [("hikaricp_connections_active", "active"), ("hikaricp_connections_idle", "idle"),
                    ("hikaricp_connections_pending", "pending"), ("hikaricp_connections_max", "max")], w=8)
ts("상세 캐시 hit rate",
   [(f'sum(rate(cache_gets_total{{cache="stayDetail",result="hit"}}[{W}])) / sum(rate(cache_gets_total{{cache="stayDetail"}}[{W}]))',
     "hit/(hit+miss)")], unit="percentunit", x=8, w=8, max_=1, description="캐시 OFF 비교군에서는 값이 없다.")
ts("캐시 로딩·eviction",
   [(f'sum by (result) (rate(triprush_catalog_stay_loads_total[{W}]))', "load {{result}}"),
    (f'sum(rate(cache_evictions_total{{cache="stayDetail"}}[{W}]))', "eviction"),
    ("triprush_catalog_stay_loads_inflight", "loading in flight")], x=16, w=8)

row("런타임과 실행 자원 (9.4 런타임·자원, 예산과 정리)")
ts("CPU (프로세스·시스템, 컨테이너 CPU 기준 정규화)",
   [("process_cpu_usage", "process"), ("system_cpu_usage", "system")], unit="percentunit", w=8, max_=1)
ts("JVM Heap", [('sum(jvm_memory_used_bytes{area="heap"})', "used"), ('sum(jvm_memory_max_bytes{area="heap"})', "max")],
   unit="bytes", x=8, w=8)
ts("GC 정지 (초/초, 횟수/초)",
   [(f'sum(rate(jvm_gc_pause_seconds_sum[{W}]))', "pause s/s"), (f'sum(rate(jvm_gc_pause_seconds_count[{W}]))', "pauses/s")],
   x=16, w=8)
ts("Tomcat 스레드", [("tomcat_threads_busy_threads", "busy"), ("tomcat_threads_current_threads", "current"),
                    ("tomcat_threads_config_max_threads", "max"), ("jvm_threads_live_threads", "JVM live")], w=8)
ts("선택 영역 Executor (병렬 비교군)",
   [("executor_active_threads", "{{name}} active"), ("executor_queued_tasks", "{{name}} queued")], x=8, w=8,
   description="비교군 5(cg5)에서만 값이 있다.")
ts("선택 영역 결과 (area, result)",
   [(f'sum by (area, result) (rate(triprush_detail_lookups_total[{W}]))', "{{area}} {{result}}")], x=16, w=8,
   unit="reqps", description="비교군 5(cg5)에서만 값이 있다.")

dashboard = {
    "uid": "triprush-phase5", "title": "TripRush — 상세·재확인 성능과 복원력", "editable": False,
    "schemaVersion": 39, "version": 1, "refresh": "5s", "time": {"from": "now-15m", "to": "now"},
    "timezone": "browser", "tags": ["triprush", "phase5"], "panels": panels, "templating": {"list": []},
    "annotations": {"list": []},
}
OUT.write_text(json.dumps(dashboard, indent=2, ensure_ascii=False) + "\n")
print(f"{OUT} ({sum(1 for p in panels if p['type'] == 'timeseries')} panels)")
