# 응답은 발급 성공인데 DB 에는 기록되지 않는 경우가 생기는지 확인하는 실험.
# 부하 도중 앱(또는 MySQL) 컨테이너를 강제 종료했다가 다시 띄운 뒤,
# '발급 성공 응답을 받은 사용자'와 'DB 에 기록된 사용자'를 비교한다.
#
#   python scripts/crash-test.py --strategy redis-stream --ack after-write --fault app --trials 3
#   python scripts/crash-test.py --strategy rabbitmq --ack on-receive --fault db
#
# --ack 을 주면 그 설정(ASYNC_ACK)으로 앱 컨테이너를 다시 만든다. 이미지는 다시 빌드하지 않는다.
# 결과는 results/crash-<세션>.json 에 한 줄씩 쌓인다. 외부 패키지 없음.
import argparse, datetime, http.client, itertools, json, os, subprocess, sys, threading, time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RESULTS = os.path.join(ROOT, "results")
HOST, PORT = "localhost", 8080


def docker(*args, env=None, check=True):
    r = subprocess.run(["docker", *args], cwd=ROOT, env=env, capture_output=True, text=True)
    if check and r.returncode != 0:
        sys.exit(f"docker {' '.join(args)} failed: {r.stderr.strip()}")
    return r.stdout


def api(method, path, body=None, timeout=5):
    conn = http.client.HTTPConnection(HOST, PORT, timeout=timeout)
    try:
        payload = json.dumps(body) if body is not None else None
        conn.request(method, path, body=payload, headers={"Content-Type": "application/json"})
        resp = conn.getresponse()
        text = resp.read().decode("utf-8")
        return resp.status, (json.loads(text) if text else None)
    finally:
        conn.close()


def wait_until(check, timeout, what):
    start = time.monotonic()
    while time.monotonic() - start < timeout:
        try:
            if check():
                return time.monotonic() - start
        except Exception:
            pass
        time.sleep(0.5)
    sys.exit(f"timeout waiting for {what}")


def app_ready():
    return api("GET", "/api/strategies")[0] == 200


def mysql(sql):
    out = docker("compose", "exec", "-T", "mysql", "mysql", "-ulab", "-plab", "-N", "-B", "coupon", "-e", sql)
    return [line for line in out.splitlines() if line.strip()]


def redis(*args):
    out = docker("compose", "exec", "-T", "redis", "redis-cli", *args)
    return [line.strip() for line in out.splitlines() if line.strip()]


class Load:
    """사용자 ID 를 1부터 하나씩 써서 발급을 요청하고, 사용자별 응답 결과를 기록한다."""

    def __init__(self, coupon_id, strategy, threads, max_requests):
        self.path = f"/api/coupons/{coupon_id}/issue?strategy={strategy}"
        self.max_requests = max_requests
        self.ok, self.rejected, self.no_response = [], [], []   # list.append 는 스레드 안전
        self.stop = threading.Event()
        self._ids = itertools.count(1)
        self._lock = threading.Lock()
        self._threads = [threading.Thread(target=self._run, daemon=True) for _ in range(threads)]

    def start(self):
        for t in self._threads:
            t.start()

    def join(self):
        for t in self._threads:
            t.join(timeout=30)

    def _next_id(self):
        with self._lock:
            uid = next(self._ids)
        return uid if uid <= self.max_requests else None

    def _run(self):
        conn = http.client.HTTPConnection(HOST, PORT, timeout=10)
        while not self.stop.is_set():
            uid = self._next_id()
            if uid is None:
                return
            try:
                conn.request("POST", self.path, body=json.dumps({"userId": uid}),
                             headers={"Content-Type": "application/json"})
                resp = conn.getresponse()
                resp.read()
                (self.ok if resp.status == 200 else self.rejected).append(uid)
            except Exception:
                self.no_response.append(uid)
                conn.close()
                conn = http.client.HTTPConnection(HOST, PORT, timeout=10)
        conn.close()


def settle(coupon_id, stable_sec, timeout=180):
    """DB 기록이 더 늘지 않을 때까지 기다린다. Redis 에서 통과한 건수와 같아지면 바로 끝낸다."""
    start = time.monotonic()
    last, last_change = -1, time.monotonic()
    while time.monotonic() - start < timeout:
        try:
            status, body = api("GET", f"/api/coupons/{coupon_id}/async-status")
        except Exception:
            status, body = 0, None
        if status == 200:
            if body["lag"] == 0:
                break
            if body["persisted"] != last:
                last, last_change = body["persisted"], time.monotonic()
            elif time.monotonic() - last_change >= stable_sec:
                break
        else:
            last_change = time.monotonic()
        time.sleep(0.5)
    return time.monotonic() - start


