package @pkg@.server.service

import @pkg@.contract.api.@Name@Api
import @pkg@.contract.dto.@Name@Dto
import @pkg@.server.persistence.@Name@Entity
import @pkg@.server.persistence.@Name@Repository
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure

/** 面向 @name@ 功能的服务端实现，通过仓储接口执行读取与写入，默认使用内存仓储以便开箱运行。 */
internal class @Name@Service(
    private val repository: @Name@Repository = InMemory@Name@Repository(),
) : @Name@Api {
    override suspend fun get@Name@(id: String): @Name@Dto {
        validateId(id)
        val record = repository.findById(id) ?: throw RpcFailure(RpcError.NOT_FOUND)
        return @Name@Dto(id = record.id, name = record.name)
    }

    /** 新增或更新一条 @name@ 记录并返回公开 DTO。 */
    suspend fun save@Name@(id: String, name: String): @Name@Dto {
        validateId(id)
        if (name.isBlank() || name.length > 128 || name.any(Char::isISOControl)) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
        val saved = repository.updateById(id, name) ?: repository.insert(id, name)
        return @Name@Dto(id = saved.id, name = saved.name)
    }

    /** 删除指定编号的 @name@ 记录；不存在时抛出未找到错误。 */
    suspend fun delete@Name@(id: String): @Name@Dto {
        validateId(id)
        val removed = repository.deleteById(id) ?: throw RpcFailure(RpcError.NOT_FOUND)
        return @Name@Dto(id = removed.id, name = removed.name)
    }

    private fun validateId(id: String) {
        if (id.isBlank() || id.length > 64 || id.any(Char::isISOControl)) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
    }
}

/** 供快速原型和单测使用的默认内存仓储；接入真实数据库时替换为 Generated@Name@Repository(database)。 */
private class InMemory@Name@Repository : @Name@Repository {
    private val records = linkedMapOf<String, @Name@Entity>()

    override suspend fun findById(id: String): @Name@Entity? = records[id]

    override suspend fun insert(id: String, name: String): @Name@Entity {
        val entity = @Name@Entity(id = id, name = name)
        records[id] = entity
        return entity
    }

    override suspend fun updateById(id: String, name: String): @Name@Entity? {
        if (id !in records) return null
        val updated = @Name@Entity(id = id, name = name)
        records[id] = updated
        return updated
    }

    override suspend fun deleteById(id: String): @Name@Entity? = records.remove(id)
}
