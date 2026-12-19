package io.github.brucekp.rowdiff;

import io.github.brucekp.rowdiff.engine.Support.ConnectionFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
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
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, called, params) -> {
                        if (called.getName().equals(method)) {
                            throw new SQLException(message);
                        }
                        try {
                            return called.invoke(real, params);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }, args);
    }

    /** 跑一次完整运行：两端的连接都打不开。 */
    public static int executeOpeningFails(String message, String... args) {
        return CliMain.execute(factory -> () -> { throw new SQLException(message); }, args);
    }
}
