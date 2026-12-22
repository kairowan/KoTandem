package io.kotandem.data.repository

/**
 * Project Name: KoTandem
 * Class Name: CursorPage
 * Description: 保存键集游标分页返回的记录、本页最后一项的键以及是否还有下一页的判断。
 *
 * [nextCursor] 仅在 [hasMore] 为 true 时非空，把它作为下一次查询的 `after` 参数即可续读；
 * 末页和空结果的 [nextCursor] 均为 null，未满页时 [hasMore] 为 false。
 */
class CursorPage<T, K : Any> internal constructor(
    val items: List<T>,
    val nextCursor: K?,
    val hasMore: Boolean,
)
