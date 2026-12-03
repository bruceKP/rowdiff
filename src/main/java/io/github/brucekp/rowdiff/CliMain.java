package io.github.brucekp.rowdiff;

/** 入口。退出码约定：0=全一致 / 1=有差异 / 2=执行错误。 */
public final class CliMain {

    public static void main(String[] args) {
        System.exit(execute(args));
    }

    static int execute(String... args) {
        if (args.length == 1 && "--version".equals(args[0])) {
            System.out.println("rowdiff 0.1.0-SNAPSHOT");
            return 0;
        }
        System.err.println("用法待 Task 5 补齐");
        return 2;
    }
}