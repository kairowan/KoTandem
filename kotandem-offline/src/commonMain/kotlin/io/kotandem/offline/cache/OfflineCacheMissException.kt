package io.kotandem.offline.cache

/**
 * Project Name: KoTandem
 * Class Name: OfflineCacheMissException
 * Description: 表示 CACHE_ONLY 读取没有可用的未过期缓存，不含账户、键或缓存内容。
 */
class OfflineCacheMissException : Exception("Offline cache miss")
