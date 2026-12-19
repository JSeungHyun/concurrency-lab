package lab.coupon.issue.strategy;

import java.util.List;
import lab.coupon.domain.CouponRepository;
import lab.coupon.issue.IssueException;
import lab.coupon.issue.IssueResult;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis 를 재고의 원천(source of truth)으로 삼아 수량·중복을 한 번에 판정한다.
 * 기존 redis-lua 가 Set 카디널리티(SCARD)로 재고를 세는 것과 달리, 여기서는 재고를
 * DECR 카운터로 직접 관리한다. 3편의 redis-decr / redis-stream / rabbitmq 전략이 공유한다.
 */
@Component
public class RedisStockReserver {

    // 1 = 예약 성공, 0 = 매진, -1 = 중복, -2 = 재고 키 없음
    private static final RedisScript<Long> RESERVE = RedisScript.of("""
            if redis.call('SISMEMBER', KEYS[1], ARGV[1]) == 1 then return -1 end
            local stock = redis.call('GET', KEYS[2])
            if not stock then return -2 end
            if tonumber(stock) <= 0 then return 0 end
            redis.call('DECR', KEYS[2])
            redis.call('SADD', KEYS[1], ARGV[1])
            return 1
            """, Long.class);

    public enum Outcome { RESERVED, SOLD_OUT, DUPLICATE }

    private final StringRedisTemplate redis;
    private final CouponRepository couponRepository;

    public RedisStockReserver(StringRedisTemplate redis, CouponRepository couponRepository) {
        this.redis = redis;
        this.couponRepository = couponRepository;
    }

    /** 쿠폰 생성 시점에 재고를 Redis 에 올려 둔다. */
    public void register(long couponId, int totalQuantity) {
        redis.opsForValue().set(stockKey(couponId), String.valueOf(totalQuantity));
    }

    public Outcome reserve(long couponId, long userId) {
        long result = exec(couponId, userId);
        if (result == -2) {
            loadStock(couponId);
            result = exec(couponId, userId);
        }
        if (result == -2) {
            throw new IssueException(IssueResult.NOT_FOUND);
        }
        if (result == 0) {
            return Outcome.SOLD_OUT;
        }
        if (result == -1) {
            return Outcome.DUPLICATE;
        }
        return Outcome.RESERVED;
    }

    /** DB 기록이 실패했을 때 Redis 예약을 되돌린다. */
    public void rollback(long couponId, long userId) {
        redis.opsForValue().increment(stockKey(couponId));
        redis.opsForSet().remove(usersKey(couponId), String.valueOf(userId));
    }

    /** 남은 재고. 키가 없으면(= 이 쿠폰이 Redis 재고 전략으로 발급되지 않음) null. */
    public Long remaining(long couponId) {
        String value = redis.opsForValue().get(stockKey(couponId));
        return value == null ? null : Long.parseLong(value);
    }

    private long exec(long couponId, long userId) {
        Long result = redis.execute(RESERVE, List.of(usersKey(couponId), stockKey(couponId)),
                String.valueOf(userId));
        return result == null ? -2 : result;
    }

    // Redis 가 재시작돼 재고 키가 사라졌을 때를 위한 지연 적재
    private void loadStock(long couponId) {
        int total = couponRepository.findById(couponId)
                .orElseThrow(() -> new IssueException(IssueResult.NOT_FOUND))
                .getTotalQuantity();
        redis.opsForValue().setIfAbsent(stockKey(couponId), String.valueOf(total));
    }

    private static String usersKey(long couponId) {
        return "coupon:" + couponId + ":users";
    }

    private static String stockKey(long couponId) {
        return "coupon:" + couponId + ":stock";
    }
}
