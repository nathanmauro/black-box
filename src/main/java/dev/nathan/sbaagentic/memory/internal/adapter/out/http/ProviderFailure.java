package dev.nathan.sbaagentic.memory.internal.adapter.out.http;

import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

final class ProviderFailure {
    private ProviderFailure() {}

    /** A provider can echo private URLs, headers, and content in its exception or response body. */
    static String detail(String provider, RestClientException failure) {
        if (failure instanceof RestClientResponseException response) {
            return provider + " returned HTTP " + response.getStatusCode().value();
        }

        return provider + " request failed (" + failure.getClass().getSimpleName() + ")";
    }
}
