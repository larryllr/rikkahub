# 宽 API Android 2.0.11

版本码 14，沿用原生版包名和签名。

- 打开对话、发送新消息或重试时，先确认旧任务是否仍可读取。接单回执丢失会查询原 ID，确认不存在时只允许用相同幂等键再提交一次。
- 已确认结束、不存在，或结果已完整保存的任务不再阻挡对话。连接仍不确定时保留原任务，提供恢复和停止操作，不创建替代任务。
- 设置首页和账号页都能检查更新、查看下载进度，并重新打开已校验的安装包。授权安装后可继续，通知权限关闭不影响应用内安装。安装仍由 Android 确认。

测试用 APK 使用 `tools/fixtures/update-qa/AndroidManifest.xml`，用 Android SDK 链接并用同一 Debug 证书签名，仅在隔离构建的 `androidTest/assets/kuan-update-qa.apk` 使用。不要安装此测试 APK，也不要将它复制进发布包。

只更新原生 Android 渠道和下载页。官方 Sub2API、经典版、启动器、DNS 和 Tunnel 不变。

[宽 API 下载中心](https://kuanapi.kuankuan.de5.net/dl)
