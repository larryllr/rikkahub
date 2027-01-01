# 宽 API Android 2.0.18

版本码 21，沿用 2.0.17 原生渠道的包名和证书。

- ChatMessage 仅对助手回复开启数学步骤识别。启用 LaTeX 时，Markdown 和 MathSteps 将已闭合的无语言或纯文本代码块中带标题和块级公式的推导渲染成步骤。首行可切回原始代码块复制或下载，不改消息存储、历史或模型上下文。
- ChatList 与 ChatListPreview 在标题和搜索栏下方裁剪滚动正文，避免文字透过透明栏。
- 验证：MathStepsTest、MarkdownParagraphsTest、MarkdownUtilsTest 共 21 项通过。Android 15 模拟器通过亮暗主题的三步推导和原文切换测试、2.0.17 覆盖升级和冷启动检查。
- 回滚使用发布工具 withdraw 恢复上一版清单与下载页，不强制已安装用户降级。
