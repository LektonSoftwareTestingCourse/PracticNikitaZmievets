"""Run from the repository root. Only smp8 volumes are reset."""
import argparse
import base64
from collections import Counter
import json
import math
from pathlib import Path
import re
import subprocess
import time
from urllib.parse import urlencode
from urllib.request import Request, urlopen

OUTPUT = Path("output/target/practice-8")
DC = "docker compose -p smp8 -f docker-compose.yaml -f docs/practice-8/compose.yml --profile observability".split()
SIM = "http://127.0.0.1:18085/api/simulator/terminal/"
ENV = dict(line.split("=", 1) for line in Path(".env").read_text(encoding="utf-8").splitlines()
           if "=" in line and not line.startswith("#"))


def fetch(url, body=None, headers=None):
    data = None if body is None else json.dumps(body).encode()
    req = Request(url, data, {"Content-Type": "application/json", **(headers or {})})
    with urlopen(req, timeout=15) as result:
        return json.loads(result.read() or b"null")


def queues():
    auth = ENV.get("RABBITMQ_USER", "smp") + ":" + ENV.get("RABBITMQ_PASSWORD", "smp")
    rows = fetch("http://127.0.0.1:25673/api/queues", headers={
        "Authorization": "Basic " + base64.b64encode(auth.encode()).decode()})
    return {entry["name"]: entry["messages"] for entry in rows if "messages" in entry}


def prom(query, end):
    params = urlencode({"query": query, "time": end})
    rows = fetch("http://127.0.0.1:19090/api/v1/query?" + params)["data"]["result"]
    return float(rows[0]["value"][1]) if rows else float("nan")


def compose(*args):
    return subprocess.check_output(DC + list(args), encoding="utf-8", errors="replace")


def samples(logs, start):
    rows = []
    for stamp, terminal, stan, code, ns in re.findall(
            r"SMP_SAMPLE (\d+) (TERM\d{4}) (\d{6}) (\S+) (\d+)", logs):
        offset = int(stamp) / 1000 - start
        if 0 <= offset < 300:
            rows.append((offset, terminal, stan, code, int(ns) / 1e9))
    return rows


def report(rows, trace, depths, metrics, start):
    n = len(rows)
    if not n:
        raise RuntimeError("No SMP_SAMPLE rows, check simulator logs and LOGGING_LEVEL_SMP_TIMINGS")
    counts = Counter(r[3] for r in rows)
    errors = 100 * (n - counts["00"]) / n
    unique = len({r[2] for r in rows})
    matched = sum(trace[t + ":" + s] == 1 for _, t, s, _, _ in rows)
    p95 = sorted(r[4] for r in rows)[math.ceil(.95 * n) - 1]
    per_min = [sum(i * 60 <= r[0] < (i + 1) * 60 for r in rows) / 60 for i in range(5)]
    server, rate, cpu, pending = metrics
    history = {q: [d.get(q) for _, d in depths] for q in sorted(set().union(*(d for _, d in depths)))}
    stable = bool(history) and all(None not in v and v[-1] == 0 for v in history.values())
    def verdict(ok):
        return "PASS" if ok else "требует разбора"
    result = f"""
Окно UTC {time.strftime('%Y-%m-%d %H:%M:%S', time.gmtime(start))} — {time.strftime('%H:%M:%S', time.gmtime(start+300))}. Запросов {n}, уникальных STAN {unique}. Допуск по выборке — {verdict(n >= 500 and n == unique)}.

| Показатель | Порог | Измерение | Вывод |
|---|---|---|---|
| p95 | < 2 с | клиент {p95:.4f} с, Gateway {server:.4f} с | {verdict(max(p95,server) < 2 and math.isfinite(server))} |
| Ошибки | < 1% | {n-counts['00']} из {n} ({errors:.3f}%) | {verdict(errors < 1)} |
| Поток | 5 TPS | клиент {n/300:.3f}, Prometheus {rate:.3f} | {verdict(all(round(v,1)==5 for v in per_min) and round(rate,1)==5)} |
| Доставка | одна запись на запрос, нет накопления | {matched}/{n} через 15 с после stop, очереди пусты в конце — {stable} | {verdict(stable and matched==n)} |

Коды {dict(counts)}. TPS по минутам {', '.join(f'{v:.3f}' for v in per_min)}. Поток сравниваем с целью с точностью до 0,1 TPS по каждой минуте и в среднем на сервере.

Максимум process_cpu_usage среди сервисов {cpu*100:.2f}%, ожидающих соединение Hikari {pending:g}. nan означает отсутствие серии. [Замеры очередей и клиента](measurements.json).

"""
    if errors >= 1:
        result += "Доля отказов выше допуска. Разделить бизнес-отказы по кодам и ошибки транспорта ERROR до вывода о перегрузке.\n"
    if min(per_min) < 4.95:
        result += f"Минимум на минуте {per_min.index(min(per_min))+1}. Сопоставить пропуски отправки с circuit breaker симулятора и временем ответа Gateway.\n"
    if not stable or matched != n:
        result += "Доставка не подтверждена. Сопоставить недостающие ключи с Ready и Unacked, проверить ошибки записи Logger.\n"
    if pending > 0:
        result += "Были ожидания соединений. Для проверки влияния пула сопоставить пики pending с задержкой по времени.\n"
    if server >= 2 or p95 >= 2:
        result += "Порог задержки нарушен. Сравнить p95 Gateway, Switch и Authorization в том же окне для локализации.\n"
    path = OUTPUT / "load-report.md"
    path.write_text("## Результаты\n" + result.rstrip() + "\n", encoding="utf-8")
    print(path)
    print(result)


