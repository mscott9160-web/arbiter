package com.arbiter.gateway;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Batches ledger events off the request path. The queue is bounded so a database
 * outage cannot exhaust memory: when full, new events are dropped and counted rather
 * than slowing or failing client requests. Pending events are flushed on shutdown.
 */
public final class AsyncLedgerWriter implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(AsyncLedgerWriter.class);
    static final int DEFAULT_CAPACITY = 10_000;

    private final LedgerEventStore store;
    private final int batchSize;
    private final int maxAttempts;
    private final LinkedBlockingQueue<LedgerEvent> queue;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        var thread = new Thread(runnable, "arbiter-ledger-writer");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong dropped = new AtomicLong();

    public AsyncLedgerWriter(LedgerEventStore store, int batchSize, Duration flushInterval, int maxAttempts) {
        this(store, batchSize, flushInterval, maxAttempts, DEFAULT_CAPACITY);
    }

    public AsyncLedgerWriter(
            LedgerEventStore store, int batchSize, Duration flushInterval, int maxAttempts, int capacity) {
        if (batchSize < 1 || maxAttempts < 1 || capacity < 1) {
            throw new IllegalArgumentException("batch size, max attempts and capacity must be positive");
        }
        this.store = store;
        this.batchSize = batchSize;
        this.maxAttempts = maxAttempts;
        this.queue = new LinkedBlockingQueue<>(capacity);
        scheduler.scheduleAtFixedRate(this::flushQuietly,
                flushInterval.toMillis(), flushInterval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Enqueues an event; returns false (and counts a drop) when the queue is full. */
    public boolean submit(LedgerEvent event) {
        if (closed.get()) {
            throw new IllegalStateException("ledger writer is closed");
        }
        if (!queue.offer(event)) {
            if (dropped.incrementAndGet() % 100 == 1) {
                LOGGER.error("Ledger queue full: dropping events ({} dropped so far). Is the database reachable?",
                        dropped.get());
            }
            return false;
        }
        if (queue.size() >= batchSize) {
            scheduler.execute(this::flushQuietly);
        }
        return true;
    }

    public synchronized void flushNow() {
        while (!queue.isEmpty()) {
            var batch = new ArrayList<LedgerEvent>(batchSize);
            queue.drainTo(batch, batchSize);
            try {
                writeWithRetry(batch);
            } catch (RuntimeException error) {
                // Put the batch back (as space allows) for the next scheduled attempt.
                batch.forEach(event -> {
                    if (!queue.offer(event)) {
                        dropped.incrementAndGet();
                    }
                });
                throw error;
            }
        }
    }

    public int pendingCount() {
        return queue.size();
    }

    public long droppedCount() {
        return dropped.get();
    }

    private void flushQuietly() {
        try {
            flushNow();
        } catch (RuntimeException error) {
            LOGGER.warn("Ledger flush failed; {} event(s) pending: {}", queue.size(), error.getMessage());
        }
    }

    private void writeWithRetry(List<LedgerEvent> batch) {
        RuntimeException lastError = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                store.writeBatch(List.copyOf(batch));
                return;
            } catch (RuntimeException error) {
                lastError = error;
            }
        }
        throw new IllegalStateException("ledger batch was not persisted after retries", lastError);
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            scheduler.shutdown();
            try {
                scheduler.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
            try {
                flushNow();
            } catch (RuntimeException error) {
                LOGGER.error("Ledger shutdown flush failed; {} event(s) lost: {}", queue.size(), error.getMessage());
            }
            scheduler.shutdownNow();
        }
    }
}
