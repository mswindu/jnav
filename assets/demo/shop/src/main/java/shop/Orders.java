package shop;

import org.springframework.web.client.RestClient;

class Orders {
    RestClient client = RestClient.builder().baseUrl("https://shop.example").build();
}
