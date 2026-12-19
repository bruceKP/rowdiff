package io.github.brucekp.rowdiff;

import io.github.brucekp.rowdiff.engine.Support.TableResult;
import io.github.brucekp.rowdiff.engine.Support.TableStatus;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 退出码终版（纯函数，不连数据库）：有表失败、且没有任何表不一致或缺表 → 2；
 * 否则只要有表不是一致 → 1；全部一致 → 0。装配、连接、读写文件出错的 2 不经过这个函数。
 */
class CliExitCodeTest {

    /** 只有表失败（没有主键、主键对不上、表名匹配到多张表、比对中途出错都记为失败）：2，不是 1。 */
    @Test
    void onlyFailedTablesExitTwo() {
        assertEquals(2, CliMain.exitCode(List.of(result(TableStatus.FAILED))));
        // 失败的表旁边有一致的表，仍然按失败算
        assertEquals(2, CliMain.exitCode(List.of(result(TableStatus.FAILED), result(TableStatus.CONSISTENT))));
    }

    /** 既有表失败又有表不一致：有差异就按差异报，失败不把退出码升级成 2。 */
    @Test
    void failedTableTogetherWithMismatchedTableExitsOne() {
        assertEquals(1, CliMain.exitCode(List.of(result(TableStatus.FAILED), result(TableStatus.MISMATCH))));
    }

    /** 既有表失败又有表缺失：同样按 1。 */
    @Test
    void failedTableTogetherWithMissingTableExitsOne() {
        assertEquals(1, CliMain.exitCode(List.of(result(TableStatus.FAILED), result(TableStatus.MISSING_TABLE))));
    }

    /** 只有表不一致：1。 */
    @Test
    void onlyMismatchedTablesExitOne() {
        assertEquals(1, CliMain.exitCode(List.of(result(TableStatus.MISMATCH), result(TableStatus.CONSISTENT))));
    }

    /** 只有表缺失：1。 */
    @Test
    void onlyMissingTablesExitOne() {
        assertEquals(1, CliMain.exitCode(List.of(result(TableStatus.MISSING_TABLE))));
    }

    /** 全部一致：0。 */
    @Test
    void allConsistentExitsZero() {
        assertEquals(0, CliMain.exitCode(List.of(result(TableStatus.CONSISTENT), result(TableStatus.CONSISTENT))));
    }

    /** 退出码只看每张表的状态，行数、块数与明细随便填。 */
    private static TableResult result(TableStatus status) {
        return new TableResult("t", status, 0, 0, 0, List.of(), false, "原因", 0, 0);
    }
}
