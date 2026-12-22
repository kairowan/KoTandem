package @pkg@.server.service

import @pkg@.contract.api.@Name@Api
import @pkg@.contract.dto.@Name@Dto
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure

/**
 * Project Name: KoTandem
 * Class Name: @Name@Service
 * Description: 校验 @name@ 请求的基本边界，并为生成的契约提供可替换的服务端桩。
 */
internal class @Name@Service : @Name@Api {
    override suspend fun get@Name@(id: String): @Name@Dto {
        if (id.isBlank() || id.length > 64 || id.any(Char::isISOControl)) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
        // ponytail: 先回显编号保证生成切片可编译；接入仓储、授权和真实业务规则后替换。
        return @Name@Dto(id = id, name = id)
    }
}
