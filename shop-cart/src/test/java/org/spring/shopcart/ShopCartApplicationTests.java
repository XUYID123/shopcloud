package org.spring.shopcart;

import org.junit.jupiter.api.Test;
import org.spring.shopcart.cache.CartCache;
import org.spring.shopcart.repository.CartRepository.Entry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.flyway.enabled=false",
        "spring.data.redis.host=127.0.0.1",
        "spring.data.redis.port=1"
})
@org.springframework.test.context.ActiveProfiles("test")
class ShopCartApplicationTests {
    @Autowired private org.springframework.context.ApplicationContext context;
    @Autowired private CartCache cache;

    @Test void startsAndLoadsWithoutRedis() {
        assertThat(context.containsBean("internalAuthenticationFilterRegistration")).isTrue();
        var rows = List.of(new Entry(23, 4));
        assertThat(cache.getOrLoad(42, () -> rows)).isEqualTo(rows);
    }
}
