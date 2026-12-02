package org.spring.shopcart;

import org.spring.shopcommon.result.GlobalExceptionHandler;
import org.spring.shopcart.client.CartProductClient;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.context.annotation.Import;

@SpringBootApplication
@EnableFeignClients(clients = CartProductClient.class)
@Import(GlobalExceptionHandler.class)
public class ShopCartApplication {

    public static void main(String[] args) {
        SpringApplication.run(ShopCartApplication.class, args);
    }

}
