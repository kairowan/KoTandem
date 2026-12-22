package @pkg@

import io.kotandem.data.annotation.Entity
import io.kotandem.data.annotation.Id
import io.kotandem.data.annotation.Writable

/**
 * Project Name: KoTandem
 * Class Name: @Name@Entity
 * Description: 映射 @table@ 表的最小持久化字段，仅开放 name 列的业务写入。
 */
@Entity(table = "@table@", schema = "@schema@")
internal class @Name@Entity(
    @Id val id: String,
    @Writable val name: String,
)
