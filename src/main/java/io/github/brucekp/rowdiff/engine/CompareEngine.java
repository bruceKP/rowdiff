package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.engine.Support.CompareOptions;
import io.github.brucekp.rowdiff.engine.Support.ConnectionFactory;
import io.github.brucekp.rowdiff.engine.Support.TablePair;
import io.github.brucekp.rowdiff.engine.Support.TableResult;
import io.github.brucekp.rowdiff.engine.Support.TableStatus;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/**
 * 表级并行 + 查询级限流（spec §6.4）。每张表一个任务，跑在虚拟线程上，各自打开两端的连接；
 * 所有表的查询共用一个信号量，同时执行的查询数不超过 maxConnections，避免压垮数据库。
 */
public final class CompareEngine {

    private final int chunkSize;
    private final int parallel;
    private final int maxConnections;

    public CompareEngine(int chunkSize, int parallel, int maxConnections) {
        this.chunkSize = chunkSize;
        this.parallel = parallel;
        this.maxConnections = maxConnections;
    }

    /**
     * 比对多张表，结果顺序与入参一致。同时在比的表最多 parallel 张，其余排队。
     * 比对过程中的失败由 {@link TableComparator} 隔离到本表；连接打不开这类比对之外的失败同样只把本表标成 FAILED。
     */
    public List<TableResult> run(List<TablePair> tables, Dialect sourceDialect, Dialect targetDialect,
                                 ConnectionFactory sourceFactory, ConnectionFactory targetFactory,
                                 CompareOptions opts, ProgressSink sink) throws Exception {
        Semaphore connLimit = new Semaphore(maxConnections);
        // 固定大小的虚拟线程池：同时执行的任务数就是池的大小，多出的任务排队
        try (ExecutorService executor =
                     Executors.newFixedThreadPool(parallel, Thread.ofVirtual().name("rowdiff-", 0).factory())) {
            List<Future<TableResult>> futures = new ArrayList<>();
            for (TablePair table : tables) {
                futures.add(executor.submit(() -> compareTable(table, sourceDialect, targetDialect,
                        sourceFactory, targetFactory, opts, sink, connLimit)));
            }
            List<TableResult> results = new ArrayList<>();
            for (Future<TableResult> future : futures) {
                results.add(await(future));
            }
            return results;
        }
    }

    private TableResult compareTable(TablePair table, Dialect sourceDialect, Dialect targetDialect,
                                     ConnectionFactory sourceFactory, ConnectionFactory targetFactory,
                                     CompareOptions opts, ProgressSink sink, Semaphore connLimit) {
        TableResult result = null;
        try (Connection source = sourceFactory.open(); Connection target = targetFactory.open()) {
            result = new TableComparator(chunkSize).compare(table, sourceDialect, source, targetDialect, target,
                    opts, sink, connLimit);
        } catch (Exception e) {
            // 还没有结果就出了异常：比对之外的失败（如连接打不开），只把本表标成 FAILED。
            // 比对过程中的失败已由 TableComparator 记为本表的结果，不会走到这里
            if (result == null) {
                result = TableResult.notCompared(table.table(), TableStatus.FAILED,
                        e.getMessage() == null ? e.toString() : e.getMessage());
            }
            // 已有结果：异常来自比对成功之后关闭连接，不改写这张表的结果
        }
        return result;
    }

    private static TableResult await(Future<TableResult> future) throws Exception {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            throw e.getCause() == null ? e : new RuntimeException(e.getCause());
        }
    }
}
