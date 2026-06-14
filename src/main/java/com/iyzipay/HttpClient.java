package com.iyzipay;

import com.google.gson.Gson;
import com.iyzipay.exception.HttpClientException;

import javax.net.ssl.HttpsURLConnection;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.Charset;
import java.util.HashMap;
import java.util.Map;

import static com.iyzipay.HttpMethod.*;

public class HttpClient {

    private static final String DEFAULT_CHARSET = "UTF-8";
    private static final String APPLICATION_JSON = "application/json";
    private static final String CONTENT_TYPE = "Content-Type";
    private static final String ACCEPT = "Accept";
    private static final int TIMEOUT = 140000;
    private static final IyzipaySSLSocketFactory socketFactory = IyzipaySSLSocketFactory.getInstance();

    private HttpClient() {
    }

    public static HttpClient create() {
        return new HttpClient();
    }

    public <T> T get(String url, Proxy proxy, Class<T> responseType) {
        return exchange(url, proxy, GET, new HashMap<String, String>(), null, responseType);
    }

    public <T> T get(String url, Proxy proxy, Map<String, String> headers, Object request, Class<T> responseType) {
        return exchange(url, proxy, GET, headers, request, responseType);
    }

    public <T> T post(String url, Proxy proxy, Map<String, String> headers, Object request, Class<T> responseType) {
        return exchange(url, proxy, POST, headers, request, responseType);
    }

    public <T> T put(String url, Proxy proxy, Map<String, String> headers, Object request, Class<T> responseType) {
        return exchange(url, proxy, PUT, headers, request, responseType);
    }

    public <T> T delete(String url, Proxy proxy, Map<String, String> headers, Object request, Class<T> responseType) {
        return exchange(url, proxy, DELETE, headers, request, responseType);
    }

    private <T> T exchange(String url, Proxy proxy, HttpMethod httpMethod, Map<String, String> headers, Object request, Class<T> responseType) {
        Gson gson = new Gson();
        String body = gson.toJson(request);
        InputStream content = null;
        try {
            content = request == null ? null : new ByteArrayInputStream(body.getBytes(DEFAULT_CHARSET));
            String response = send(url, proxy, httpMethod, content, headers);
            return gson.fromJson(response, responseType);
        } catch (UnsupportedEncodingException e) {
            throw new HttpClientException(e.getMessage(), e);
        } catch (IOException e) {
            handleInterruptedException(e);
            throw new HttpClientException(e.getMessage(), e);
        } catch (RuntimeException e) {
            handleInterruptedException(e);
            throw e;
        } finally {
            closeQuietly(content);
        }
    }

    private String send(String url, Proxy proxy, HttpMethod httpMethod, InputStream content, Map<String, String> headers) throws IOException {
        URLConnection rawConnection = null;
        HttpsURLConnection conn = null;
        try {
            rawConnection = (null != proxy) ? new URL(url).openConnection(proxy) : new URL(url).openConnection();
            if (!(rawConnection instanceof HttpsURLConnection)) {
                throw new HttpClientException("Connection is not an HttpsURLConnection: " + rawConnection.getClass().getName(), null);
            }
            conn = HttpsURLConnection.class.cast(rawConnection);

            conn.setSSLSocketFactory(socketFactory);
            conn.setRequestMethod(httpMethod.name());

            conn.setConnectTimeout(TIMEOUT);
            conn.setReadTimeout(TIMEOUT);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);

            prepareHeaders(headers, conn);
            if (content != null) {
                prepareRequestBody(httpMethod, content, conn);
            }

            return new String(body(conn), Charset.forName("UTF-8"));
        } catch (IOException e) {
            handleInterruptedException(e);
            throw e;
        } catch (RuntimeException e) {
            handleInterruptedException(e);
            throw e;
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (RuntimeException ignored) {
                }
            } else if (rawConnection != null) {
                if (rawConnection instanceof HttpURLConnection) {
                    try {
                        ((HttpURLConnection) rawConnection).disconnect();
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
    }

    private void prepareHeaders(Map<String, String> headers, HttpURLConnection conn) {
        for (Map.Entry<String, String> header : headers.entrySet()) {
            conn.addRequestProperty(header.getKey(), header.getValue());
        }

        conn.addRequestProperty(CONTENT_TYPE, APPLICATION_JSON);
        conn.addRequestProperty(ACCEPT, APPLICATION_JSON);
    }

    private void prepareRequestBody(HttpMethod httpMethod, InputStream content, HttpURLConnection conn) throws IOException {
        if (HttpMethod.isValidRequestFor(httpMethod)) {
            conn.setDoOutput(true);
            OutputStream output = null;
            try {
                output = conn.getOutputStream();
                prepareOutputStream(content, output);
            } finally {
                closeQuietly(output);
            }
        }
    }

    private void prepareOutputStream(InputStream content, OutputStream output) throws IOException {
        final byte[] buffer = new byte[8192];
        for (int bytes = content.read(buffer); bytes != -1;
             bytes = content.read(buffer)) {
            output.write(buffer, 0, bytes);
        }
    }

    private byte[] body(HttpURLConnection conn) throws IOException {
        InputStream input = null;
        try {
            if (conn.getResponseCode() >= HttpURLConnection.HTTP_BAD_REQUEST) {
                input = conn.getErrorStream();
            } else {
                input = conn.getInputStream();
            }
            if (input == null) {
                return new byte[0];
            }
            final byte[] buffer = new byte[8192];
            final ByteArrayOutputStream output = new ByteArrayOutputStream();
            for (int bytes = input.read(buffer); bytes != -1;
                 bytes = input.read(buffer)) {
                output.write(buffer, 0, bytes);
            }
            return output.toByteArray();
        } finally {
            closeQuietly(input);
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static void handleInterruptedException(Exception e) {
        Throwable cause = e;
        while (cause != null) {
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                break;
            }
            cause = cause.getCause();
        }
    }
}
