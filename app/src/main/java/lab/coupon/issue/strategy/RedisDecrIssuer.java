package lab.coupon.issue.strategy;

import lab.coupon.issue.CouponIssuer;
import lab.coupon.issue.IssueException;
import lab.coupon.issue.IssueResult;
import lab.coupon.issue.IssueWriter;
import org.springframework.stereotype.Component;

/**
 * 재고를 Redis(DECR)로 관리하되 DB 기록은 동기로 남긴다.
 * 비동기 전략들의 대조군 — 판정이 Redis 라 빨라도 쓰기가 응답 경로에 남아 있으면
 * 재고 충분 조건에서 처리량이 어디까지인지 보여 준다.
 */
@Component
public class RedisDecrIssuer implements CouponIssuer {

    private final RedisStockReserver reserver;
    private final IssueWriter writer;

    public RedisDecrIssuer(RedisStockReserver reserver, IssueWriter writer) {
        this.reserver = reserver;
        this.writer = writer;
    }

    @Override
    public String strategy() {
        return "redis-decr";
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
            writer.recordReserved(couponId, userId);
        } catch (RuntimeException e) {
            reserver.rollback(couponId, userId);
            throw e;
        }
    }
}
