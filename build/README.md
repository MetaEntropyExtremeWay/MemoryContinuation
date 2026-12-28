# lmg-mem 构建产物

本目录是 lmg-mem 工程的构建目录：`lmg/` 是实际打包产物，`intermediates/` 是可再生的
构建中间件（可忽略），一级其余文件就地维护（构建脚本不删）。

## lmg/lmg-mem/（jpackage app-image）

自带 JRE 的 lmg-mem 记忆服务完整运行时：`lmg-mem.exe` + `runtime/` + `app/<fat jar>`。
目标机零安装（无需 JDK）。构建入口 `scripts\build-mem.ps1`（`-SkipBuild` 跳过 mvn 复用
target 里最新的 jar）。

- 单件首启自检：`scripts\firstboot-mem.ps1`（独立端口 8081/5435 + 全新临时数据目录 →
  health 断言 → 自动清场）
- 交付组合：本产物即交付包里的 `mem/`，与主程序 / 便携 PG / MCP 桥组合（各产物分别由各自仓库构建）