def run_trial(args, trial):
    status, body = api("POST", "/api/coupons", {"name": f"crash-{args.session}-{trial}", "totalQuantity": args.quantity})
    if status != 201:
        sys.exit(f"coupon create failed: {status}")
    coupon_id = body["id"]
    target = "app" if args.fault == "app" else "mysql"
    target_id = docker("compose", "ps", "-a", "-q", target).strip()

    load = Load(coupon_id, args.strategy, args.threads, args.quantity)
    started = time.monotonic()
    load.start()
    while len(load.ok) < args.kill_after and any(t.is_alive() for t in load._threads):
        time.sleep(0.002)
    ok_before_fault = len(load.ok)
    kill_at = time.monotonic() - started
    docker("kill", target_id)
    if args.fault == "db":
        time.sleep(args.outage)     # DB 가 내려간 동안에도 요청은 계속 보낸다
    load.stop.set()
    load.join()
    load_sec = time.monotonic() - started

    docker("start", target_id)
    restart_sec = wait_until(app_ready, 180, "app") if args.fault == "app" else \
        wait_until(lambda: api("GET", f"/api/coupons/{coupon_id}")[0] == 200, 180, "mysql")
    settle_sec = settle(coupon_id, args.settle)

    ok = set(load.ok)
    in_db = {int(x) for x in mysql(f"select user_id from coupon_issue where coupon_id = {coupon_id}")}
    counter = int(mysql(f"select issued_quantity from coupon where id = {coupon_id}")[0])
    in_redis = {int(x) for x in redis("smembers", f"coupon:{coupon_id}:users")}

    result = {
        "session": args.session, "strategy": args.strategy, "ack": args.ack, "fault": args.fault, "trial": trial,
        "couponId": coupon_id, "threads": args.threads,
        "okResponses": len(ok),                         # 발급 성공 응답을 받은 사용자
        "okBeforeFault": ok_before_fault,               # 그중 장애를 내기 전에 받은 수
        "rejected": len(load.rejected), "noResponse": len(load.no_response),
        "dbRows": len(in_db),
        "okButNotInDb": len(ok - in_db),                # 응답은 성공인데 DB 에 없는 사용자
        "inDbWithoutOk": len(in_db - ok),               # 성공 응답은 못 받았는데 DB 에 기록된 사용자
        "redisPassed": len(in_redis),                   # Redis 판정을 통과한 사용자
        "redisPassedNotInDb": len(in_redis - in_db),
        "counter": counter, "counterMatchesRows": counter == len(in_db),
        "faultAtSec": round(kill_at, 2), "loadSec": round(load_sec, 2),
        "restartSec": round(restart_sec, 1), "settleSec": round(settle_sec, 1),
    }
    os.makedirs(RESULTS, exist_ok=True)
    with open(os.path.join(RESULTS, f"crash-{args.session}.json"), "a", encoding="utf-8") as f:
        f.write(json.dumps(result, ensure_ascii=False) + "\n")
    print(json.dumps(result, ensure_ascii=False), flush=True)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--strategy", required=True, choices=["redis-stream", "rabbitmq"])
    p.add_argument("--ack", choices=["after-write", "on-receive"], default="after-write")
    p.add_argument("--fault", choices=["app", "db"], default="app")
    p.add_argument("--trials", type=int, default=3)
    p.add_argument("--threads", type=int, default=100)
    p.add_argument("--quantity", type=int, default=30000)
    p.add_argument("--kill-after", type=int, default=5000, help="성공 응답이 이만큼 쌓이면 장애를 낸다")
    p.add_argument("--outage", type=float, default=3.0, help="fault=db 일 때 DB 를 내려 둔 채 부하를 계속 주는 시간(초)")
    p.add_argument("--settle", type=float, default=10.0, help="DB 기록 수가 이 시간(초) 동안 그대로면 끝난 것으로 본다")
    p.add_argument("--session", default=datetime.datetime.now().strftime("%Y%m%d-%H%M%S"))
    args = p.parse_args()

    env = dict(os.environ, ASYNC_ACK=args.ack)
    docker("compose", "up", "-d", "app", env=env)
    wait_until(app_ready, 180, "app")
    for trial in range(1, args.trials + 1):
        run_trial(args, trial)


if __name__ == "__main__":
    main()
