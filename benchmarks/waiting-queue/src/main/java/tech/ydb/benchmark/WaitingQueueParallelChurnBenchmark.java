package tech.ydb.benchmark;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.AuxCounters;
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
import org.openjdk.jmh.infra.ThreadParams;

import tech.ydb.core.StatusCode;
import tech.ydb.core.UnexpectedResultException;
import tech.ydb.table.impl.pool.WaitingQueue;

@BenchmarkMode({Mode.Throughput, Mode.SampleTime})
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class WaitingQueueParallelChurnBenchmark {
    private static final int MAX_ATTEMPTS = 1024;

    @State(Scope.Benchmark)
    public static class Pool {
        @Param({"1000", "4000"})
        public int waiterCount;

        private WaitingQueue<Object> queue;
        private Object held;
        private List<CompletableFuture<Object>> waiters;
        private Worker[] workers;

        @Setup(Level.Trial)
        public void fill(BenchmarkParams params) {
            if (params.getThreads() > waiterCount) {
                throw new IllegalArgumentException("Each worker needs its own waiter");
            }
            queue = new WaitingQueue<>(new WaitingQueue.Handler<Object>() {
                @Override
                public CompletableFuture<Object> create() {
                    return CompletableFuture.completedFuture(new Object());
                }

                @Override
                public void destroy(Object resource) {
                }
            }, 1);
            queue.updateLimits(1, waiterCount);
            held = request(queue).join();
            workers = new Worker[params.getThreads()];
            waiters = new ArrayList<>(waiterCount);
            for (int i = 0; i < waiterCount; i++) {
                CompletableFuture<Object> waiter = request(queue);
                require(!waiter.isDone(), "Initial waiter was not queued");
                waiters.add(waiter);
            }
            require(queue.getWaitingCount() == waiterCount, "Expected a full queue");
        }

        @TearDown(Level.Trial)
        public void drain() {
            try {
                require(queue.getWaitingCount() == waiterCount, "An active waiter was lost");
                for (int i = 0; i <= waiterCount; i++) {
                    queue.release(held);
                }
                for (int i = 0; i < waiterCount - workers.length; i++) {
                    require(waiters.get(i).getNow(null) == held, "An original waiter did not receive the resource");
                }
                for (Worker worker : workers) {
                    require(worker.waiter.getNow(null) == held, "A replacement did not receive the resource");
                }
                require(queue.getIdleCount() == 1 && queue.getWaitingCount() == 0, "Pool did not drain");
            } finally {
                queue.close();
            }
        }
    }

    @State(Scope.Thread)
    public static class Worker {
        private CompletableFuture<Object> waiter;

        @Setup(Level.Trial)
        public void bind(Pool pool, ThreadParams params) {
            int thread = params.getThreadIndex();
            waiter = pool.waiters.get(pool.waiterCount - 1 - thread);
            pool.workers[thread] = this;
        }
    }

    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class Counters {
        public long completedReplacements;
        public long falseRefusals;
        public long replacementsWithRefusal;
    }

    @Benchmark
    public void cancelAndReplace(Pool pool, Worker worker, Counters counters, WorkerAllocations allocations) {
        require(worker.waiter.cancel(false), "Expected to cancel the worker's own waiter");
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            CompletableFuture<Object> replacement = request(pool.queue);
            if (!replacement.isDone()) {
                worker.waiter = replacement;
                counters.completedReplacements++;
                allocations.recordOperation();
                if (attempt > 0) {
                    counters.replacementsWithRefusal++;
                }
                return;
            }
            requireCapacityRefusal(replacement);
            // Every worker starts a replacement only after cancelling the waiter it owns.
            // Therefore one live slot belongs to this worker until a replacement is admitted.
            counters.falseRefusals++;
        }
        throw new IllegalStateException("No replacement admitted after " + MAX_ATTEMPTS + " attempts");
    }

    private static void requireCapacityRefusal(CompletableFuture<Object> future) {
        try {
            future.join();
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof UnexpectedResultException
                    && ((UnexpectedResultException) cause).getStatus().getCode() == StatusCode.CLIENT_RESOURCE_EXHAUSTED) {
                return;
            }
            throw e;
        }
        throw new IllegalStateException("The held resource should not be available during the benchmark");
    }

    private static CompletableFuture<Object> request(WaitingQueue<Object> queue) {
        CompletableFuture<Object> future = new CompletableFuture<>();
        queue.acquire(future);
        return future;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
