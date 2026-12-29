package tricatch.oe.proxy.event;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single shared queue for HttpEvents
 * Request → HttpEvent → EventQueue → WorkerPool
 */
public class EventQueue {

    private static final int DEFAULT_CAPACITY = 1000;

    /** What the bodies waiting may take together: the count alone would allow a gigabyte. */
    private static final long DEFAULT_MAX_BODY_BYTES = 64L * 1024 * 1024;

    private final BlockingQueue<HttpEvent> queue;
    private final long maxBodyBytes;
    private final AtomicLong bodyBytes = new AtomicLong();

    public EventQueue() {
        this(DEFAULT_CAPACITY);
    }

    public EventQueue(int capacity) {
        this(capacity, DEFAULT_MAX_BODY_BYTES);
    }

    EventQueue(int capacity, long maxBodyBytes) {
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.maxBodyBytes = maxBodyBytes;
    }

    /**
     * Enqueue HttpEvent (non-blocking). One without a body is only refused when the queue is full.
     * @return true if offered successfully, false if queue full
     */
    public boolean offer(HttpEvent event) {
        long size = size(event);
        if (size > 0 && bodyBytes.addAndGet(size) > maxBodyBytes) {
            bodyBytes.addAndGet(-size);
            return false;
        }
        if (queue.offer(event)) return true;
        bodyBytes.addAndGet(-size);
        return false;
    }

    /**
     * Take HttpEvent (blocking)
     */
    public HttpEvent take() throws InterruptedException {
        HttpEvent event = queue.take();
        bodyBytes.addAndGet(-size(event));
        return event;
    }

    void clear() {
        for (HttpEvent event; (event = queue.poll()) != null; ) bodyBytes.addAndGet(-size(event));
    }

    private static long size(HttpEvent event) {
        return event.getBody() == null ? 0 : event.getBody().length;
    }

    /**
     * Get current queue size
     */
    public int size() {
        return queue.size();
    }
}
