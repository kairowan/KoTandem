package @pkg@.server.plugin

import io.kotandem.server.application.pluginFields
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Project Name: KoTandem
 * Class Name: @Name@PluginTest
 * Description: 验证外部 @name@ 插件的配置白名单声明与基本元数据。
 */
class @Name@PluginTest {
    @Test
    fun declaresExpectedConfigurationFieldsAndIdentity() {
        assertEquals("external.@name@", @Name@Plugin.id)
        assertEquals(
            mapOf("@name@.endpoint" to "@UPPER@_ENDPOINT"),
            pluginFields(@Name@Plugin),
        )
    }
}
