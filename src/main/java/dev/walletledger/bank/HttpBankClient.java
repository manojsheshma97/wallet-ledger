package dev.walletledger.bank;

import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.util.Map;
import java.util.UUID;

@Component
class HttpBankClient implements BankClient {

    private final RestClient http;

    HttpBankClient(BankProperties properties) {
        var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.timeout())
                .build());
        requests.setReadTimeout(properties.timeout());
        http = RestClient.builder().baseUrl(properties.url()).requestFactory(requests).build();
    }

    @Override
    public Charge charge(UUID reference, long amount, String currency) {
        var charge = http.post().uri("/charges")
                .body(Map.of("reference", reference, "amount", amount, "currency", currency))
                .retrieve()
                .body(Charge.class);
        if (charge == null || charge.status() == null || !reference.equals(charge.reference())) {
            throw new IllegalStateException("The bank's reply does not match the request");
        }
        return charge;
    }
}
