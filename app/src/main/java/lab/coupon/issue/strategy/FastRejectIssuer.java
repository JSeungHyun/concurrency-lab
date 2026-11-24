package lab.coupon.issue.strategy;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lab.coupon.issue.CouponIssuer;
import lab.coupon.issue.IssueException;
import lab.coupon.issue.IssueResult;
import lab.coupon.issue.IssueWriter;
import org.springframework.stereotype.Component;

/**
 * 조건부 UPDATE 와 똑같지만, 한 번 매진을 확인하면 앱 메모리에 그 쿠폰을 "매진" 으로 적어 둔다.
 * 다음 요청부터는 DB 를 건드리지 않고 즉시 거절한다. Redis Lua 가 매진 요청을 DB 앞에서 거르는
 * 효과를, Redis 없이 로컬 플래그로 흉내 낸 것이다. "4배 차이가 Redis 때문인가, 매진 조기 차단
 * 때문인가" 를 가르기 위한 대조군이다.
 *
 * 한계: 플래그가 각 인스턴스 메모리에 있어 서버가 여러 대면 공유되지 않고, 첫 매진을 확인해
 * 플래그를 세우기 전까지의 짧은 창에는 여전히 DB 로 간다.
 */
@Component
public class FastRejectIssuer implements CouponIssuer {

    private final IssueWriter writer;
    private final Set<Long> soldOut = ConcurrentHashMap.newKeySet();

    public FastRejectIssuer(IssueWriter writer) {
        this.writer = writer;
    }

    @Override
    public String strategy() {
        return "db-fastreject";
    }

    @Override
    public void issue(long couponId, long userId) {
        if (soldOut.contains(couponId)) {
            throw new IssueException(IssueResult.SOLD_OUT);   // DB 안 감
        }
        try {
            writer.issueWithConditionalUpdate(couponId, userId);
        } catch (IssueException e) {
            if (e.result() == IssueResult.SOLD_OUT) {
                soldOut.add(couponId);   // 이후 요청은 위에서 바로 걸러진다
            }
            throw e;
        }
    }
}
