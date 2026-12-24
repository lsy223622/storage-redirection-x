package org.srx.export;

import android.os.Bundle;
import android.util.Log;
import org.srx.monitor.MonitorConnection;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class ExportProof {
    // Binder 阻塞时不堆积请求，普通来源仍按原有 UID 规则处理。
    private static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(
            0, 1, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "srx-publications");
                thread.setDaemon(true);
                return thread;
            });

    static Bundle fetch(ExportRegistry registry, String grant, int uid) {
        Bundle request = new Bundle();
        request.putString("client", registry.client);
        request.putString("source", registry.source);
        request.putString("grant", grant);
        request.putInt("uid", uid);
        request.putBoolean("remove", grant == null);
        Future<Bundle> call;
        try {
            call = WORKER.submit(() -> {
                try (MonitorConnection connection = new MonitorConnection("media")) {
                    return connection.call("org.srx.EXPORT_PUBLICATIONS", request);
                }
            });
        } catch (RejectedExecutionException busy) {
            return null;
        }
        try {
            return call.get(3, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException error) {
            Log.w("SRXExport", "Publication evidence unavailable", error);
            return null;
        }
    }
}
