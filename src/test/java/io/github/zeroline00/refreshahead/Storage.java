package io.github.zeroline00.refreshahead;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Stands in for the database: each load reports the version it saw. */
public class Storage {

    public final AtomicInteger loads = new AtomicInteger();
    public volatile String version = "v1";
    public volatile long delayMillis;
    public volatile RuntimeException failure;
    public volatile CountDownLatch gate;
    public volatile boolean lastLoadInTransaction;

    public void reset() {
        loads.set(0);
        version = "v1";
        delayMillis = 0;
        failure = null;
        gate = null;
    }

    public String load(String id) {
        loads.incrementAndGet();
        String seen = version;
        CountDownLatch latch = gate;
        try {
            if (latch != null && !latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("gate never opened");
            }
            Thread.sleep(delayMillis);
        }
        catch (InterruptedException ex) {
            throw new IllegalStateException(ex);
        }
        if (failure != null) {
            throw failure;
        }
        return id + ":" + seen;
    }
}
