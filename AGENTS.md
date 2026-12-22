# KoTandem

在此仓库设计、实现、修改或审查代码与工程规范时，先读取并执行项目专属 [$kotandem-development](.agents/skills/kotandem-development/SKILL.md)。即使会话尚未自动发现 Skill，也直接读取仓库内文件。

- [代码与分包规范](docs/engineering/coding.md)是强制规则。Kotlin 默认公开时省略 `public`。同一 `.kt` 文件中的多个紧密相关的顶层类型各用普通 `/** 职责说明 */`。其余手写具名类型的 KDoc 前三项依次为 `Project Name: KoTandem`、`Class Name: 实际类名`、`Description: 具体职责`，不加列表符号。
- 编写 Kotlin 前确认模块、源集、职责包和依赖方向。修改后执行规范检查和影响范围内的测试，报告未验证项。
- 区分架构规划与现有实现。保持最小改动，不改生成目录或第三方源码来绕过规则。
