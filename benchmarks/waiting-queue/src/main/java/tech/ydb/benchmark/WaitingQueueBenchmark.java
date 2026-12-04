package tech.ydb.benchmark;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.infra.BenchmarkParams;

import tech.ydb.table.impl.pool.WaitingQueue;

public class WaitingQueueBenchmark {
    @State(Scope.Benchmark)
    public static class IdlePool {
        @Param({"64"})
        public int poolSize;

        private WaitingQueue<Object> queue;

        @Setup(Level.Trial)
        public void prepare(BenchmarkParams params) {
            if (params.getThreads() > poolSize) {
                throw new IllegalArgumentException("Pool must have at least one resource per worker");
            }
            queue = new WaitingQueue<>(new ResourceHandler(), poolSize);
            List<Object> held = new ArrayList<>(poolSize);
            for (int i = 0; i < poolSize; i++) {
                held.add(acquire(queue).join());
            }
            for (Object resource : held) {
                queue.release(resource);
            }
        }

        @TearDown(Level.Trial)
        public void finish() {
            try {
                require(queue.getWaitingCount() == 0 && queue.getIdleCount() == poolSize
                        && queue.getUsedCount() == 0, "Idle pool was not restored");
            } finally {
                queue.close();
            }
        }
    }

    @State(Scope.Thread)
    public static class FullWaitQueue {
        @Param({"1000", "4000"})
        public int waiterCount;

        private WaitingQueue<Object> queue;
        private Object resource;
        private List<CompletableFuture<Object>> waiters;

        @Setup(Level.Iteration)
        public void fill() {
            queue = new WaitingQueue<>(new ResourceHandler(), 1);
            queue.updateLimits(1, waiterCount);
            resource = acquire(queue).join();
            waiters = new ArrayList<>(waiterCount);
            for (int i = 0; i < waiterCount; i++) {
                CompletableFuture<Object> waiter = acquire(queue);
                require(!waiter.isDone(), "Waiter was not enqueued");
                waiters.add(waiter);
            }
        }

        @TearDown(Level.Iteration)
        public void close() {
            try {
                require(queue.getWaitingCount() == 0 && queue.getIdleCount() == 1,
                        "Queue did not drain to one idle resource");
            } finally {
                queue.close();
            }
        }
    }

    @Benchmark
    @BenchmarkMode({Mode.Throughput, Mode.SampleTime})
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public void acquireReleaseWithoutWaiters(IdlePool pool, WorkerAllocations allocations) {
        Object resource = acquire(pool.queue).getNow(null);
        require(resource != null, "Expected an idle resource without waiting");
        pool.queue.release(resource);
        allocations.recordOperation();
    }

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @OutputTimeUnit(TimeUnit.MILLISECONDS)
    public void handoffBurst(FullWaitQueue pool) {
        drain(pool);
    }

    private static void drain(FullWaitQueue pool) {
        for (CompletableFuture<Object> waiter : pool.waiters) {
            pool.queue.release(pool.resource);
            require(waiter.getNow(null) == pool.resource, "Expected FIFO handoff of the held resource");
        }
        pool.queue.release(pool.resource);
    }

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @OutputTimeUnit(TimeUnit.MILLISECONDS)
    public void cancelAndReplaceBurst(FullWaitQueue pool) {
        int firstCancelled = pool.waiterCount / 2;
        for (int i = pool.waiterCount - 1; i >= firstCancelled; i--) {
            require(pool.waiters.get(i).cancel(false), "Waiter completed before cancellation");
        }
        for (int i = firstCancelled; i < pool.waiterCount; i++) {
            CompletableFuture<Object> replacement = acquire(pool.queue);
            require(!replacement.isDone(), "Cancelled waiters still occupy queue capacity");
            pool.waiters.set(i, replacement);
        }
        drain(pool);
    }

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @OutputTimeUnit(TimeUnit.MILLISECONDS)
    public void cancelBurstThenRelease(FullWaitQueue pool) {
        for (int i = pool.waiters.size() - 1; i >= 0; i--) {
            require(pool.waiters.get(i).cancel(false), "Waiter completed before cancellation");
        }
        pool.queue.release(pool.resource);
    }

    private static CompletableFuture<Object> acquire(WaitingQueue<Object> queue) {
        CompletableFuture<Object> future = new CompletableFuture<>();
        queue.acquire(future);
        return future;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    private static final class ResourceHandler implements WaitingQueue.Handler<Object> {
        @Override
        public CompletableFuture<Object> create() {
            return CompletableFuture.completedFuture(new Object());
        }

        @Override
        public void destroy(Object resource) {
        }
    }
}
