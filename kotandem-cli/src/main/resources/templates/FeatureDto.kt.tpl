package @pkg@.contract.dto

import kotlinx.serialization.Serializable

/**
 * Project Name: KoTandem
 * Class Name: @Name@Dto
 * Description: 携带 @name@ 功能允许客户端读取的最小公开资料。
 */
@Serializable
data class @Name@Dto(
    val id: String,
    val name: String,
)
