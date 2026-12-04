# WaitingQueue JMH benchmarks

These in-memory benchmarks use `WaitingQueue` from the selected YDB SDK table artifact. They measure queue behavior without database or gRPC calls.

| Workload | What one operation does |
|---|---|
| `acquireReleaseWithoutWaiters` | Acquires and returns one resource from a shared pool of 64 idle resources. |
| `cancelAndReplace` | Cancels a worker-owned waiter and queues a replacement while the only resource is held. A capacity refusal triggers a retry and increments a counter. |
| `handoffBurst` | Returns the same resource once per queued waiter and checks FIFO delivery. |
| `cancelBurstThenRelease` | Cancels all waiters and returns the held resource. |
| `cancelAndReplaceBurst` | Cancels the newest half of the waiters, fills those slots, and drains the queue. |

In the saturated replacement workload, the upstream queue retains cancelled waiters until the held resource returns. Its `cancelAndReplace` trial exhausts the retry budget. Use the original queue for the empty-queue, handoff, and cancel-all cases. Compare replacement throughput and p99 among versions that admit replacements.

## Build against an SDK revision

Use one SDK checkout per revision. Compare upstream `master` at `2f1ea5af` with the skip-list queue in this benchmark branch. Both builds use `2.5.2-SNAPSHOT`. Use `5d86a794` to reproduce the earlier measurements against upstream.

From this module directory, run the following in PowerShell with Maven on `PATH`. Point `$sdkRoot` at the SDK checkout to measure and `$env:JAVA_HOME` at a Java 8 JDK. Maven installs that revision's SDK into a separate local repository and writes its benchmark JAR to a directory named by the full commit hash.

```powershell
$benchmarkPom = (Resolve-Path 'pom.xml').Path
$sdkRoot = '<path-to-ydb-java-sdk-checkout>'
$env:JAVA_HOME = '<path-to-jdk-8>'

$revision = (git -C $sdkRoot rev-parse HEAD).Trim()
if (git -C $sdkRoot status --porcelain --untracked-files=no) {
    throw 'Commit or stash tracked SDK changes before recording a revision benchmark'
}
$sdkPom = Join-Path $sdkRoot 'pom.xml'
$sdkVersion = ([xml](Get-Content -LiteralPath $sdkPom -Raw)).project.version
$output = Join-Path ([IO.Path]::GetTempPath()) "ydb-waiting-queue/$revision"
$mavenRepo = Join-Path $output 'm2'

mvn -B -ntp -f $sdkPom "-Dmaven.repo.local=$mavenRepo" -pl 'bom,table' -am '-Dmaven.test.skip=true' clean install
if ($LASTEXITCODE -ne 0) { throw 'SDK install failed' }
mvn -B -ntp -f $benchmarkPom "-Dmaven.repo.local=$mavenRepo" "-Dsdk.version=$sdkVersion" clean package
if ($LASTEXITCODE -ne 0) { throw 'Benchmark package failed' }
Copy-Item -LiteralPath 'target/benchmarks.jar' -Destination (Join-Path $output 'benchmarks.jar')
```

## Run on Java 8 and 21

Set `$java` to the runtime's `java` executable. Use a distinct `$runLabel` per JDK so the JSON files from both runs are available for comparison. Each measurement uses two forks and a fixed 512 MiB heap. JMH runs throughput and sample time separately.

```powershell
$java = '<path-to-java-executable>'
$runLabel = 'jdk8-platform'
$jar = Join-Path $output 'benchmarks.jar'
$results = Join-Path $output $runLabel
New-Item -ItemType Directory -Force -Path $results | Out-Null
$options = @('-f', '2', '-wi', '3', '-w', '500ms', '-i', '4', '-r', '500ms',
    '-prof', 'gc', '-foe', 'true', '-rf', 'json')
$heap = '-Xms512m -Xmx512m'

foreach ($threads in 1, 8, 16) {
    $result = Join-Path $results "idle-$threads.json"
    & $java -jar $jar 'WaitingQueueBenchmark\.acquireReleaseWithoutWaiters$' @options `
        -t $threads -jvmArgsPrepend $heap -rff $result
    if ($LASTEXITCODE -ne 0) { throw "Idle benchmark failed at $threads threads" }
}
```

For SDK revisions that admit replacements, also run the saturated-queue case.

```powershell
foreach ($threads in 8, 16) {
    $result = Join-Path $results "parallel-$threads.json"
    & $java -jar $jar 'WaitingQueueParallelChurnBenchmark\.cancelAndReplace$' @options `
        -t $threads -p 'waiterCount=16,1000,4000' -jvmArgsPrepend $heap -rff $result
    if ($LASTEXITCODE -ne 0) { throw "Replacement benchmark failed at $threads threads" }
}
```

Select Java 21 for the empty-queue case with 16 virtual workers.

```powershell
$result = Join-Path $output 'jdk21-virtual-idle-16.json'
$virtual = "$heap -Djmh.executor=VIRTUAL -Djdk.virtualThreadScheduler.parallelism=16"
& $java -jar $jar 'WaitingQueueBenchmark\.acquireReleaseWithoutWaiters$' @options `
    -t 16 -jvmArgsPrepend $virtual -rff $result
if ($LASTEXITCODE -ne 0) { throw 'Virtual-thread benchmark failed' }
```

The throughput unit `ops/µs` is numerically equal to millions of operations per second. Read p99 from the `99.0` sample-time percentile in µs per operation. Divide `workerAllocatedBytes` by `workerAllocationOperations` for bytes per operation on supported platform workers. The GC profiler reports JVM-wide allocation per operation. Compare `falseRefusals` with `completedReplacements` in the throughput run. A worker cancels its own waiter before submitting the replacement, so a capacity refusal in this workload is false.
