package com.job_search.fair_path.config;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpTimeoutException;
import java.time.Duration;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

/**
 * Names a time limit that is hit while the response body is being read. The JDK client enforces it
 * by closing the stream, which the reader sees as a plain "closed" IOException; this rethrows it as
 * HttpTimeoutException, so AiServiceErrors.isTimeout treats it like a limit hit before the headers.
 */
record BodyTimeoutInterceptor(Duration limit) implements ClientHttpRequestInterceptor {

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        long started = System.nanoTime();
        return new Response(execution.execute(request, body), started, limit.toNanos());
    }

    private record Response(ClientHttpResponse delegate, long started, long limitNanos)
            implements ClientHttpResponse {

        @Override
        public InputStream getBody() throws IOException {
            return new FilterInputStream(delegate.getBody()) {
                @Override
                public int read() throws IOException {
                    try {
                        return super.read();
                    } catch (IOException error) {
                        throw named(error);
                    }
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    try {
                        return super.read(buffer, offset, length);
                    } catch (IOException error) {
                        throw named(error);
                    }
                }
            };
        }

        private IOException named(IOException error) {
            if (System.nanoTime() - started < limitNanos) return error;
            var timeout = new HttpTimeoutException("Response body timed out");
            timeout.initCause(error);
            return timeout;
        }

        @Override public HttpStatusCode getStatusCode() throws IOException { return delegate.getStatusCode(); }
        @Override public String getStatusText() throws IOException { return delegate.getStatusText(); }
        @Override public HttpHeaders getHeaders() { return delegate.getHeaders(); }
        @Override public void close() { delegate.close(); }
    }
}
