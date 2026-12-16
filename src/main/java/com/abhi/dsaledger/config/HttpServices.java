package com.abhi.dsaledger.config;

import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/**
 * Builds a declarative HTTP client ({@code @HttpExchange} interface) on top of a configured {@link RestClient}.
 * The RestClient keeps the base URL, credentials, timeouts and observations; the interface only says what is called.
 * Errors surface as the RestClient's own {@code RestClientException}s.
 */
public final class HttpServices {

    private HttpServices() {
    }

    public static <T> T client(RestClient http, Class<T> api) {
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(http)).build().createClient(api);
    }
}
