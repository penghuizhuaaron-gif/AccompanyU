## 代码风格
**Simplicity & Local Reasoning First：所有工程原则均服务于降低总体复杂度与局部推理成本。优先直接、显式、内聚的实现，不为假设性需求或形式合规引入抽象、包装、间接层及文件拆分。**

- Functional Core, Imperative Shell & SLAP：业务裁决集中于无 I/O、无锁、无全局可变状态的纯函数内核；副作用由壳层承担，主入口仅编排同一抽象层次的高阶步骤。
- Domain Modeling & Single Source of Truth：在边界将原始数据解析为可信领域类型，通过和类型、值对象及受控构造保证领域不变量；每项事实仅有一个权威来源，可计算状态默认派生而非存储。
- OCP & Data-Driven：分离稳定机制与易变规则；参数变体采用数据表，开放行为变体采用策略注册，封闭领域变体采用穷尽式匹配。
- Errors as Values：预期业务失败显式返回 Result / 和类型，正常缺失使用 Option / 可空类型；异常仅用于外部故障、程序缺陷等非正常路径，不以 try-catch 实现业务控制流。
- Minimal Surface & High Cohesion：默认最小可见性与最窄依赖，不透传宽泛上下文；将共同变化的规则、数据与行为就近组织，减少跨模块跳转与间接调用。

## 工作流程

新建或更新 SPEC 时遵循 `docs/specs/AGENTS.md` 中的写作规则与模板。

1. **新增功能或实质性变更**：新增功能，或显著改变现有功能的业务规则、对外接口或主要使用流程时，先在 `docs/specs/` 下新建或更新对应的 SPEC，经用户确认后再开始实现。
2. **小范围功能调整**：在现有功能内调整局部行为时，更新对应 SPEC 中受影响的内容，使其与实现一致。
3. **缺陷修复和重构**：修复实现与既有约定的偏差，或在保持约定行为的前提下重构代码，无需新建或更新 SPEC。

## 模块与变体约束
- 模块依赖：`:app` → `:character-memory` / `:llm` / `:text`；`:character-memory` → `:llm` / `:text`；`:llm` → `:text`。`:text` 为纯 Kotlin JVM 模块，禁止引入 Android 依赖。
- Debug / Release 隔离：调试工具、预置测试库与调试配置仅放 `debug` source set，不向 `main`/`release` 泄漏；改动隔离接口时同步维护 `debug` 与 `release` 两侧实现。

## 验证命令
- 单元测试：`.\gradlew.bat :text:test :llm:testDebugUnitTest :character-memory:testDebugUnitTest :app:testDebugUnitTest`
- Release 编译校验（涉及变体隔离或跨模块改动时必跑）：`.\gradlew.bat :app:compileReleaseKotlin`
- 仪器测试（需连接设备）：`.\gradlew.bat connectedDebugAndroidTest`
- 召回压测（需连接设备）：`pwsh -File .\scripts\recall-performance.ps1`

## 注意事项
- 不需要考虑向前兼容；数据库（`AppDb`、`CharacterDb`）版本变更直接删表重建，无需写迁移脚本，同步维护 `reset()` 即可。
- 新增依赖统一走 `gradle/libs.versions.toml`；构建脚本改动须兼容 Gradle Configuration Cache。
- `deepseek.xml` 与 `memory_debug_fixture.db*` 须保持排除在 Android 备份与设备迁移之外；本地 fixture JSON 不入库。
