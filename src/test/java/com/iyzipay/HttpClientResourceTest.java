package com.iyzipay;

import com.iyzipay.exception.HttpClientException;
import org.junit.Test;

import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.lang.reflect.Method;
import java.net.*;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class HttpClientResourceTest {

    private static final int STRESS_TEST_ITERATIONS = 500;
    private static final int STRESS_TEST_THREADS = 10;

    @Test
    public void should_not_leak_input_stream_on_encoding_exception() {
        long initialOpenFiles = getOpenFileDescriptorCount();
        HttpClient client = HttpClient.create();
        Map<String, String> headers = new HashMap<String, String>();

        for (int i = 0; i < 100; i++) {
            try {
                client.get("https://invalid-url-that-will-fail.invalid", null, headers, null, IyzipayResource.class);
            } catch (HttpClientException e) {
                // Expected
            }
        }

        System.gc();
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        long afterOpenFiles = getOpenFileDescriptorCount();
        assertTrue("File descriptors should not grow unboundedly, before=" + initialOpenFiles + ", after=" + afterOpenFiles,
                afterOpenFiles - initialOpenFiles < 50);
    }

    @Test
    public void should_not_leak_connections_on_invalid_host() {
        long initialOpenFiles = getOpenFileDescriptorCount();
        HttpClient client = HttpClient.create();
        Map<String, String> headers = new HashMap<String, String>();

        for (int i = 0; i < 50; i++) {
            try {
                client.get("https://nonexistent" + i + ".invalid:9999/test", null, headers, null, IyzipayResource.class);
            } catch (HttpClientException e) {
                // Expected: UnknownHostException or ConnectException
            }
        }

        System.gc();
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        long afterOpenFiles = getOpenFileDescriptorCount();
        assertTrue("File descriptors should not leak on connection failures, before=" + initialOpenFiles + ", after=" + afterOpenFiles,
                afterOpenFiles - initialOpenFiles < 30);
    }

    @Test
    public void should_restore_interrupt_status_when_interrupted() throws Exception {
        final AtomicBoolean interruptRestored = new AtomicBoolean(false);
        final CountDownLatch latch = new CountDownLatch(1);
        final HttpClient client = HttpClient.create();
        final Map<String, String> headers = new HashMap<String, String>();

        Thread testThread = new Thread(new Runnable() {
            @Override
            public void run() {
                Thread.currentThread().interrupt();
                try {
                    client.get("https://localhost:1/test", null, headers, null, IyzipayResource.class);
                } catch (HttpClientException e) {
                    // Expected
                } finally {
                    interruptRestored.set(Thread.currentThread().isInterrupted());
                    latch.countDown();
                }
            }
        });

        testThread.start();
        assertTrue("Test thread should complete within timeout", latch.await(5, TimeUnit.SECONDS));
        assertTrue("Interrupt status should be restored after exception", interruptRestored.get());
    }

    @Test
    public void should_handle_thread_interruption_during_io() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        final HttpClient client = HttpClient.create();
        final Map<String, String> headers = new HashMap<String, String>();
        final CountDownLatch startedLatch = new CountDownLatch(1);
        final CountDownLatch doneLatch = new CountDownLatch(1);
        final AtomicBoolean wasInterrupted = new AtomicBoolean(false);

        Future<?> future = executor.submit(new Runnable() {
            @Override
            public void run() {
                startedLatch.countDown();
                try {
                    client.get("https://localhost:1/test", null, headers, null, IyzipayResource.class);
                } catch (HttpClientException e) {
                    wasInterrupted.set(Thread.currentThread().isInterrupted());
                } finally {
                    doneLatch.countDown();
                }
            }
        });

        assertTrue(startedLatch.await(1, TimeUnit.SECONDS));
        future.cancel(true);
        doneLatch.await(2, TimeUnit.SECONDS);
        executor.shutdownNow();
    }

    @Test
    public void long_running_stress_test_no_resource_leak() throws Exception {
        long initialOpenFiles = getOpenFileDescriptorCount();
        int initialThreadCount = Thread.activeCount();
        HttpClient client = HttpClient.create();
        Map<String, String> headers = new HashMap<String, String>();

        ExecutorService executor = Executors.newFixedThreadPool(STRESS_TEST_THREADS);
        final AtomicInteger successCount = new AtomicInteger(0);
        final AtomicInteger failureCount = new AtomicInteger(0);
        final CountDownLatch completionLatch = new CountDownLatch(STRESS_TEST_ITERATIONS);

        for (int i = 0; i < STRESS_TEST_ITERATIONS; i++) {
            final int iteration = i;
            executor.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        String url;
                        if (iteration % 3 == 0) {
                            url = "https://invalid-host-" + iteration + ".invalid/test";
                        } else if (iteration % 3 == 1) {
                            url = "https://localhost:1/nonexistent";
                        } else {
                            url = "https://127.0.0.1:2/test";
                        }
                        client.get(url, null, headers, null, IyzipayResource.class);
                        successCount.incrementAndGet();
                    } catch (HttpClientException e) {
                        failureCount.incrementAndGet();
                    } finally {
                        completionLatch.countDown();
                    }
                }
            });
        }

        assertTrue("Stress test should complete within timeout",
                completionLatch.await(60, TimeUnit.SECONDS));

        executor.shutdown();
        executor.awaitTermination(10, TimeUnit.SECONDS);

        System.gc();
        Thread.sleep(1000);
        System.gc();
        Thread.sleep(1000);

        long afterOpenFiles = getOpenFileDescriptorCount();
        int afterThreadCount = Thread.activeCount();
        long fdGrowth = afterOpenFiles - initialOpenFiles;
        int threadGrowth = afterThreadCount - initialThreadCount;

        System.out.println("Stress Test Results:");
        System.out.println("  Success: " + successCount.get());
        System.out.println("  Failures: " + failureCount.get());
        System.out.println("  Initial FD count: " + initialOpenFiles);
        System.out.println("  Final FD count: " + afterOpenFiles);
        System.out.println("  FD Growth: " + fdGrowth);
        System.out.println("  Initial Thread count: " + initialThreadCount);
        System.out.println("  Final Thread count: " + afterThreadCount);
        System.out.println("  Thread Growth: " + threadGrowth);

        assertEquals("All iterations should complete", STRESS_TEST_ITERATIONS,
                successCount.get() + failureCount.get());
        assertTrue("File descriptors should remain stable (growth < 100), actual growth: " + fdGrowth,
                fdGrowth < 100);
        assertTrue("Threads should remain stable (growth < 20), actual growth: " + threadGrowth,
                threadGrowth < 20);
    }

    @Test
    public void should_release_resources_with_proxy_configured() {
        long initialOpenFiles = getOpenFileDescriptorCount();
        HttpClient client = HttpClient.create();
        Map<String, String> headers = new HashMap<String, String>();
        Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 1));

        for (int i = 0; i < 50; i++) {
            try {
                client.get("https://test.example.com/api", proxy, headers, null, IyzipayResource.class);
            } catch (HttpClientException e) {
                // Expected: proxy connection will fail
            }
        }

        System.gc();
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        long afterOpenFiles = getOpenFileDescriptorCount();
        assertTrue("File descriptors should not leak when using proxy, before=" + initialOpenFiles + ", after=" + afterOpenFiles,
                afterOpenFiles - initialOpenFiles < 30);
    }

    @Test
    public void should_release_resources_on_post_request_body_write_failure() {
        long initialOpenFiles = getOpenFileDescriptorCount();
        HttpClient client = HttpClient.create();
        Map<String, String> headers = new HashMap<String, String>();
        Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 1));

        Object requestBody = new Object() {
            public String testField = "test";
        };

        for (int i = 0; i < 50; i++) {
            try {
                client.post("https://test.example.com/api", proxy, headers, requestBody, IyzipayResource.class);
            } catch (HttpClientException e) {
                // Expected
            }
        }

        System.gc();
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        long afterOpenFiles = getOpenFileDescriptorCount();
        assertTrue("File descriptors should not leak on POST body write failures, before=" + initialOpenFiles + ", after=" + afterOpenFiles,
                afterOpenFiles - initialOpenFiles < 30);
    }

    @Test
    public void concurrent_resource_stability_test() throws Exception {
        final int THREAD_COUNT = 20;
        final int REQUESTS_PER_THREAD = 50;
        long initialOpenFiles = getOpenFileDescriptorCount();
        int initialThreadCount = Thread.activeCount();

        final HttpClient client = HttpClient.create();
        final Map<String, String> headers = new HashMap<String, String>();
        final Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 1));
        ExecutorService executor = Executors.newFixedThreadPool(THREAD_COUNT);
        final CountDownLatch latch = new CountDownLatch(THREAD_COUNT);
        final AtomicInteger totalRequests = new AtomicInteger(0);

        for (int t = 0; t < THREAD_COUNT; t++) {
            executor.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        for (int i = 0; i < REQUESTS_PER_THREAD; i++) {
                            try {
                                if (i % 2 == 0) {
                                    client.get("https://concurrent-test-" + i + ".invalid/api", null, headers, null, IyzipayResource.class);
                                } else {
                                    client.post("https://concurrent-test-" + i + ".invalid/api", proxy, headers, new Object(), IyzipayResource.class);
                                }
                            } catch (HttpClientException e) {
                                // Expected
                            }
                            totalRequests.incrementAndGet();
                        }
                    } finally {
                        latch.countDown();
                    }
                }
            });
        }

        assertTrue("Concurrent test should complete within timeout",
                latch.await(120, TimeUnit.SECONDS));

        executor.shutdown();
        executor.awaitTermination(10, TimeUnit.SECONDS);

        for (int i = 0; i < 5; i++) {
            System.gc();
            Thread.sleep(200);
        }

        long afterOpenFiles = getOpenFileDescriptorCount();
        int afterThreadCount = Thread.activeCount();
        long fdGrowth = afterOpenFiles - initialOpenFiles;
        int threadGrowth = afterThreadCount - initialThreadCount;

        System.out.println("Concurrent Test Results:");
        System.out.println("  Total Requests: " + totalRequests.get());
        System.out.println("  FD Growth: " + fdGrowth + " (from " + initialOpenFiles + " to " + afterOpenFiles + ")");
        System.out.println("  Thread Growth: " + threadGrowth + " (from " + initialThreadCount + " to " + afterThreadCount + ")");

        assertEquals("All requests should complete", THREAD_COUNT * REQUESTS_PER_THREAD, totalRequests.get());
        assertTrue("FD growth should be bounded (< 200), actual: " + fdGrowth, fdGrowth < 200);
        assertTrue("Thread growth should be bounded (< 50), actual: " + threadGrowth, threadGrowth < 50);
    }

    private long getOpenFileDescriptorCount() {
        try {
            OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
            Method method = osBean.getClass().getMethod("getOpenFileDescriptorCount");
            method.setAccessible(true);
            return (Long) method.invoke(osBean);
        } catch (Exception e) {
            return -1;
        }
    }
}
