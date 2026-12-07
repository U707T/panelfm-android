package com.u707t.panelfm.ui.browser

/** 重命名默认保留最后一个扩展名；目录、无扩展名和单独的隐藏文件名整段选中。 */
internal fun renameSelectionEnd(name: String, isDirectory: Boolean): Int {
    if (isDirectory) return name.length
    val dot = name.lastIndexOf('.')
    return if (dot > 0 && dot < name.lastIndex) dot else name.length
}
