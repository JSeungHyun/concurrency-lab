package lab.coupon.config;

import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** rabbitmq 전략용 큐·익스체인지·바인딩 선언. JSON 컨버터로 IssueMessage 를 직렬화한다. */
@Configuration
public class RabbitConfig {

    public static final String EXCHANGE = "coupon.issue.ex";
    public static final String QUEUE = "coupon.issue.q";
    public static final String ROUTING_KEY = "issue";

    @Bean
    Queue issueQueue() {
        return new Queue(QUEUE, true);
    }

    @Bean
    DirectExchange issueExchange() {
        return new DirectExchange(EXCHANGE);
    }

    @Bean
    Binding issueBinding(Queue issueQueue, DirectExchange issueExchange) {
        return BindingBuilder.bind(issueQueue).to(issueExchange).with(ROUTING_KEY);
    }

    @Bean
    MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    /**
     * coupon.async-ack 에 맞춰 리스너 컨테이너의 ack 모드를 고른다.
     *  - after-write: MANUAL. RabbitConsumer 가 DB 에 쓴 뒤 basicAck 한다.
     *    처리 완료를 알리기 전까지 받아 둘 수 있는 메시지 수는 prefetch 로 제한된다.
     *  - on-receive: AUTO, prefetch 기본값. 3편 처리량 측정 때의 원래 구현과 같다.
     */
    @Bean
    SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            SimpleRabbitListenerContainerFactoryConfigurer configurer, ConnectionFactory connectionFactory,
            @Value("${coupon.async-ack:after-write}") String ackMode,
            @Value("${coupon.rabbit-prefetch:1000}") int prefetch) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        if ("on-receive".equals(ackMode)) {
            factory.setAcknowledgeMode(AcknowledgeMode.AUTO);
        } else {
            factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
            factory.setPrefetchCount(prefetch);
        }
        return factory;
    }
}
