package lab.coupon.issue.strategy;

import java.util.Map;
import lab.coupon.async.StreamConsumer;
import lab.coupon.issue.CouponIssuer;
import lab.coupon.issue.IssueException;
import lab.coupon.issue.IssueResult;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Redis(DECR)로 판정하고, DB 기록은 Redis Streams 로 넘겨 컨슈머가 배치로 쓴다.
 * 응답은 예약 + XADD 까지만 하고 바로 돌아간다. DB 반영은 뒤에서 따라온다(최종 일관성).
 */
@Component
public class RedisStreamIssuer implements CouponIssuer {

    private final RedisStockReserver reserver;
    private final StringRedisTemplate redis;

    public RedisStreamIssuer(RedisStockReserver reserver, StringRedisTemplate redis) {
        this.reserver = reserver;
        this.redis = redis;
    }

    @Override
    public String strategy() {
        return "redis-stream";
    }

    @Override
    public void issue(long couponId, long userId) {
        RedisStockReserver.Outcome outcome = reserver.reserve(couponId, userId);
        if (outcome == RedisStockReserver.Outcome.SOLD_OUT) {
            throw new IssueException(IssueResult.SOLD_OUT);
        }
        if (outcome == RedisStockReserver.Outcome.DUPLICATE) {
            throw new IssueException(IssueResult.DUPLICATE);
        }
        try {
            redis.opsForStream().add(StreamConsumer.STREAM,
                    Map.of("c", String.valueOf(couponId), "u", String.valueOf(userId)));
        } catch (RuntimeException e) {
            reserver.rollback(couponId, userId);
            throw e;
        }
    }
}
