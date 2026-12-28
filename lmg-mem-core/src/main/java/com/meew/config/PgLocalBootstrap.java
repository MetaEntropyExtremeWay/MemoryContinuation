package com.meew.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 单机交付形态的本地 PG 引导：首启自动 initdb / 起库 / 建库，然后才放行 Spring 启动
 * （Flyway 随之自动建表）。开发形态（外部 PG）不走此路径。
 *
 * 触发条件：env LMG_MEM_PG_DIR 指向随包分发的便携 PG 根（含 bin/）；未设置则整体跳过。
 * 其余 env：
 *   LMG_MEM_PG_DATA  数据目录（缺省 &lt;pgDir&gt;/../data；不存在即首次启动）
 *   LMG_MEM_PG_PORT  PG 端口（缺省 5433）
 *   LMG_MEM_DB_NAME  库名（缺省 lmg_mem）
 *
 * 幂等：数据目录已初始化不重跑 initdb；库已存在不重跑 createdb；服务已在跑不重复 start。
 * 生命周期只管拉起不管停——停服由外层（包装脚本 / 服务管理）负责 pg_ctl stop。
 * Windows 先行（exe 后缀）；跨平台交付时再抽象命令名。
 */
public final class PgLocalBootstrap {

    private PgLocalBootstrap() {
    }

    public static void run() {
        String pgDir = System.getenv("LMG_MEM_PG_DIR");
        if (pgDir == null || pgDir.isBlank()) {
            return; // dev 模式：外部管理 PG
        }
        Path bin = Path.of(pgDir, "bin");
        Path data = Path.of(System.getenv().getOrDefault("LMG_MEM_PG_DATA", Path.of(pgDir).resolveSibling("data").toString()));
        String port = System.getenv().getOrDefault("LMG_MEM_PG_PORT", "5433");
        String dbName = System.getenv().getOrDefault("LMG_MEM_DB_NAME", "lmg_mem");
        Path log = data.resolveSibling("pg-bootstrap.log");

        try {
            if (!Files.exists(data.resolve("PG_VERSION"))) {
                info("first boot: initdb -> " + data);
                run(bin, "initdb", "-D", data.toString(), "-U", "lmg", "-A", "trust",
                        "--locale=C", "--encoding=UTF8");
                Files.writeString(data.resolve("postgresql.conf"),
                        Files.readString(data.resolve("postgresql.conf"), StandardCharsets.UTF_8)
                                + "\nport = " + port + "\nlisten_addresses = '127.0.0.1'\n",
                        StandardCharsets.UTF_8);
            }
            if (!isRunning(bin, data)) {
                info("starting pg on 127.0.0.1:" + port);
                run(bin, "pg_ctl", "-D", data.toString(), "-l", log.toString(), "-w", "start");
            }
            waitReady(bin, port);
            ensureDatabase(bin, port, dbName);
            // 端口单一来源：bootstrap 定的端口直接成为 Spring 数据源（system property 优先于 application.yml）
            System.setProperty("spring.datasource.url",
                    "jdbc:postgresql://127.0.0.1:" + port + "/" + dbName);
            info("ready: 127.0.0.1:" + port + "/" + dbName);
        } catch (Exception e) {
            throw new IllegalStateException("[pg-bootstrap] failed: " + e.getMessage(), e);
        }
    }

    private static boolean isRunning(Path bin, Path data) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command(bin, "pg_ctl", "-D", data.toString(), "status"))
                .redirectErrorStream(true).start();
        boolean finished = p.waitFor(30, TimeUnit.SECONDS);
        return finished && p.exitValue() == 0;
    }

    private static void waitReady(Path bin, String port) throws Exception {
        for (int i = 0; i < 60; i++) {
            Process p = new ProcessBuilder(command(bin, "psql", "-h", "127.0.0.1", "-p", port,
                            "-U", "lmg", "-d", "postgres", "-tAc", "SELECT 1"))
                    .redirectErrorStream(true).start();
            if (p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0) {
                return;
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("pg not ready on 127.0.0.1:" + port + " after 30s");
    }

    private static void ensureDatabase(Path bin, String port, String dbName) throws Exception {
        Process p = new ProcessBuilder(command(bin, "psql", "-h", "127.0.0.1", "-p", port, "-U", "lmg",
                        "-d", "postgres", "-tAc", "SELECT 1 FROM pg_database WHERE datname='" + dbName + "'"))
                .redirectErrorStream(true).start();
        if (!p.waitFor(10, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IllegalStateException("psql db-exists check timed out");
        }
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!out.contains("1")) {
            info("creating database " + dbName);
            run(bin, "createdb", "-h", "127.0.0.1", "-p", port, "-U", "lmg", dbName);
        }
    }

    private static void run(Path bin, String tool, String... args) throws IOException, InterruptedException {
        List<String> cmd = command(bin, tool, args);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IllegalStateException(tool + " timed out: " + String.join(" ", cmd));
        }
        if (p.exitValue() != 0) {
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            throw new IllegalStateException(tool + " failed (" + p.exitValue() + "): " + out);
        }
    }

    private static List<String> command(Path bin, String tool, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(bin.resolve(tool + ".exe").toString());
        cmd.addAll(List.of(args));
        return cmd;
    }

    private static void info(String msg) {
        System.out.println("[pg-bootstrap] " + msg);
    }
}
