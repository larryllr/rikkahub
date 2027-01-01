# 宽 API Android 2.0.19

版本码 22，延续 2.0.18 原生渠道、应用 ID 和签名。Android 8.0 及以上。仅更新原生渠道，经典版独立维护。

## 请求和统计

- Work 在直连与后台任务中传递同一对话 UUID。Responses 保留 prompt_cache_key，Chat 的 conversation_id 在切换请求协议、断线续接时仍按会话生成。每条回复有独立的任务 ID。不同会话、不同账号和不同模型不要求共享上游状态。
- OpenAI 两种协议的流式和非流式解析统一处理嵌套缓存字段和常见兼容字段。仅当上游明确返回非负读数、输入为正数且命中量不超过输入时，计入实测分母。未返回、估算、无法核实的历史用量不是一次实测零命中。
- 统计页的命中率 = 实测请求的缓存读取 token 总数 / 同一批请求的输入 token 总数。跨模型按输入量加权，不平均各轮百分比。原有历史输入、输出与缓存总数保留。模型排行条仍代表总用量，命中率列在条下方。
- 网页通道没有上游实测缓存读数，详情显示估算，统计不将其视为零命中。本地统计不负责扣款，不回写账单。模型、指令、工具或早期历史变化，缓存过期、首轮或短输入都可能导致未命中。

## 数据和回滚

Room 34 到 35 原表新增可空的 cache_reported 和 background_key，并为后者建唯一索引。旧行的两个字段均为空。普通请求不限次数；服务器任务按提供商和回复 UUID 去重，未完成的中间快照不抢占最终统计。重连不触发重新提交，也不在统计路径请求上游。

下载渠道可用 publish_kuan_android.py withdraw 恢复上一版清单和下载页。不要强制降级已打开过 35 版数据库的应用；不能通过清除数据或卸载恢复历史，必要时应发版本码更高的兼容修复。

## 验收

- 设备：KuanNativeContractTest、UsageRecordDAOTest、Migration_34_35_Test、CacheStatsTest。覆盖同一会话两轮真实编码的请求前缀、工具结构、显式冷缓存、缺测、网页估算、断线继续、重复领取、跨模型加权、旧版迁移和日/月查询。
- JVM：UsageRecorderTest、KuanContractsTest、KuanWebContextTest、ChatCompletionsUsageParsingTest、ResponseApiStreamDecoderTest。旧 Moonshot 和工具 schema 用例直接调用构造函数，不再依赖 JVM 的 Kotlin internal 方法名。
- 如需复核网络请求，仅在隔离模拟器的 androidTest 中指定 exportCacheProbe=true，导出固定合成样本，不含鉴权头、密钥或用户内容。不应向生产请求发送真实聊天记录来做基准测试。
