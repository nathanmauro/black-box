package dev.nathan.sbaagentic.ask.internal.adapter.out.http;

import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/** Status and fallback messages surface in the API; upstream response bodies can echo private input. */
final class AskProviderFailure {
    private AskProviderFailure() {}

    static String detail(String provider, RestClientException failure) {
        if (failure instanceof RestClientResponseException response) {
            return provider + " returned HTTP " + response.getStatusCode().value();
        }

        return provider + " request failed";
    }
}
