package lab.coupon.async;

/** 비동기 쓰기 전략이 큐로 넘기는 발급 기록 메시지. 판정은 이미 Redis 에서 끝난 상태다. */
public record IssueMessage(long couponId, long userId) {
}
