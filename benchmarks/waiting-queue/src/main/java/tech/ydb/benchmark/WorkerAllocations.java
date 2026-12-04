package tech.ydb.benchmark;

import java.lang.management.ManagementFactory;

import com.sun.management.ThreadMXBean;
import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

@State(Scope.Thread)
@AuxCounters(AuxCounters.Type.EVENTS)
public class WorkerAllocations {
    private static final ThreadMXBean BEAN = allocationBean();

    public long workerAllocatedBytes;
    public long workerAllocationOperations;
    private long startBytes;
    private long operations;

    @Setup(Level.Iteration)
    public void beforeIteration() {
        operations = 0;
        startBytes = threadAllocatedBytes();
    }

    @TearDown(Level.Iteration)
    public void afterIteration() {
        long endBytes = threadAllocatedBytes();
        if (startBytes >= 0 && endBytes >= startBytes) {
            workerAllocatedBytes = endBytes - startBytes;
            workerAllocationOperations = operations;
        }
    }

    public void recordOperation() {
        operations++;
    }

    private static long threadAllocatedBytes() {
        return BEAN == null ? -1 : BEAN.getThreadAllocatedBytes(Thread.currentThread().getId());
    }

    private static ThreadMXBean allocationBean() {
        java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        if (!(bean instanceof ThreadMXBean)) {
            return null;
        }
        ThreadMXBean allocationBean = (ThreadMXBean) bean;
        if (!allocationBean.isThreadAllocatedMemorySupported()) {
            return null;
        }
        if (!allocationBean.isThreadAllocatedMemoryEnabled()) {
            allocationBean.setThreadAllocatedMemoryEnabled(true);
        }
        return allocationBean;
    }
}
