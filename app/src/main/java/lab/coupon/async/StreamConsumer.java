package lab.coupon.async;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.data.redis.stream.StreamMessageListenerContainer.StreamMessageListenerContainerOptions;
import org.springframework.stereotype.Component;

/**
 * redis-stream 전략의 컨슈머. 스트림에서 꺼낸 메시지를 IssuePersister 로 넘긴다.
 * 처리 완료(XACK)를 알리는 시점은 IssuePersister 의 설정(coupon.async-ack)을 따른다.
 */
@Component
public class StreamConsumer {

    public static final String STREAM = "coupon:issue:stream";
    public static final String GROUP = "persist";
    private static final String CONSUMER = "c1";

    private final RedisConnectionFactory connectionFactory;
    private final StringRedisTemplate redis;
    private final IssuePersister persister;
    // 같은 객체여야 IssuePersister 가 한 번에 모아서 알릴 수 있다.
    private final IssuePersister.Acker acker = this::ack;
    private StreamMessageListenerContainer<String, MapRecord<String, String, String>> container;

    public StreamConsumer(RedisConnectionFactory connectionFactory, StringRedisTemplate redis,
                          IssuePersister persister) {
        this.connectionFactory = connectionFactory;
        this.redis = redis;
        this.persister = persister;
    }

    @PostConstruct
    void start() {
        ensureGroup();
        if (persister.ackAfterWrite()) {
            recoverPending();
        }
        StreamMessageListenerContainerOptions<String, MapRecord<String, String, String>> options =
                StreamMessageListenerContainerOptions.builder()
                        .pollTimeout(Duration.ofMillis(100))
                        .build();
        container = StreamMessageListenerContainer.create(connectionFactory, options);
        StreamOffset<String> offset = StreamOffset.create(STREAM, ReadOffset.lastConsumed());
        if (persister.ackAfterWrite()) {
            container.receive(Consumer.from(GROUP, CONSUMER), offset, this::onMessage);
        } else {
            // 3편 처리량 측정 때의 원래 구현: 읽는 시점에 처리 완료로 표시된다(XREADGROUP NOACK).
            container.receiveAutoAck(Consumer.from(GROUP, CONSUMER), offset, this::onMessage);
        }
        container.start();
    }

    @PreDestroy
    void stop() {
        if (container != null) {
            container.stop();
        }
    }

    private void onMessage(MapRecord<String, String, String> record) {
        Map<String, String> value = record.getValue();
        String couponId = value.get("c");
        String userId = value.get("u");
        if (couponId == null || userId == null) {
            if (persister.ackAfterWrite()) {
                ack(List.of(record.getId()));   // 그룹을 만들 때 넣은 초기 메시지
            }
            return;
        }
        IssueMessage message = new IssueMessage(Long.parseLong(couponId), Long.parseLong(userId));
        if (persister.ackAfterWrite()) {
            persister.enqueue(message, acker, record.getId());
        } else {
            persister.enqueue(message);   // receiveAutoAck 로 읽어서 이미 처리 완료로 표시돼 있다
        }
    }

    private void ack(List<Object> recordIds) {
        RecordId[] ids = recordIds.stream().map(RecordId.class::cast).toArray(RecordId[]::new);
        redis.opsForStream().acknowledge(STREAM, GROUP, ids);
    }

    /**
     * 지난 실행에서 꺼냈지만 처리 완료를 알리기 전에 앱이 끝난 메시지를 다시 읽어 온다.
     * ID 를 지정해 읽으면 새 메시지가 아니라 이 컨슈머가 아직 알리지 않은 메시지가 온다.
     */
    private void recoverPending() {
        ReadOffset offset = ReadOffset.from("0");
        while (true) {
            List<MapRecord<String, String, String>> pending = redis.<String, String>opsForStream().read(
                    Consumer.from(GROUP, CONSUMER),
                    StreamReadOptions.empty().count(500),
                    StreamOffset.create(STREAM, offset));
            if (pending == null || pending.isEmpty()) {
                return;
            }
            pending.forEach(this::onMessage);
            offset = ReadOffset.from(pending.get(pending.size() - 1).getId().getValue());
        }
    }

    // 그룹은 "지금 이후" 메시지부터 읽는다. 스트림이 없으면 만들고 다시 시도한다.
    private void ensureGroup() {
        try {
            redis.opsForStream().createGroup(STREAM, ReadOffset.latest(), GROUP);
        } catch (Exception first) {
            try {
                if (Boolean.FALSE.equals(redis.hasKey(STREAM))) {
                    redis.opsForStream().add(STREAM, Map.of("init", "1"));
                }
                redis.opsForStream().createGroup(STREAM, ReadOffset.latest(), GROUP);
            } catch (Exception alreadyExists) {
                // BUSYGROUP: 그룹이 이미 있다
            }
        }
    }
}
