# Gradle 验证记录

## 运行信息

- 日期：2026-12-30
- 命令：`gradlew.bat --no-daemon testDebugUnitTest lintDebug --stacktrace`
- Java：Temurin JDK 17.0.21.1
- Java 路径：`E:\work\temurin-17\jdk-17.0.21.1+2`
- Android SDK：`C:\Users\zoujie\AppData\Local\Android\Sdk`
- Gradle Wrapper：8.10.2
- Android Gradle Plugin：8.7.3

## 结果

- 状态：`BUILD SUCCESSFUL`
- 耗时：2 分 45 秒
- 执行任务：34 个
- 单元测试：`testDebugUnitTest` 通过
- 静态检查：`lintDebug` 通过
- 差异检查：`git diff --check` 通过

## 产物

- Lint 报告：`app/build/reports/lint-results-debug.html`
- 本次验证针对 Snackbar 和 Widget 两处 Kotlin 修改。

## 环境排查记录

系统 Java 8 无法满足 Android Gradle Plugin 的运行要求。DBeaver 自带的 Java 11 是精简 JRE，缺少 `java.instrument`，无法启动 Gradle Daemon。使用完整 Temurin JDK 17 后验证成功。