def wait_ready(timeout=420):
    expected = json.loads(compose("config", "--format", "json"))["services"]
    deadline = time.monotonic() + timeout
    last = None
    while True:
        raw = compose("ps", "--all", "--format", "json").strip()
        rows = json.loads(raw) if raw.startswith("[") else [json.loads(line) for line in raw.splitlines()]
        states = {}
        for row in rows:
            name = row["Service"]
            status = row["State"]
            if status == "running":
                status = row.get("Health") or ("starting" if expected.get(name, {}).get("healthcheck") else "running")
            states[name] = status
        pending = {name: states.get(name, "missing") for name in sorted(expected)
                   if states.get(name) not in ("running", "healthy")}
        if not pending:
            return
        if pending != last:
            print("Waiting:", pending, flush=True)
            last = pending
        if time.monotonic() >= deadline:
            for name in pending:
                subprocess.run(DC + ["logs", "--no-color", "--tail", "60", name])
            raise SystemExit("Services not ready. Load was not started.")
        time.sleep(5)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--resume", action="store_true", help="Reuse a clean stack after interrupted startup")
    args = parser.parse_args()
    OUTPUT.mkdir(parents=True, exist_ok=True)
    if args.resume:
        subprocess.run(DC + ["up", "-d", "--no-recreate", "--no-build"], check=True)
    else:
        subprocess.run(DC + ["down", "-v"], check=True)
        subprocess.run(DC + ["up", "-d", "--build"], check=True)
    wait_ready()
    if args.resume:
        count = compose("exec", "-T", "postgres", "sh", "-c",
                        'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -At -c "$1"', "sh",
                        "select (select count(*) from cards) + (select count(*) from transactions)")
        if count.strip() != "0":
            raise SystemExit("Existing cards or transactions detected. Resume requires a clean stack.")
    queues()
    fetch("http://127.0.0.1:19090/api/v1/status/buildinfo")
    cards = set()
    for _ in range(50):
        card = fetch("http://127.0.0.1:18080/api/cards", dict(bin="400000", cardholderName="SMOKE TEST",
                     currencyCode="643", initialBalance=10**10, dailyLimit=10**10, monthlyLimit=10**10))
        cards.add(card["pan"])
    if len(cards) != 50:
        raise RuntimeError("Expected 50 distinct cards")
    print("Warmup 60 s, then 300 s at 5 TPS. Open Grafana and RabbitMQ.")
    depths = []
    fetch(SIM + "start-continuous", {"tps": 5, "transactionType": "NORMAL"})
    try:
        start = time.time() + 60
        for offset in range(0, 300, 15):
            time.sleep(max(0, start + offset - time.time()))
            depths.append((offset, queues()))
            print(offset, depths[-1][1], flush=True)
        time.sleep(max(0, start + 300 - time.time()))
    finally:
        fetch(SIM + "stop", {})
    time.sleep(15)
    depths.append((315, queues()))
    rows = samples(compose("logs", "--no-color", "terminal-simulator"), start)
    sql = "select terminal_id || ':' || stan from transactions"
    keys = compose("exec", "-T", "postgres", "sh", "-c",
                   'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -At -c "$1"', "sh", sql)
    trace = Counter(keys.splitlines())
    data = dict(start=start, queues=depths, samples=rows,
                journal={f"{t}:{s}": trace[f"{t}:{s}"] for _, t, s, _, _ in rows})
    path = OUTPUT / "measurements.json"
    path.write_text(json.dumps(data, indent=1) + "\n", encoding="utf-8")
    selector = '{job="gateway",method="POST"}[5m]'
    metrics = [prom(q, start + 300) for q in [
        "histogram_quantile(0.95,sum by(le)(rate(http_server_requests_seconds_bucket" + selector + ")))",
        "sum(rate(http_server_requests_seconds_count" + selector + "))",
        "max(max_over_time(process_cpu_usage[5m]))",
        "max(max_over_time(hikaricp_connections_pending[5m]))"]]
    data["prometheus"] = dict(zip(("p95_seconds", "tps", "cpu", "pending"),
                                  (v if math.isfinite(v) else None for v in metrics)))
    path.write_text(json.dumps(data, indent=1) + "\n", encoding="utf-8")
    report(rows, trace, depths, metrics, start)


if __name__ == "__main__":
    main()
