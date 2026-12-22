package @pkg@

import io.kotandem.data.annotation.Repository

/**
 * Project Name: KoTandem
 * Class Name: @Name@Repository
 * Description: 按主键维护 @table@ 记录，由生成的事务仓储实现声明的操作。
 */
@Repository(@Name@Entity::class)
internal interface @Name@Repository {
    suspend fun findById(id: String): @Name@Entity?
    suspend fun insert(id: String, name: String): @Name@Entity
    suspend fun updateById(id: String, name: String): @Name@Entity?
    suspend fun deleteById(id: String): @Name@Entity?
}
