## 代码风格
**Simplicity & Local Reasoning First：所有工程原则均服务于降低总体复杂度与局部推理成本。优先直接、显式、内聚的实现，不为假设性需求或形式合规引入抽象、包装、间接层及文件拆分。**

- **Functional Core, Imperative Shell & SLAP**　业务裁决集中于无 I/O、无锁、无全局可变状态的纯函数内核。副作用由壳层承担，主入口仅编排同一抽象层次的高阶步骤。
- **Domain Modeling & Single Source of Truth**　在边界将原始输入校验并收敛为可信领域模型，借助语言惯用的类型约束或受控构造（如和类型、值对象、工厂校验）保证领域不变量，避免非法状态进入核心逻辑。每项事实仅有一个权威来源，可计算状态默认派生而非存储。
- **OCP & Data-Driven**　分离稳定机制与易变规则。参数变体采用数据表。开放行为变体在确有独立扩展需求时采用策略注册。封闭领域变体采用显式穷尽分支，优先依赖编译期穷尽检查，语言不支持时对未知分支显式失败。
- **Explicit Failure & Absence**　预期业务失败与正常缺失须在接口上显式表达，按语言与框架惯例选用返回值（如 Result、和类型、`(value, error)`、可空类型或 Option）。领域错误通过返回类型或框架约定的错误通道表达。异常或 panic 仅用于外部故障与程序缺陷，常规业务控制流使用显式分支处理。
- **Minimal Surface & High Cohesion**　默认最小可见性与最窄依赖，不透传宽泛上下文。将共同变化的规则、数据与行为就近组织，减少跨模块跳转与间接调用。
- **Idiomatic & Scoped Adoption**　所有原则均以目标语言及框架的惯用方式落地，避免为形式合规引入额外抽象（如在无此惯例的语言中自建 `Result` 或 `Option` 包装类）。在存量项目中仅于本次改动边界内局部收敛，公共接口与框架边界优先与既有约定保持一致。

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
