package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.engine.Support.TableResult;
import io.github.brucekp.rowdiff.engine.Support.TableStatus;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 控制台进度行：开始、块进度、结束三种输出，以及已完成的块比估算多 1 时的显示。 */
class ConsoleProgressSinkTest {

    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private final ConsoleProgressSink sink = new ConsoleProgressSink(List.of("orders", "customers"),
            new PrintStream(buffer, true, StandardCharsets.UTF_8));

    @Test
    void printsStartProgressAndFinishLines() {
        sink.began("customers");
        sink.planned("customers", 40);
        sink.chunkDone("customers", 9);
        sink.chunkDone("customers", 10);
        sink.finished("customers", result("customers", TableStatus.CONSISTENT, 200_000, 200_000, 0, null));

        assertEquals(List.of(
                "[2/2] 表 customers 开始比对",
                "[2/2] 表 customers 已比对 10/40 块（25%）",
                "[2/2] 表 customers：一致（源 200000 行 / 目标 200000 行，不一致块 0）"), lines());
    }

    /** 块进度每 10 块打一行；不足 10 块的部分由结束行交代。 */
    @Test
    void printsProgressEveryTenChunks() {
        sink.planned("orders", 45);
        for (long done = 1; done <= 23; done++) {
            sink.chunkDone("orders", done);
        }
        sink.finished("orders", result("orders", TableStatus.MISMATCH, 45_000, 44_990, 2, null));

        assertEquals(List.of(
                "[1/2] 表 orders 已比对 10/45 块（22%）",
                "[1/2] 表 orders 已比对 20/45 块（44%）",
                "[1/2] 表 orders：不一致（源 45000 行 / 目标 44990 行，不一致块 2）"), lines());
    }

    /**
     * 目标端在源端取完后还有剩余行：已完成的块比按行数估算的多 1（估算 9 块，实际 10 块），
     * 进度不能出现负数或超过 100% 的百分比。
     */
    @Test
    void progressToleratesOneMoreChunkThanEstimated() {
        sink.planned("orders", 9);
        sink.chunkDone("orders", 10);

        assertEquals(List.of("[1/2] 表 orders 已比对 10/9 块（100%）"), lines());
    }

    /** 没有收到估算（或估算为 0 块）时照样能显示进度，不能除零。 */
    @Test
    void progressHandlesMissingEstimate() {
        sink.chunkDone("customers", 10);

        assertEquals(List.of("[2/2] 表 customers 已比对 10/0 块（100%）"), lines());
    }

    /** 没有开始比对就出结果的表（缺表、失败）：结束行写明原因。 */
    @Test
    void failedAndMissingTablesShowTheReason() {
        sink.finished("orders", result("orders", TableStatus.MISSING_TABLE, -1, -1, -1, "目标端不存在"));
        sink.finished("customers", result("customers", TableStatus.FAILED, -1, -1, -1, "连接被拒绝"));

        assertEquals(List.of(
                "[1/2] 表 orders：表缺失（目标端不存在）",
                "[2/2] 表 customers：失败（连接被拒绝）"), lines());
    }

    /** 失败的表没有原因时写未知错误，不输出 null。 */
    @Test
    void failedTableWithoutReasonShowsUnknownError() {
        sink.finished("orders", result("orders", TableStatus.FAILED, -1, -1, -1, null));

        assertEquals(List.of("[1/2] 表 orders：失败（未知错误）"), lines());
    }

    /** 失败原因来自异常信息，可能带着连接地址：写出到控制台之前遮掉密码（//用户名:密码@主机 与 password= 参数）。 */
    @Test
    void failureReasonIsMaskedBeforeItIsPrinted() {
        sink.finished("orders", result("orders", TableStatus.FAILED, -1, -1, -1,
                "连接失败：jdbc:mysql://root:pw-s3cret@src:3306/demo?password=param-s3cret"));

        assertEquals(List.of("[1/2] 表 orders：失败（连接失败：jdbc:mysql://root:****@src:3306/demo?password=****）"),
                lines());
    }

    private static TableResult result(String table, TableStatus status, long sourceRows, long targetRows,
                                      long mismatchedChunks, String error) {
        return new TableResult(table, status, sourceRows, targetRows, mismatchedChunks,
                List.of(), false, error, 0, 0);
    }

    private List<String> lines() {
        return buffer.toString(StandardCharsets.UTF_8).lines().toList();
    }
}
