package demo;

import org.springframework.web.client.RestClient;

public class App {
    public static void main(String[] args) {
        RestClient client = RestClient.builder().baseUrl("http://localhost").build();
        System.out.println(client);
    }
}
