package com.borealis.demo;

import android.content.Context;

import org.chromium.net.CronetEngine;
import org.chromium.net.UrlRequest;
import org.chromium.net.UrlResponseInfo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Synchronous native-facing adapter over Cronet's asynchronous request API.
 * Calls are made from Compendium's existing background network workers, never
 * from the Android UI thread.
 */
public final class CronetBridge {
    private static volatile CronetEngine engine;
    private static final ExecutorService CALLBACKS =
            // Bound callback concurrency so bursts of thumbnail/API requests do not
            // create an unbounded number of Java threads on Android.
            Executors.newFixedThreadPool(4);
    private static final Set<UrlRequest> ACTIVE =
            ConcurrentHashMap.newKeySet();
    private static final Object ACTIVE_LOCK = new Object();
    private static volatile boolean shutdownRequested;

    private CronetBridge() {}

    public static synchronized void initialize(Context context) {
        if (engine != null) return;
        shutdownRequested = false;
        engine = new CronetEngine.Builder(context.getApplicationContext())
                .enableHttp2(true)
                .build();
    }

    public static byte[] get(String url, String userAgent) throws IOException {
        CronetEngine current = engine;
        if (current == null) throw new IOException("Cronet is not initialized");
        if (shutdownRequested) throw new IOException("Cronet request cancelled");

        CountDownLatch completed = new CountDownLatch(1);
        // Preallocate a modest response buffer to avoid repeated early reallocations.
        ByteArrayOutputStream body = new ByteArrayOutputStream(64 * 1024);
        AtomicInteger status = new AtomicInteger(-1);
        AtomicInteger redirects = new AtomicInteger(0);
        AtomicReference<IOException> failure = new AtomicReference<>();
        // Larger direct reads reduce callback frequency for larger API/image responses.
        ByteBuffer buffer = ByteBuffer.allocateDirect(128 * 1024);

        UrlRequest.Callback callback = new UrlRequest.Callback() {
            @Override
            public void onRedirectReceived(UrlRequest request,
                    UrlResponseInfo info, String newLocationUrl) {
                List<String> chain = info.getUrlChain();
                String previous = chain.isEmpty() ? url : chain.get(chain.size() - 1);
                String next = newLocationUrl;
                boolean httpsDowngrade = previous.startsWith("https://")
                        && next.startsWith("http://");
                if (redirects.incrementAndGet() > 10 || httpsDowngrade
                        || !next.startsWith("https://")) {
                    failure.set(new IOException("Redirect rejected: " + next));
                    request.cancel();
                    return;
                }
                request.followRedirect();
            }

            @Override
            public void onResponseStarted(UrlRequest request, UrlResponseInfo info) {
                int code = info.getHttpStatusCode();
                status.set(code);
                if (code < 200 || code >= 300) {
                    request.cancel();
                    return;
                }
                request.read(buffer);
            }

            @Override
            public void onReadCompleted(UrlRequest request,
                    UrlResponseInfo info, ByteBuffer readBuffer) {
                readBuffer.flip();
                byte[] chunk = new byte[readBuffer.remaining()];
                readBuffer.get(chunk);
                try {
                    body.write(chunk);
                } catch (IOException impossible) {
                    failure.set(impossible);
                    request.cancel();
                    return;
                }
                readBuffer.clear();
                request.read(readBuffer);
            }

            @Override
            public void onSucceeded(UrlRequest request, UrlResponseInfo info) {
                ACTIVE.remove(request);
                completed.countDown();
            }

            @Override
            public void onFailed(UrlRequest request, UrlResponseInfo info,
                    org.chromium.net.CronetException error) {
                ACTIVE.remove(request);
                failure.set(new IOException(error));
                completed.countDown();
            }

            @Override
            public void onCanceled(UrlRequest request, UrlResponseInfo info) {
                ACTIVE.remove(request);
                int code = status.get();
                if (code == -1 || (code >= 200 && code < 300)) {
                    failure.compareAndSet(null, new IOException("Cronet request cancelled"));
                }
                completed.countDown();
            }
        };

        UrlRequest request = current.newUrlRequestBuilder(url, callback, CALLBACKS)
                .setHttpMethod("GET")
                .addHeader("User-Agent", userAgent)
                .build();
        synchronized (ACTIVE_LOCK) {
            if (shutdownRequested) throw new IOException("Cronet request cancelled");
            ACTIVE.add(request);
            try {
                request.start();
            } catch (RuntimeException error) {
                ACTIVE.remove(request);
                throw error;
            }
        }

        try {
            if (!completed.await(65, TimeUnit.SECONDS)) {
                request.cancel();
                throw new SocketTimeoutException("Cronet request timed out");
            }
        } catch (InterruptedException interrupted) {
            request.cancel();
            Thread.currentThread().interrupt();
            throw new IOException("Cronet request interrupted", interrupted);
        } finally {
            ACTIVE.remove(request);
        }

        if (failure.get() != null) throw failure.get();
        int code = status.get();
        if (code < 200 || code >= 300) throw new IOException("HTTP_STATUS:" + code);
        return body.toByteArray();
    }

    public static void cancelAll() {
        synchronized (ACTIVE_LOCK) {
            shutdownRequested = true;
            for (UrlRequest request : ACTIVE) request.cancel();
        }
    }
}
