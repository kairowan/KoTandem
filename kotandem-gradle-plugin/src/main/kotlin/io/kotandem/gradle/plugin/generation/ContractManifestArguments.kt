package io.kotandem.gradle.plugin.generation

import org.gradle.api.provider.Provider
import org.gradle.process.CommandLineArgumentProvider

/**
 * Project Name: KoTandem
 * Class Name: ContractManifestArguments
 * Description: 在执行清单任务时读取已登记接口，使兼容性 DSL 可以在 rpc 登记前后任意声明。
 */
class ContractManifestArguments internal constructor(
    private val sources: String,
    private val output: String,
    private val apis: Provider<List<String>>,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> =
        listOf("--contract-manifest", sources, output) + apis.get()
}
