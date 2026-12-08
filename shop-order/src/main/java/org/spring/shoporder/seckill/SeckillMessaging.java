package org.spring.shoporder.seckill;

import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.spring.shopmessaging.MessageEvent;
import org.spring.shopmessaging.RocketMqTransport;
import org.spring.shopmessaging.trade.TradeEvents;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.Set;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = {"shop.order.m3.enabled", "shop.order.seckill.enabled", "shop.order.rocketmq.enabled"}, havingValue = "true")
public class SeckillMessaging {
    @Bean
    RocketMqTransport seckillOrderTransport(ClientConfiguration connection) {
        return new RocketMqTransport(connection, TradeEvents.SECKILL_ORDER_TOPIC);
    }

    @Bean(destroyMethod = "close")
    @Lazy
    Producer seckillOrderProducer(@Qualifier("seckillOrderTransport") RocketMqTransport transport) throws ClientException {
        return transport.openProducer();
    }

    @Bean(destroyMethod = "close")
    @Lazy
    PushConsumer seckillOrderConsumer(ClientConfiguration connection, SeckillService service) throws ClientException {
        return new RocketMqTransport(connection, TradeEvents.SECKILL_ORDER_TOPIC)
                .subscribe(TradeEvents.SECKILL_ORDER_GROUP, Set.of(TradeEvents.SECKILL_ORDER), service::receive);
    }

    @Bean
    public SeckillPipe seckillOrderPipe(@Qualifier("seckillOrderTransport") RocketMqTransport transport,
                                        @Qualifier("seckillOrderProducer") ObjectProvider<Producer> producer,
                                        @Qualifier("seckillOrderConsumer") ObjectProvider<PushConsumer> consumer) {
        return new SeckillPipe(transport, producer, consumer);
    }

    public record SeckillPipe(RocketMqTransport transport, ObjectProvider<Producer> producer,
                              ObjectProvider<PushConsumer> consumer) {
        public String send(String tag, MessageEvent event) throws ClientException {
            return transport.send(producer.getObject(), tag, event);
        }

        @Scheduled(fixedDelay = 5000)
        void subscribe() {
            consumer.getObject();
        }
    }
}
