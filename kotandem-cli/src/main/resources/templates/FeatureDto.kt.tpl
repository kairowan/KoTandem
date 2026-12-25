package @pkg@.contract.dto

import io.kotandem.contract.validation.Validatable
import io.kotandem.contract.validation.ValidationSink
import kotlinx.serialization.Serializable

/**
 * Project Name: KoTandem
 * Class Name: @Name@Dto
 * Description: 携带 @name@ 功能允许客户端读取的最小公开资料，并内置前后端同构校验规则。
 */
@Serializable
data class @Name@Dto(
    val id: String,
    val name: String,
) : Validatable {
    override fun validate(sink: ValidationSink) {
        sink.check(id.isNotBlank() && id.length <= 64 && id.none(Char::isISOControl), "id", "invalid_id")
        sink.check(name.isNotBlank() && name.length <= 128 && name.none(Char::isISOControl), "name", "invalid_name")
    }
}
