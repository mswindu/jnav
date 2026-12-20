package shop;

import org.springframework.web.client.RestClient;

class Orders {
    RestClient client = RestClient.builder().baseUri("https://shop.example").build();
}
