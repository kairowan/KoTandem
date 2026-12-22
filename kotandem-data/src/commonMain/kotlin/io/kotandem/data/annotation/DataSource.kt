package io.kotandem.data.annotation

/**
 * Project Name: KoTandem
 * Class Name: DataSource
 * Description: 让生成的仓储按数据源名称选择读取或写入入口，方法声明覆盖接口默认值。
 *
 * 名称解析到 [DataSourceRegistry][io.kotandem.data.transaction.DataSourceRegistry]：
 * 读取走只读路由，写入走主库。
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class DataSource(val name: String)
