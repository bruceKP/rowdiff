package io.github.brucekp.rowdiff;

import io.github.brucekp.rowdiff.engine.Support.ConnectionFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;

/**
 * 测试辅助：给 CliMain 的一次完整运行注入连接故障。
 * 带连接工厂装饰器的入口只在包内可见，所以这个辅助类与 CliMain 同一个包。
 */
public final class ConnectionFaults {

    private ConnectionFaults() {}

    /**
     * 跑一次完整运行：两端的连接在调用名为 method 的方法时抛 SQLException，其余照常。
     * 关闭时抛异常传 "close"；让比对的第一条查询失败传 "createStatement"。
     */
    public static int execute(String method, String message, String... args) {
        return CliMain.execute(factory -> () -> {
            Connection real = factory.open();
            return proxy(real, Connection.class, (called, params) -> {
                if (called.getName().equals(method)) {
                    throw new SQLException(message);
                }
                return called.invoke(real, params);
            });
        }, args);
    }

    /**
     * 跑一次完整运行：读取表 broken 的元数据时，两端的连接抛 SQLException（message），其余的表照常。
     * 元数据接口里按表名取信息的方法（getTables、getColumns、getPrimaryKeys）第三个参数是表名：
     * 表名等于 broken 的调用抛异常，相当于对这一张表没有权限。
     */
    public static int executeMetadataReadFails(String broken, String message, String... args) {
        return CliMain.execute(factory -> () -> {
            Connection real = factory.open();
            return proxy(real, Connection.class, (called, params) -> {
                if (!called.getName().equals("getMetaData")) {
                    return called.invoke(real, params);
                }
                DatabaseMetaData metadata = (DatabaseMetaData) called.invoke(real, params);
                return proxy(metadata, DatabaseMetaData.class, (query, values) -> {
                    if (query.getName().startsWith("get") && values != null && values.length > 2
                            && broken.equals(values[2])) {
                        throw new SQLException(message);
                    }
                    return query.invoke(metadata, values);
                });
            });
        }, args);
    }

    /** 跑一次完整运行：两端的连接都打不开。 */
    public static int executeOpeningFails(String message, String... args) {
        return CliMain.execute(factory -> () -> { throw new SQLException(message); }, args);
    }

    /**
     * target 的代理：每个方法调用交给 handler；target 上的方法抛出的异常原样往外抛，
     * 不被 InvocationTargetException 包一层。
     */
    @SuppressWarnings("unchecked")
    private static <T> T proxy(T target, Class<T> type, Handler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (instance, method, params) -> {
                    try {
                        return handler.call(method, params);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** 代理上的一个方法调用：method 是被调用的方法，params 是实参。 */
    @FunctionalInterface
    private interface Handler {
        Object call(Method method, Object[] params) throws Exception;
    }
}
