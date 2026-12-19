# concurrency-lab

선착순 쿠폰 발급을 소재로 **동시성 제어 방식을 하나씩 도입하며** 정합성과 성능이 어떻게 변하는지 부하테스트로 비교하는 실험실.

결과는 velog 에 글 3편으로 정리했다.

- [1편](https://velog.io/@seung0_o/%EB%8F%99%EC%8B%9C%EC%84%B1-%ED%85%8C%EC%8A%A4%ED%8A%B8-%EB%A0%88%EB%94%94%EC%8A%A4-%EB%B9%84%EA%B4%80%EC%A0%81-%EB%82%99%EA%B4%80%EC%A0%81-LOCK-%EB%93%B1-%EB%B0%A9%EB%B2%95%EB%B3%84-%EB%B9%84%EA%B5%90): 매진 요청이 대부분일 때 (쿠폰 100장, 요청 3,000건)
- [2편](https://velog.io/@seung0_o/%EB%8F%99%EC%8B%9C%EC%84%B1-%ED%85%8C%EC%8A%A4%ED%8A%B8-%EC%9E%AC%EA%B3%A0%EA%B0%80-%EC%B6%A9%EB%B6%84%ED%95%A0-%EB%95%8C%EC%99%80-%EC%9E%AC%EA%B3%A0-%EB%B6%84%ED%95%A0): 재고가 충분해서 모든 요청이 DB 쓰기까지 갈 때 (쿠폰 3,000장, 요청 3,000건)
- [3편](https://velog.io/@seung0_o/%EB%8F%99%EC%8B%9C%EC%84%B1-%ED%85%8C%EC%8A%A4%ED%8A%B8-%EC%93%B0%EA%B8%B0%EB%A5%BC-%ED%81%90%EB%A1%9C-%EB%B9%BC%EB%A9%B4-%EC%9E%AC%EA%B3%A0-%EB%B6%84%ED%95%A0%EB%B3%B4%EB%8B%A4-%EB%B9%A8%EB%9D%BC%EC%A7%88%EA%B9%8C): Redis 에서 재고를 판정하고 DB 기록은 큐에 넣어 나중에 처리할 때. 응답은 성공인데 DB 에 기록되지 않는 경우를 강제 종료 실험으로 확인

## 구성

| 서비스 | 역할 | 호스트 포트 |
|---|---|---|
| app | Spring Boot 3.5 / Java 21 쿠폰 API (CPU 2, 메모리 1g 제한) | 8080 |
| mysql | MySQL 8.4 | 13306 (`MYSQL_PORT`) |
| redis | Redis 7.4 (Redisson 락, Lua 예약, 재고 차감, Streams) | 16379 (`REDIS_PORT`) |
| rabbitmq | RabbitMQ 3.13 (비동기 기록 큐). 관리 화면 http://localhost:15673 | 15672 (`RABBIT_PORT`), 15673 (`RABBIT_UI_PORT`) |
| influxdb | k6 지표 저장 | 8086 |
| grafana | 대시보드 http://localhost:3000 (로그인 없음) | 3000 |
| k6 | 부하 발생기. `profiles: k6` 라 필요할 때만 실행 | - |

## 실행

```powershell
docker compose up -d --build

# 전략 하나
docker compose run --rm -e STRATEGY=pessimistic k6 run --quiet /scripts/issue.js

# 전체 전략을 같은 조건으로 돌리고 비교표 생성
.\scripts\run-all.ps1
.\scripts\run-all.ps1 -Strategies naive,optimistic -Quantity 1000 -Requests 5000 -Vus 300 -Repeat 3

# 기존 결과로 비교표만 다시 생성
.\scripts\compare.ps1 -Session 20261025-223550

# 3편: 비동기 기록 전략을 재고 충분·매진 조건에서 3회씩 측정
.\scripts\part3.ps1
.\scripts\part3.ps1 -Ack on-receive

# 강제 종료 실험: 부하 도중 앱 또는 MySQL 컨테이너를 강제 종료하고, 성공 응답과 DB 기록을 비교
python scripts/crash-test.py --strategy redis-stream --ack after-write --fault app --trials 3

# 전략별 동시성 JUnit 테스트 (compose 네트워크 안에서 실행)
.\scripts\qa.ps1
```

k6 환경 변수: `STRATEGY`, `QUANTITY`(쿠폰 수량, 100), `REQUESTS`(총 요청, 3000), `VUS`(동시 사용자, 200), `RUN_ID`, `SCENARIO`(기본 `burst`), `DRAIN`(`1` 이면 부하가 끝난 뒤 DB 기록이 모두 끝날 때까지 기다렸다가 정합성을 판정).
앱 튜닝 변수(`.env` 또는 셸): `DB_POOL_SIZE`, `TOMCAT_MAX_THREADS`, `VIRTUAL_THREADS`, `STOCK_SLOTS`, `APP_CPUS`, `JAVA_OPTS`, `ASYNC_BATCH_SIZE`(200), `ASYNC_FLUSH_MS`(50), `ASYNC_ACK`(`after-write` 기본 / `on-receive`).

## 전략

| strategy | 단계 | 방식 | 핵심 코드 |
|---|---|---|---|
| `naive` | 0 | 제어 없음 (읽고-검사하고-쓰기) | `IssueWriter.issueReadCheckWrite` |
| `synchronized` | 1 | JVM 모니터 락 | `SynchronizedIssuer` |
| `pessimistic` | 2 | `SELECT ... FOR UPDATE` | `IssueWriter.issueWithRowLock` |
| `optimistic` | 3 | `@Version` + 재시도 | `OptimisticLockIssuer` |
| `atomic-update` | 4 | `UPDATE ... WHERE issued < total` | `IssueWriter.issueWithConditionalUpdate` |
| `db-fastreject` | 4-1 | 조건부 UPDATE + 매진 플래그. 한 번 매진을 확인하면 앱 메모리에 적어 두고 이후 요청은 DB 전에 거절 | `FastRejectIssuer` |
| `redisson-lock` | 5 | Redis 분산 락 | `RedissonLockIssuer` |
| `redis-lua` | 6 | Redis Lua 로 예약 후 DB 기록 | `RedisLuaIssuer` |
| `stock-shard` | 7 | 재고를 N개 슬롯 행으로 나눠 조건부 UPDATE (`STOCK_SLOTS`, 기본 10) | `StockShardIssuer` |
| `redis-decr` | 8 | Redis 에서 재고 판정(Lua: 중복 확인 + `DECR`) 후 DB 에 바로 기록. 비동기 전략과 비교하는 기준 | `RedisDecrIssuer`, `RedisStockReserver` |
| `redis-stream` | 9 | 같은 판정 후 Redis Streams 에 넣고 바로 응답. 컨슈머가 모아서 DB 에 기록 | `RedisStreamIssuer`, `StreamConsumer` |
| `rabbitmq` | 10 | 같은 판정 후 RabbitMQ 에 넣고 바로 응답. 컨슈머가 모아서 DB 에 기록 | `RabbitIssuer`, `RabbitConsumer` |

비동기 기록(`redis-stream`, `rabbitmq`)은 `IssuePersister` 가 담당한다.

- 0.05초(`ASYNC_FLUSH_MS`)마다 쌓인 메시지를 쿠폰별로 묶어 `INSERT IGNORE` 를 실행하고, 실제로 들어간 건수만큼 발급 수량을 올린다.
- `(coupon_id, user_id)` 유니크 키와 `INSERT IGNORE` 로 같은 메시지를 두 번 받아도 한 건만 기록된다.
- 큐에 처리 완료를 알리는 시점은 `ASYNC_ACK` 로 고른다.
  - `after-write`(기본): `INSERT IGNORE` 와 수량 UPDATE 를 한 트랜잭션으로 커밋한 뒤 알린다. 쓰기가 실패하면 다음 주기에 다시 시도하고, 앱이 재시작되면 Streams 의 미처리 메시지를 다시 읽는다.
  - `on-receive`: 큐에서 꺼내자마자 알린다(3편 처음 구현). 쓰기 전에 앱이 죽으면 그 메시지는 사라진다.

## API

- `POST /api/coupons` `{"name":"x","totalQuantity":100}` → `{"id":1}`
- `POST /api/coupons/{id}/issue?strategy=naive` `{"userId":1}` → 200 `ISSUED` / 409 `SOLD_OUT`·`DUPLICATE` / 503 `LOCK_TIMEOUT`·`RETRY_EXHAUSTED`
- `GET /api/coupons/{id}` → 수량, 카운터, 실제 발급 행 수, `overIssued`, `counterMatchesRows`
- `GET /api/coupons/{id}/async-status` → `reserved`(Redis 에서 빠진 재고), `persisted`(DB 행 수), `lag`(아직 DB 에 없는 건수)
- `GET /api/strategies`, `GET /api/stats`

## 결과 기록

- 실행마다 `results/<RUN_ID>_<strategy>.json|.md` 자동 저장
- `run-all.ps1` 은 끝에 `results/comparison-<session>.md` 비교표를 만든다
- `part3.ps1` 은 `results/part3-<session>.md`, `crash-test.py` 는 `results/crash-<session>.json` 에 결과를 남긴다
- `run-all.ps1` 은 마지막에 Grafana 패널을 PNG 로 저장한다 → `results/screenshots/<RUN_ID>/` (`-NoCapture` 로 끔)
  - 전략별: `<strategy>-rps.png`, `<strategy>-latency.png`, `<strategy>-status.png`
  - 전략 비교: `compare-latency.png`, `compare-issued.png`
  - 따로 찍기: `.\scripts\capture.ps1 -RunId <RUN_ID> [-Strategy naive] [-Theme dark] [-Width 1600]`
- 블로그 게시글: `.\scripts\build-post.ps1 -Runs @{ burst = '<RUN_ID>'; write = '<RUN_ID>' }` → `results/post/<이름>/` ([docs/blog-plan.md](docs/blog-plan.md))
- `results/` 는 자동 생성물이라 git 에 올리지 않는다 (`.gitignore`)
- 정합성 판정: 실제 발급 행 ≤ 수량 **그리고** 카운터 = 실제 행 수
- 실험 기록과 글 초안은 [docs/](docs/) 에 둔다
