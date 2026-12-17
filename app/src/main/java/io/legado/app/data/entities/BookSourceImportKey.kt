package io.legado.app.data.entities

/**
 * 批量导入判重用的轻量索引。
 *
 * 判定是否新增/更新，只需要 url、最后更新时间和"保留"开关要看的那几列；
 * 书源表里真正占地方的是 rule/eventListener 那些大段规则文本，
 * 十万条书源把它们全读进来纯属白花时间和内存。
 */
data class BookSourceImportKey(
    var bookSourceUrl: String = "",
    var bookSourceName: String = "",
    var bookSourceGroup: String? = null,
    var customOrder: Int = 0,
    var enabled: Boolean = true,
    var enabledExplore: Boolean = true,
    var lastUpdateTime: Long = 0
)
