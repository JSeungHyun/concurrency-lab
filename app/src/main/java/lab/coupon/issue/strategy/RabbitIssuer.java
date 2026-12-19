package lab.coupon.issue.strategy;

import lab.coupon.async.IssueMessage;
import lab.coupon.config.RabbitConfig;
import lab.coupon.issue.CouponIssuer;
import lab.coupon.issue.IssueException;
import lab.coupon.issue.IssueResult;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

/**
 * Redis(DECR)로 판정하고, DB 기록은 RabbitMQ 로 넘겨 컨슈머가 배치로 쓴다.
 * redis-stream 과 전송 계층만 다르다(브로커 vs Redis 자료구조). 판정·배치 라이터는 공유한다.
 */
@Component
public class RabbitIssuer implements CouponIssuer {

    private final RedisStockReserver reserver;
    private final RabbitTemplate rabbitTemplate;

    public RabbitIssuer(RedisStockReserver reserver, RabbitTemplate rabbitTemplate) {
        this.reserver = reserver;
        this.rabbitTemplate = rabbitTemplate;
    }

    @Override
    public String strategy() {
        return "rabbitmq";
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
            rabbitTemplate.convertAndSend(RabbitConfig.EXCHANGE, RabbitConfig.ROUTING_KEY,
                    new IssueMessage(couponId, userId));
        } catch (RuntimeException e) {
            reserver.rollback(couponId, userId);
            throw e;
        }
    }
}
