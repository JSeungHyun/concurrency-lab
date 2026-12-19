package lab.coupon.async;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 비동기 방식(redis-stream, rabbitmq)의 컨슈머가 같이 쓰는 DB 기록기.
 * 컨슈머는 큐에서 꺼낸 메시지를 여기에 넘기기만 하고, 주기적으로 모아서 한 번에 DB 에 쓴다.
 *
 * 큐에 '처리 완료'를 알리는 시점은 coupon.async-ack 으로 고른다.
 *  - after-write (기본): DB 에 쓴 뒤에 알린다. 쓰기 전에 앱이 죽거나 쓰기가 실패해도
 *    메시지가 큐에 남아 있어 다시 전달된다. INSERT 와 발급 수량 UPDATE 는 한 트랜잭션이다.
 *  - on-receive: 큐에서 꺼내자마자 알린다. 쓰기 전에 앱이 죽거나 쓰기가 실패하면 그 메시지는 사라진다.
 *    3편의 처리량 측정에 쓴 방식이고, 유실 비교 실험을 위해 남겨 둔다.
 *
 * 같은 메시지가 두 번 전달돼도 UNIQUE(coupon_id,user_id) 와 INSERT IGNORE 로 한 번만 기록되고,
 * 발급 수량은 실제로 INSERT 된 행 수만큼만 올린다.
 */
@Component
public class IssuePersister {

    /** 큐에 '처리 완료'를 알리는 동작. handles 는 컨슈머가 enqueue 때 넘긴 값(레코드 ID, 배달 번호 등)이다. */
    @FunctionalInterface
    public interface Acker {
        void ack(List<Object> handles);
    }

    private record Entry(IssueMessage message, Acker acker, Object handle) {
    }

    private static final Logger log = LoggerFactory.getLogger(IssuePersister.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final int batchSize;
    private final boolean ackAfterWrite;
    private final ConcurrentLinkedQueue<Entry> buffer = new ConcurrentLinkedQueue<>();

    public IssuePersister(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                          @Value("${coupon.async-batch-size:200}") int batchSize,
                          @Value("${coupon.async-ack:after-write}") String ackMode) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.batchSize = batchSize;
        this.ackAfterWrite = !"on-receive".equals(ackMode);
        log.info("async ack mode: {}", ackAfterWrite ? "after-write" : "on-receive");
    }

    public boolean ackAfterWrite() {
        return ackAfterWrite;
    }

    /** on-receive 용: 컨슈머가 이미 처리 완료를 알린 메시지. */
    public void enqueue(IssueMessage message) {
        buffer.add(new Entry(message, null, null));
    }

    /** after-write 용: DB 에 쓴 뒤 acker 로 처리 완료를 알린다. */
    public void enqueue(IssueMessage message, Acker acker, Object handle) {
        buffer.add(new Entry(message, acker, handle));
    }

    @Scheduled(fixedDelayString = "${coupon.async-flush-ms:50}")
    public void flush() {
        List<Entry> batch = new ArrayList<>();
        Entry entry;
        while ((entry = buffer.poll()) != null) {
            batch.add(entry);
        }
        if (batch.isEmpty()) {
            return;
        }
        if (!ackAfterWrite) {
            // 이미 처리 완료를 알린 메시지다. 여기서 실패하면 다시 받을 방법이 없다.
            write(batch);
            return;
        }
        try {
            tx.executeWithoutResult(status -> write(batch));
        } catch (RuntimeException e) {
            // 버리지 않고 다음 주기에 다시 쓴다. 큐에는 아직 처리 완료를 알리지 않았다.
            buffer.addAll(batch);
            log.warn("write failed, {} messages kept for retry: {}", batch.size(), e.toString());
            return;
        }
        acknowledge(batch);
    }

    /** 쿠폰별로 묶어 다중행 INSERT IGNORE 를 실행하고, 실제로 INSERT 된 건수만큼 발급 수량을 올린다. */
    private void write(List<Entry> batch) {
        Map<Long, List<Long>> byCoupon = new LinkedHashMap<>();
        for (Entry e : batch) {
            byCoupon.computeIfAbsent(e.message().couponId(), k -> new ArrayList<>()).add(e.message().userId());
        }
        for (Map.Entry<Long, List<Long>> group : byCoupon.entrySet()) {
            long couponId = group.getKey();
            List<Long> userIds = group.getValue();
            int inserted = 0;
            for (int from = 0; from < userIds.size(); from += batchSize) {
                int to = Math.min(from + batchSize, userIds.size());
                inserted += insertIgnore(couponId, userIds.subList(from, to));
            }
            if (inserted > 0) {
                jdbc.update("update coupon set issued_quantity = issued_quantity + ? where id = ?",
                        inserted, couponId);
            }
        }
    }

    /** 반환값은 실제로 INSERT 된(중복이 아닌) 행 수. */
    private int insertIgnore(long couponId, List<Long> userIds) {
        StringBuilder sql = new StringBuilder("insert ignore into coupon_issue (coupon_id, user_id, issued_at) values ");
        Object[] args = new Object[userIds.size() * 3];
        Timestamp now = Timestamp.from(Instant.now());
        for (int i = 0; i < userIds.size(); i++) {
            sql.append(i == 0 ? "(?, ?, ?)" : ", (?, ?, ?)");
            args[i * 3] = couponId;
            args[i * 3 + 1] = userIds.get(i);
            args[i * 3 + 2] = now;
        }
        return jdbc.update(sql.toString(), args);
    }

    private void acknowledge(List<Entry> batch) {
        Map<Acker, List<Object>> byAcker = new LinkedHashMap<>();
        for (Entry e : batch) {
            if (e.acker() != null) {
                byAcker.computeIfAbsent(e.acker(), k -> new ArrayList<>()).add(e.handle());
            }
        }
        byAcker.forEach((acker, handles) -> {
            try {
                acker.ack(handles);
            } catch (RuntimeException e) {
                // 알리지 못한 메시지는 큐가 다시 전달하고, INSERT IGNORE 가 중복을 걸러 낸다.
                log.warn("ack failed for {} messages: {}", handles.size(), e.toString());
            }
        });
    }
}
