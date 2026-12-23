package @pkg@.server.persistence

import io.kotandem.data.annotation.Entity
import io.kotandem.data.annotation.Id
import io.kotandem.data.annotation.Repository
import io.kotandem.data.annotation.Writable

/** 保存问候记录的主键与文本内容，仅开放 message 列的业务写入。 */
@Entity(table = "greetings", schema = "@schema@")
internal class GreetingRecord(
    @Id val id: String,
    @Writable val message: String,
)

/** 按主键读写 greetings 表记录，由构建期生成的事务仓储实现。 */
@Repository(GreetingRecord::class)
internal interface GreetingRecords {
    suspend fun findById(id: String): GreetingRecord?
    suspend fun insert(id: String, message: String): GreetingRecord
    suspend fun updateById(id: String, message: String): GreetingRecord?
    suspend fun deleteById(id: String): GreetingRecord?
}
