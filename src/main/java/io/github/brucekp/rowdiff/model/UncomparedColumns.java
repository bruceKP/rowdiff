package io.github.brucekp.rowdiff.model;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.ArrayList;
import java.util.List;

/**
 * 一张表里没有参与比对的列，按原因分四类；四类都为空表示这张表的列全部参与了比对。
 * 列名用所在端的写法：两端都有的列（默认跳过的大对象列、被忽略的列）与差异明细一样用源端的写法，
 * 只有目标端才有的列用目标端的写法。
 */
public record UncomparedColumns(List<String> onlySource, List<String> onlyTarget,
                                List<String> lobSkipped, List<String> ignored) {

    /** 没有未比对的列。 */
    public static final UncomparedColumns NONE = new UncomparedColumns(List.of(), List.of(), List.of(), List.of());

    public UncomparedColumns {
        onlySource = List.copyOf(onlySource);
        onlyTarget = List.copyOf(onlyTarget);
        lobSkipped = List.copyOf(lobSkipped);
        ignored = List.copyOf(ignored);
    }

    /** 四类是否都为空，即这张表的列全部参与了比对。不写进报告的数据块：那里面只需要四组列名。 */
    @JsonIgnore
    public boolean isEmpty() {
        return onlySource.isEmpty() && onlyTarget.isEmpty() && lobSkipped.isEmpty() && ignored.isEmpty();
    }

    /**
     * 两端加载好的列定义与比对选项 → 没有参与比对的列。
     * 比对的列是两端都有的列（按名称匹配，不区分大小写，见 Support.TablePair.align），其余的列只在一端存在，顺序跟所在端的列顺序。
     * 两端都有的列里：被 --ignore-columns 排除的记为忽略（使用者明确指定的优先，同时是大对象列时不再重复列出）；
     * 没有被排除、而大对象开关关着时默认跳过的大对象列记为默认跳过。大对象与忽略都按源端的列定义判断，与比对时的口径一致。
     */
    public static UncomparedColumns of(TableSpec source, TableSpec target, NormalizeOptions opts) {
        List<String> onlySource = new ArrayList<>();
        List<String> lobSkipped = new ArrayList<>();
        List<String> ignored = new ArrayList<>();
        for (ColumnSpec column : source.columns()) {
            if (!present(target.columns(), column.name())) {
                onlySource.add(column.name());
            } else if (opts.ignores(column.name())) {
                ignored.add(column.name());
            } else if (!opts.includeLob() && column.isLob()) {
                lobSkipped.add(column.name());
            }
        }
        List<String> onlyTarget = new ArrayList<>();
        for (ColumnSpec column : target.columns()) {
            if (!present(source.columns(), column.name())) {
                onlyTarget.add(column.name());
            }
        }
        return new UncomparedColumns(onlySource, onlyTarget, lobSkipped, ignored);
    }

    /** 这一端的列里有没有这个名字的列：按名称匹配，不区分大小写。 */
    private static boolean present(List<ColumnSpec> columns, String name) {
        return columns.stream().anyMatch(column -> column.name().equalsIgnoreCase(name));
    }

    /**
     * 报告数据块（JSON）里的取舍：{@code @JsonInclude(value = CUSTOM, valueFilter = 本类)} 用在持有它的属性上，
     * 序列化时 Jackson 用本类的实例调用 {@code equals(值)}，相等则不写出这一项——四类都为空时不写，
     * 没有未比对列的报告因此不因这一项多出一个字节。
     */
    public static final class EmptyFilter {

        @Override
        public boolean equals(Object other) {
            return other instanceof UncomparedColumns columns && columns.isEmpty();
        }

        @Override
        public int hashCode() {
            return 0;
        }
    }
}
