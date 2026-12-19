package lab.coupon.async;

import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.util.List;
import lab.coupon.config.RabbitConfig;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

/**
 * rabbitmq 전략의 컨슈머. 큐에서 꺼낸 메시지를 IssuePersister 로 넘긴다.
 * 처리 완료(basicAck)를 알리는 시점은 IssuePersister 의 설정(coupon.async-ack)을 따른다.
 * 컨테이너의 ack 모드(MANUAL / AUTO)는 RabbitConfig 가 같은 설정으로 고른다.
 */
@Component
public class RabbitConsumer {

    /** 처리 완료를 알릴 때 필요한 값: 메시지를 받은 채널과 배달 번호. */
    private record Delivery(Channel channel, long tag) {
    }

    private final IssuePersister persister;
    // 같은 객체여야 IssuePersister 가 한 번에 모아서 알릴 수 있다.
    private final IssuePersister.Acker acker = this::ack;

    public RabbitConsumer(IssuePersister persister) {
        this.persister = persister;
    }

    @RabbitListener(queues = RabbitConfig.QUEUE)
    public void onMessage(IssueMessage message, Channel channel,
                          @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {
        if (persister.ackAfterWrite()) {
            persister.enqueue(message, acker, new Delivery(channel, deliveryTag));
        } else {
            // 3편 처리량 측정 때의 원래 구현: 컨테이너가 AUTO 모드라 이 메서드가 끝나면 처리 완료를 알린다.
            persister.enqueue(message);
        }
    }

    private void ack(List<Object> deliveries) {
        for (Object handle : deliveries) {
            Delivery delivery = (Delivery) handle;
            try {
                delivery.channel().basicAck(delivery.tag(), false);
            } catch (Exception e) {
                // 연결이 끊겼으면 큐가 이 메시지를 다시 전달한다. INSERT IGNORE 가 중복을 걸러 낸다.
            }
        }
    }
}
